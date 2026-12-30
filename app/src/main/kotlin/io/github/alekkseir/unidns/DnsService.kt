package io.github.alekkseir.unidns

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.*
import android.os.*
import android.system.OsConstants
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

enum class Phase { OFF, WAITING, CHECKING, ACTIVE, FALLBACK, ERROR, PRIVATE }
data class Status(
    val phase: Phase = Phase.OFF, val dns: String = "", val smart: String = "",
    val queries: Int = 0, val switches: Int = 0, val checking: Boolean = false,
    val codes: Map<String, SiteCheck> = emptyMap(), val lastMobile: MobileRoute? = null, val smartFallback: Boolean = false
) {
    val running get() = phase != Phase.OFF && phase != Phase.ERROR
}

class DnsService : VpnService() {
    companion object {
        const val CHECK = "io.github.alekkseir.unidns.CHECK"
        const val RELOAD = "io.github.alekkseir.unidns.RELOAD"
        const val LANGUAGE = "io.github.alekkseir.unidns.LANGUAGE"
        const val STOP = "io.github.alekkseir.unidns.STOP"
        val status = MutableStateFlow(Status())
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private var registered = false
    private var network: Network? = null
    private var session: Upstreams? = null
    private var tunnel: ParcelFileDescriptor? = null
    private var health: Job? = null
    private var diagnostics: Job? = null
    private val capacity = Semaphore(16)
    private val count = AtomicInteger()
    private val urgent = Channel<Unit>(Channel.CONFLATED)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = selectNetwork()
        override fun onLost(n: Network) = selectNetwork()
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = selectNetwork()
        override fun onLinkPropertiesChanged(n: Network, props: LinkProperties) = selectNetwork()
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
        if (old != next.phase && registered) notifications.notify(1, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            finishService()
            return START_NOT_STICKY
        }
        if (registered) {
            if (intent?.action == RELOAD) {
                reset()
                selectNetwork()
            }
            if (intent?.action == CHECK) checkServices()
            if (intent?.action == LANGUAGE) notifications.notify(1, notification())
            return START_STICKY
        }
        if (intent?.action in listOf(LANGUAGE, CHECK, RELOAD)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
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
        } catch (_: Exception) {
            finishService(Phase.ERROR)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun selectNetwork() {
        if (!registered) return
        val next = cm.allNetworks.mapNotNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return@mapNotNull null
            n to if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 1 else 0
        }.minByOrNull { it.second }?.first
        val strict = next != null && cm.getLinkProperties(next)?.privateDnsServerName != null
        if (next == network && !strict && (next != null || status.value.phase == Phase.WAITING)) return
        reset()
        if (strict || next == null) {
            update(Status(if (strict) Phase.PRIVATE else Phase.WAITING))
            return
        }
        network = next
        val preferred = Provider.valueOf(prefs.getString("provider", Provider.CLOUDFLARE.name)!!)
        val u = Upstreams(next, preferred, parseHosts(prefs.getString("hosts", "")!!),
            prefs.getBoolean("mobile", false))
        session = u
        update(Status(Phase.CHECKING))
        health = scope.launch {
            while (isActive && session === u) {
                val healthy = withContext(Dispatchers.IO) {
                    runCatching { u.router.resolve(Wire.query("example.com"), probe = true) != null }.getOrDefault(false)
                }
                if (!healthy) {
                    closeTunnel()
                    diagnostics?.cancel()
                    update(Status(Phase.FALLBACK))
                } else {
                    if (tunnel == null) {
                        try {
                            attach(next, u)
                        } catch (_: Exception) {
                            finishService(Phase.ERROR)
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

    private fun attach(n: Network, u: Upstreams) {
        val fd = checkNotNull(Builder().setSession("UniDNS").setMtu(Packet.MTU)
            .addAddress(Packet.LOCAL, 32).addDnsServer(Packet.DNS).addRoute(Packet.DNS, 32)
            .allowFamily(OsConstants.AF_INET6).setBlocking(true).setUnderlyingNetworks(arrayOf(n)).establish())
        tunnel = fd
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        thread(name = "UniDNS reader", isDaemon = true) {
            val buf = ByteArray(Packet.MTU)
            try {
                while (fd.fileDescriptor.valid()) {
                    val size = input.read(buf)
                    if (size < 0) break
                    val packet = Packet.read(buf, size) ?: continue
                    if (!capacity.tryAcquire()) continue
                    scope.launch(Dispatchers.IO) {
                        try {
                            val q = Wire.request(packet.query)
                            val result = u.router.resolve(packet.query)
                            if (result == null) urgent.trySend(Unit)
                            val bytes = result?.data?.takeIf { it.size <= Packet.MTU - 28 } ?: Wire.failure(q)
                            synchronized(output) {
                                if (fd.fileDescriptor.valid()) output.write(packet.response(bytes))
                            }
                            val mobile = isMobileHost(q.question.name.toString())
                            withContext(Dispatchers.Main) {
                                if (fd === tunnel) {
                                    count.incrementAndGet()
                                    if (mobile) {
                                        val last = MobileRoute(result?.source.orEmpty(), result?.smart == true)
                                        update(status.value.copy(lastMobile = last))
                                    }
                                    report(u)
                                }
                            }
                        } catch (_: Exception) {
                            // Drop malformed packets and responses to a retired interface.
                        } finally {
                            capacity.release()
                        }
                    }
                }
            } catch (_: Exception) {
                // Closing the descriptor interrupts the blocking read.
            } finally {
                main.post { if (fd === tunnel) finishService(Phase.ERROR) }
            }
        }
    }

    private fun report(u: Upstreams) {
        update(status.value.copy(phase = Phase.ACTIVE, dns = u.router.current.get(),
            smart = u.router.special.get(), smartFallback = u.router.smartFallback,
            switches = u.router.switches.get(), queries = count.get()))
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
        runCatching { previous?.close() }
    }

    private fun reset() {
        health?.cancel()
        diagnostics?.cancel()
        closeTunnel()
        session?.close()
        session = null
        network = null
        count.set(0)
        urgent.tryReceive()
    }

    private fun finishService(phase: Phase = Phase.OFF) {
        if (registered) {
            registered = false
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
        reset()
        status.value = Status(phase)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() { main.post { finishService() } }
    override fun onDestroy() {
        if (registered) finishService()
        scope.cancel()
        super.onDestroy()
    }
}
