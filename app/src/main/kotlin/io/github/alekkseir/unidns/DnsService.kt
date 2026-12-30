package io.github.alekkseir.unidns

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.*
import android.os.*
import android.system.OsConstants
import android.system.Os
import android.system.StructPollfd
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

val Context.prefs get() = getSharedPreferences("settings", Context.MODE_PRIVATE)
fun Context.localized(lang: String): Context = createConfigurationContext(
    Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag(lang)) }
)

fun Context.geminiPolicy() = GeminiPolicy(
    prefs.getString("geminiHost", "").orEmpty(), prefs.getBoolean("geminiExtended", false)
)

internal fun Context.logConfig(): String {
    val hosts = parseHosts(prefs.getString("hosts", "").orEmpty())
    val mobile = prefs.getBoolean("mobile", false)
    val policy = geminiPolicy().validated(hosts, mobile)
    val order = hosts.joinToString(",") { resolverLabel(it, hosts) }.ifEmpty { "none" }
    val provider = Provider.entries.firstOrNull { it.name == prefs.getString("provider", "") } ?: Provider.CLOUDFLARE
    return "public=${provider.title} smart=$order mobile=$mobile " +
        "pin=${resolverLabel(policy.host, hosts)} extended=${policy.extended}"
}

enum class Phase { OFF, WAITING, CHECKING, ACTIVE, FALLBACK, ERROR, PRIVATE }
data class Status(
    val phase: Phase = Phase.OFF, val transport: String = "none", val dns: String = "", val smart: String = "",
    val queries: Int = 0, val switches: Int = 0, val checking: Boolean = false,
    val mobileQueries: Int = 0, val extendedQueries: Int = 0, val extendedFallbacks: Int = 0,
    val underlying: Network? = null,
    val testing: Boolean = false, val tests: Map<String, Map<String, Boolean>> = emptyMap(),
    val robin: RobinStatus = RobinStatus(),
    val codes: Map<String, SiteCheck> = emptyMap(), val lastMobile: MobileRoute? = null, val smartFallback: Boolean = false
) {
    val running get() = phase != Phase.OFF && phase != Phase.ERROR
}

class DnsService : VpnService() {
    companion object {
        const val TEST = "io.github.alekkseir.unidns.TEST"
        const val CHECK = "io.github.alekkseir.unidns.CHECK"
        const val RELOAD = "io.github.alekkseir.unidns.RELOAD"
        const val LANGUAGE = "io.github.alekkseir.unidns.LANGUAGE"
        const val STOP = "io.github.alekkseir.unidns.STOP"
        val status = MutableStateFlow(Status())
        // Cleanup outlives the service. In particular, closing an idle TLS socket can do I/O.
        private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val establishLock = Mutex()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private var registered = false
    private var network: Network? = null
    private var session: Upstreams? = null
    @Volatile private var tunnel: ParcelFileDescriptor? = null
    private var health: Job? = null
    private var diagnostics: Job? = null
    private val networks = NetworkPool<Network>()
    private var retry: Job? = null
    private val count = AtomicInteger()
    private val urgent = Channel<Unit>(Channel.CONFLATED)

    private val refresh = Runnable { selectNetwork() }

    // Do not call synchronous ConnectivityManager getters from network callbacks.
    // Wait for capabilities AND link properties, then coalesce handover events.
    private inline fun change(block: () -> Unit) {
        if (!registered) return
        block()
        main.removeCallbacks(refresh)
        main.postDelayed(refresh, 120L)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = change { networks.available(n) }
        override fun onLost(n: Network) = change {
            if (n == network) Diagnostics.event("NETWORK lost")
            networks.lost(n)
        }
        override fun onBlockedStatusChanged(n: Network, blocked: Boolean) = change { networks.blocked(n, blocked) }
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = change {
            networks.capabilities(n,
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        }
        override fun onLinkPropertiesChanged(n: Network, props: LinkProperties) = change {
            networks.properties(n, props.privateDnsServerName != null)
        }
    }

    private fun notification(): Notification {
        val ctx = localized(prefs.getString("lang", "en")!!)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, DnsService::class.java).setAction(STOP), flags)
        return Notification.Builder(this, "dns").setSmallIcon(R.drawable.ic_status)
            .setContentTitle("UniDNS").setContentText(ctx.getString(status.value.phase.title()))
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, ctx.getString(R.string.stop), stop).build()).build()
    }

    private fun update(next: Status) {
        val old = status.value.phase
        status.value = next
        if (old != next.phase) Diagnostics.event("VPN phase=${next.phase} transport=${next.transport}")
        if (old != next.phase && registered) notifications.notify(1, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            finishService()
            return START_NOT_STICKY
        }
        if (registered) {
            if (intent?.action == RELOAD) {
                Diagnostics.event("VPN reload")
                reset()
                selectNetwork()
            }
            if (intent?.action == CHECK) checkServices()
            if (intent?.action == TEST) testResolvers()
            if (intent?.action == LANGUAGE) notifications.notify(1, notification())
            return START_STICKY
        }
        if (intent?.action in listOf(LANGUAGE, CHECK, TEST, RELOAD)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            Diagnostics.event("VPN start")
            check(prepare(this) == null)
            if (Build.VERSION.SDK_INT >= 29) check(!isLockdownEnabled)
            notifications.createNotificationChannel(NotificationChannel("dns", "UniDNS", NotificationManager.IMPORTANCE_LOW))
            status.value = Status(Phase.WAITING)
            startForeground(1, notification())
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            cm.registerNetworkCallback(request, callback, main)
            registered = true
            selectNetwork()
        } catch (e: Exception) {
            Diagnostics.event("VPN start_failure=${errorLabel(e)}")
            finishService(Phase.ERROR)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun selectNetwork() {
        if (!registered) return
        val next = networks.selected
        if (next == null) {
            if (session != null) reset()
            update(Status(if (networks.hasPrivateDns) Phase.PRIVATE else Phase.WAITING))
            return
        }
        if (next == network && session != null) return
        reset()
        network = next
        val preferred = Provider.valueOf(prefs.getString("provider", Provider.CLOUDFLARE.name)!!)
        val u = Upstreams(next, preferred, parseHosts(prefs.getString("hosts", "")!!),
            prefs.getBoolean("mobile", false), geminiPolicy())
        session = u
        val transport = if (networks.isCellular(next)) "cellular" else "non_cellular"
        Diagnostics.event("NETWORK selected=$transport ${logConfig()}")
        update(Status(Phase.CHECKING, transport, underlying = next))
        health = scope.launch {
            while (isActive && session === u) {
                val healthy = withContext(Dispatchers.IO) {
                    runCatching { u.router.resolve(Wire.query("example.com"), probe = true) != null }.getOrDefault(false)
                }
                if (!healthy) {
                    closeTunnel()
                    diagnostics?.cancel()
                    update(Status(Phase.FALLBACK, transport, underlying = next))
                } else {
                    if (tunnel == null) {
                        try {
                            attach(next, u)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            Diagnostics.event("VPN attach_failure=${errorLabel(e)}")
                            Log.w("UniDNS", "Interface setup failed", e)
                            if (session === u) retryInterface()
                            return@launch
                        }
                    }
                    report(u)
                }
                if (healthy) withTimeoutOrNull(60_000L) { urgent.receive() }
                else delay(15_000L)
            }
        }
    }

    private fun retryInterface() {
        reset()
        if (!registered) return
        update(Status(Phase.WAITING))
        retry = scope.launch {
            delay(1500)
            if (prepare(this@DnsService) == null) selectNetwork() else finishService(Phase.ERROR)
        }
    }

    private suspend fun attach(n: Network, u: Upstreams) {
        // If a handover cancels establishment, release the undelivered descriptor.
        var pending: ParcelFileDescriptor? = null
        try {
            withContext(Dispatchers.IO) {
                establishLock.withLock {
                    ensureActive()
                    pending = checkNotNull(Builder().setSession("UniDNS").setMtu(Packet.MTU)
                        .addAddress(Packet.LOCAL, 32).addDnsServer(Packet.DNS).addRoute(Packet.DNS, 32)
                        .allowFamily(OsConstants.AF_INET6).setBlocking(false)
                        .setUnderlyingNetworks(arrayOf(n)).establish())
                }
            }
            ensureActiveSession(u)
            val fd = checkNotNull(pending)
            tunnel = fd
            startReader(fd, u)
            pending = null
        } finally {
            pending?.let { unused -> cleanup.launch { runCatching { unused.close() } } }
        }
    }

    private fun ensureActiveSession(u: Upstreams) {
        if (!registered || session !== u) throw CancellationException("Session retired")
    }

    private fun startReader(fd: ParcelFileDescriptor, u: Upstreams) {
        val capacity = Semaphore(16)
        thread(name = "UniDNS reader", isDaemon = true) {
            try {
                val input = FileInputStream(fd.fileDescriptor)
                val output = FileOutputStream(fd.fileDescriptor)
                val poll = StructPollfd().apply {
                    this.fd = fd.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                val descriptors = arrayOf(poll)
                val buf = ByteArray(Packet.MTU)
                while (tunnel === fd) {
                    // A finite wait avoids an orphaned blocking read after a network loss.
                    if (Os.poll(descriptors, 1500) == 0) continue
                    if (tunnel !== fd || poll.revents.toInt() and OsConstants.POLLIN == 0) break
                    val size = input.read(buf)
                    if (size < 0) break
                    val packet = Packet.read(buf, size) ?: continue
                    if (!capacity.tryAcquire()) {
                        Diagnostics.event("TUN drop=busy")
                        continue
                    }
                    scope.launch(Dispatchers.IO) {
                        try {
                            val q = Wire.request(packet.query)
                            val answer = u.router.resolve(packet.query)
                            val result = answer?.takeIf { it.data.size <= Packet.MTU - 28 }
                            if (answer != null && result == null) Diagnostics.event("TUN drop=oversized_reply")
                            if (tunnel !== fd) return@launch
                            if (result == null) urgent.trySend(Unit)
                            val bytes = result?.data ?: Wire.failure(q)
                            synchronized(output) {
                                if (fd.fileDescriptor.valid()) output.write(packet.response(bytes))
                            }
                            val group = u.router.group(q.question.name.toString())
                            withContext(Dispatchers.Main) {
                                if (fd === tunnel) {
                                    count.incrementAndGet()
                                    val snapshot = status.value
                                    if (group == Group.GEMINI) {
                                        val last = MobileRoute(result?.source.orEmpty(), result?.smart == true)
                                        update(snapshot.copy(lastMobile = last,
                                            mobileQueries = snapshot.mobileQueries + 1,
                                            robin = snapshot.robin.observe(q, result)))
                                    } else if (group == Group.OTHER) {
                                        update(snapshot.copy(extendedQueries = snapshot.extendedQueries + 1,
                                            extendedFallbacks = snapshot.extendedFallbacks + if (result?.smart == true) 0 else 1))
                                    }
                                    report(u)
                                }
                            }
                        } catch (e: Exception) {
                            if (tunnel === fd && isActive) Diagnostics.event("TUN packet_failure=${errorLabel(e)}")
                        } finally {
                            capacity.release()
                        }
                    }
                }
            } catch (e: Exception) {
                if (tunnel === fd) Diagnostics.event("TUN reader_failure=${errorLabel(e)}")
            } finally {
                main.post { if (fd === tunnel && registered) retryInterface() }
            }
        }
    }

    private fun report(u: Upstreams) {
        update(status.value.copy(phase = Phase.ACTIVE, dns = u.router.current.get(),
            smart = u.router.special.get(), smartFallback = u.router.smartFallback,
            switches = u.router.switches.get(), queries = count.get()))
    }

    private fun testResolvers() {
        val u = session ?: return
        if (tunnel == null || diagnostics?.isActive == true) return
        val plan = u.router.testPlan()
        if (plan.isEmpty()) return
        update(status.value.copy(testing = true, tests = emptyMap()))
        diagnostics = scope.launch {
            // At most one outstanding test per provider. Stop on session changes.
            val results = plan.map { (resolver, targets) ->
                async(Dispatchers.IO) {
                    resolver.name to targets.mapValues { (_, host) ->
                        ensureActive()
                        u.router.testAddress(resolver, host)
                    }
                }
            }.awaitAll().toMap()
            if (u === session && tunnel != null) update(status.value.copy(testing = false, tests = results))
        }
    }

    private fun checkServices() {
        val u = session ?: return
        if (tunnel == null || diagnostics?.isActive == true) return
        update(status.value.copy(checking = true, codes = emptyMap()))
        diagnostics = scope.launch {
            val codes = services.map { (name, host) ->
                async(Dispatchers.IO) { name to runCatching { u.check(host) }.getOrDefault(SiteCheck("", false)) }
            }.awaitAll().toMap()
            if (u === session && tunnel != null) {
                update(status.value.copy(checking = false, codes = codes))
                report(u)
            }
        }
    }

    private fun closeTunnel() {
        val previous = tunnel
        tunnel = null
        if (previous != null) cleanup.launch { runCatching { previous.close() } }
    }

    private fun reset() {
        retry?.cancel()
        health?.cancel()
        diagnostics?.cancel()
        val retired = session
        session = null
        closeTunnel()
        if (retired != null) cleanup.launch {
            runCatching { retired.close() }.onFailure { Log.w("UniDNS", "Resolver cleanup failed", it) }
        }
        network = null
        count.set(0)
        urgent.tryReceive()
    }

    private fun detach() {
        if (registered) {
            registered = false
            main.removeCallbacks(refresh)
            networks.clear()
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
        reset()
    }

    private fun finishService(phase: Phase = Phase.OFF) {
        Diagnostics.event("VPN end=$phase")
        detach()
        status.value = Status(phase)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        Diagnostics.event("VPN revoked")
        main.post { if (registered) finishService() }
    }

    override fun onDestroy() {
        if (registered) {
            detach()
            status.value = Status()
        }
        scope.cancel()
        super.onDestroy()
    }
}
