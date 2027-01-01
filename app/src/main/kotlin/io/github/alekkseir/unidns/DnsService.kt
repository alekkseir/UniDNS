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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

val Context.prefs get() = getSharedPreferences("settings", Context.MODE_PRIVATE)
fun Context.localized(lang: String): Context = createConfigurationContext(
    Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag(lang)) }
)

fun Context.geminiPolicy() = GeminiPolicy(
    prefs.getString("geminiHost", "").orEmpty(), prefs.getBoolean("geminiExtended", false)
)

// Bind all-domain consent to the exact saved set. Editing the queue revokes it.
internal fun Context.allDomains(): Boolean {
    val hosts = prefs.getString("hosts", "").orEmpty()
    return hosts.isNotBlank() && prefs.getString("allHosts", "") == hosts && !geminiPolicy().extended
}

internal fun Context.logConfig(): String {
    val hosts = parseHosts(prefs.getString("hosts", "").orEmpty())
    val mobile = prefs.getBoolean("mobile", false)
    val policy = geminiPolicy().validated(hosts, mobile)
    val order = hosts.joinToString(",") { resolverLabel(it, hosts) }.ifEmpty { "none" }
    val provider = Provider.entries.firstOrNull { it.name == prefs.getString("provider", "") } ?: Provider.CLOUDFLARE
    val cell = prefs.getString("cellProvider", provider.name)
    return "public=${provider.title} cellular_public=$cell smart=$order mobile=$mobile " +
        "pin=${resolverLabel(policy.host, hosts)} extended=${policy.extended} all_domains=${allDomains()}"
}

enum class Phase { OFF, WAITING, CHECKING, ACTIVE, FALLBACK, ERROR, PRIVATE }
data class Status(
    val phase: Phase = Phase.OFF, val transport: String = "none", val dns: String = "", val smart: String = "",
    val queries: Int = 0, val switches: Int = 0, val checking: Boolean = false,
    val mobileQueries: Int = 0, val extendedQueries: Int = 0, val extendedFallbacks: Int = 0,
    val underlying: Network? = null, val performance: Performance = Performance(),
    val testing: Boolean = false, val tests: Map<String, Map<String, Boolean>> = emptyMap(),
    val robin: RobinStatus = RobinStatus(),
    val review: ReviewState = ReviewState(), val lastMobile: MobileRoute? = null, val smartFallback: Boolean = false
) {
    val running get() = phase != Phase.OFF && phase != Phase.ERROR
}

class DnsService : VpnService() {
    companion object {
        const val CHOOSE = "io.github.alekkseir.unidns.CHOOSE"
        const val TEST = "io.github.alekkseir.unidns.TEST"
        const val AUTO = "io.github.alekkseir.unidns.AUTO"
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
    private var retryNetwork: Network? = null
    private var interfaceFailures = 0
    private var attachedAt = 0L
    private var stats = SessionStats(0)
    private val profiles = mutableMapOf<Boolean, NetworkProfile>()
    private var handover: Job? = null
    private var candidate: Network? = null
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
                profiles.clear()
                interfaceFailures = 0
                reset()
                selectNetwork()
            }
            if (intent?.action == AUTO) {
                schedule?.cancel()
                if (prefs.getBoolean("autoQuality", true)) checkServices(true)
            }
            if (intent?.action == CHECK) checkServices(true)
            if (intent?.action == CHOOSE) chooseServer(intent.getStringExtra("server").orEmpty())
            if (intent?.action == TEST) testResolvers()
            if (intent?.action == LANGUAGE) notifications.notify(1, notification())
            return START_STICKY
        }
        if (intent?.action in listOf(LANGUAGE, CHECK, TEST, RELOAD, CHOOSE, AUTO)) {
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
        if (next != null && next == retryNetwork && retry?.isActive == true) return
        if (next != retryNetwork) interfaceFailures = 0
        val old = network
        val overlapping = old != null && networks.usable(old) && tunnel != null
        if (candidate == next && next != null && overlapping) return
        handover?.cancel()
        candidate = null
        if (next == null) {
            if (session != null) reset()
            update(Status(if (networks.hasPrivateDns) Phase.PRIVATE else Phase.WAITING))
            return
        }
        if (next == old && session != null) return
        val cellular = networks.isCellular(next)
        val choice = prefs.getString("provider", Provider.CLOUDFLARE.name)
        val preferred = if (cellular) prefs.getString("cellProvider", choice) else choice
        val u = Upstreams(next, Provider.valueOf(preferred!!), parseHosts(prefs.getString("hosts", "")!!),
            prefs.getBoolean("mobile", false), geminiPolicy(), profiles.getOrPut(cellular) { NetworkProfile(cellular) }, allDomains())
        if (!overlapping) {
            activate(next, u, false)
            return
        }
        // Keep a working tunnel while testing a newly validated network.
        candidate = next
        handover = scope.launch {
            try {
                while (isActive && networks.selected == next) {
                    if (probe(u, false)) {
                        if (networks.selected != next) return@launch
                        handover = null
                        candidate = null
                        activate(next, u, true)
                        return@launch
                    }
                    Diagnostics.event("NETWORK preflight=failed")
                    delay(15_000)
                }
            } finally {
                if (session !== u) cleanup.launch { u.close() }
            }
        }
    }

    private suspend fun probe(u: Upstreams, parallel: Boolean) = withContext(Dispatchers.IO) {
        if (parallel) u.router.confirmPublic()
        else u.router.resolve(Wire.query("example.com"), probe = true) != null
    }

    private fun activate(next: Network, u: Upstreams, checked: Boolean) {
        reset()
        retryNetwork = next
        network = next
        session = u
        stats = SessionStats(SystemClock.elapsedRealtime())
        val transport = if (u.profile.cellular) "cellular" else "non_cellular"
        Diagnostics.event("NETWORK selected=$transport ${logConfig()}")
        update(Status(Phase.CHECKING, transport, underlying = next))
        health = scope.launch {
            val recovery = Recovery()
            var urgentCheck = false
            var prechecked = checked
            while (isActive && session === u) {
                val healthy = prechecked || probe(u, urgentCheck || status.value.phase == Phase.FALLBACK)
                prechecked = false
                ensureActiveSession(u)
                val step = recovery.check(healthy, tunnel != null, urgentCheck,
                    getSystemService(PowerManager::class.java).isInteractive)
                Diagnostics.event("HEALTH reason=${step.reason} next_ms=${step.waitMs}")
                urgent.tryReceive()
                if (!step.useTunnel) {
                    closeTunnel()
                    diagnostics?.cancel()
                    val state = stats.snapshot(status.value, u)
                    update(state.copy(phase = Phase.FALLBACK, review = ReviewState(), checking = false, testing = false, dns = "",
                        performance = state.performance.copy(retryAt = SystemClock.elapsedRealtime() + step.waitMs,
                            confirming = healthy)))
                    delay(step.waitMs)
                    urgentCheck = false
                    continue
                }
                if (tunnel == null) {
                    try {
                        attach(next, u)
                        val choice = u.router.choice()
                        update(status.value.copy(review = ReviewState(selected = choice.server, manual = choice.manual)))
                        scheduleReview(u)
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
                // Collapse simultaneous failures into a single recheck.
                if (urgentCheck) delay(1000)
                urgentCheck = withTimeoutOrNull(step.waitMs) { urgent.receive() } != null
            }
        }
    }

    private fun retryInterface() {
        if (tunnel != null && SystemClock.elapsedRealtime() - attachedAt > 30_000) interfaceFailures = 0
        reset()
        if (!registered) return
        val pause = minOf(60_000L, 1500L shl minOf(interfaceFailures++, 6))
        Diagnostics.event("VPN interface_retry_ms=$pause")
        update(Status(Phase.WAITING))
        retry = scope.launch {
            delay(pause)
            retry = null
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
            attachedAt = SystemClock.elapsedRealtime()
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
        val buffer = QueryBuffer()
        val cache = AddressCache()
        val counters = stats
        val scheduled = AtomicBoolean()
        thread(name = "UniDNS reader", isDaemon = true) {
            try {
                val input = FileInputStream(fd.fileDescriptor)
                val output = FileOutputStream(fd.fileDescriptor)
                fun send(packet: Packet, data: ByteArray) {
                    synchronized(output) {
                        if (fd === tunnel && fd.fileDescriptor.valid()) output.write(packet.response(data.withId(packet.query)))
                    }
                }
                fun refreshStats() {
                    if (scheduled.compareAndSet(false, true)) main.postDelayed({
                        scheduled.set(false)
                        if (fd === tunnel) report(u)
                    }, 250)
                }
                fun drain(first: QueryBuffer.Batch) = scope.launch(Dispatchers.IO) {
                    var batch = first
                    while (isActive && tunnel === fd) {
                        val expired = SystemClock.elapsedRealtime() - batch.start > 4000
                        val answer = try {
                            if (expired) null else u.router.device(batch, cache)
                        } catch (e: Exception) {
                            Diagnostics.event("TUN packet_failure=${errorLabel(e)}")
                            null
                        }
                        val packets = buffer.finish(batch)
                        if (tunnel !== fd) return@launch
                        val result = answer?.takeIf { it.data.size <= Packet.MTU - 28 }
                        if (expired) Diagnostics.event("TUN queue_expired")
                        if (answer != null && result == null) Diagnostics.event("TUN oversized_reply")
                        if (answer == null && !expired) urgent.trySend(Unit)
                        if (packets.size > 1) Diagnostics.event("TUN merged=${packets.size - 1}")
                        val bytes = result?.data ?: Wire.failure(batch.q)
                        for (packet in packets) {
                            try {
                                send(packet, bytes)
                            } catch (e: Exception) {
                                if (fd === tunnel) Diagnostics.event("TUN send_failure=${errorLabel(e)}")
                            }
                        }
                        counters.record(batch.q, u.router.group(batch.q.question.name.toString()), result,
                            packets.size, SystemClock.elapsedRealtime() - batch.start, expired)
                        refreshStats()
                        batch = buffer.take(u.profile.parallelism()) ?: break
                    }
                }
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
                    val q = try { Wire.request(packet.query) } catch (_: Exception) { continue }
                    when (buffer.offer(packet, q, SystemClock.elapsedRealtime())) {
                        QueryBuffer.Offer.ACCEPTED -> buffer.take(u.profile.parallelism())?.let { drain(it) }
                        QueryBuffer.Offer.MERGED -> Unit
                        QueryBuffer.Offer.FULL -> {
                            Diagnostics.event("TUN queue_full")
                            runCatching { send(packet, Wire.failure(q)) }
                            counters.record(q, u.router.group(q.question.name.toString()), null, 1, 0, true)
                            refreshStats()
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
        if (session === u && tunnel != null) {
            if (SystemClock.elapsedRealtime() - attachedAt > 30_000) interfaceFailures = 0
            val state = stats.snapshot(status.value, u).copy(phase = Phase.ACTIVE)
            val choice = u.router.choice()
            if (choice.server.isNotEmpty() && state.review.selected != choice.server && !state.checking) {
                update(state.copy(review = state.review.copy(selected = choice.server, manual = choice.manual, clock = ReviewClock())))
                scheduleReview(u)
            } else update(state)
        }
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

    private var schedule: Job? = null

    private fun scheduleReview(u: Upstreams) {
        schedule?.cancel()
        if (!prefs.getBoolean("autoQuality", true) || tunnel == null) return
        schedule = scope.launch {
            while (session === u && tunnel != null) {
                val state = status.value
                val choice = u.router.choice()
                if (choice.manual) return@launch
                val wait = state.review.clock.next() - SystemClock.elapsedRealtime()
                if (wait > 0) delay(wait)
                else if (diagnostics?.isActive == true) delay(1000)
                else {
                    checkServices(false)
                    return@launch
                }
            }
        }
    }

    private fun chooseServer(server: String) {
        val u = session ?: return
        val state = status.value
        if (tunnel == null || state.checking || state.testing || server !in u.router.reviewHosts) return
        if (!state.review.rows.any { it.server == server && it.replies.values.any { sample -> sample.code > 0 } }) return
        if (!u.router.choose(u.router.choice(), server, true)) return
        schedule?.cancel()
        update(state.copy(review = state.review.copy(selected = server, manual = true, failures = 0)))
        report(u)
    }

    private fun checkServices(requested: Boolean) {
        val u = session ?: return
        if (tunnel == null || diagnostics?.isActive == true) return
        val router = u.router
        val choice = router.choice()
        if (choice.manual && !requested) return
        val start = SystemClock.elapsedRealtime()
        val previous = status.value.review.copy(selected = choice.server.ifEmpty { router.initialServer() })
        val full = requested || start >= previous.clock.all
        update(status.value.copy(checking = true))
        diagnostics = scope.launch {
            try {
                val measured = compareSites(router.reviewHosts, router.policy.host, previous, full, start, u::measure)
                val next = measured.copy(clock = previous.clock.after(start, full, prefs.getInt("reviewSpeed", 1)))
                ensureActive()
                ensureActiveSession(u)
                if (tunnel == null) return@launch
                val accepted = router.choose(choice, next.selected, false)
                val latest = router.choice()
                update(status.value.copy(review = if (accepted) next else next.copy(
                    selected = latest.server, manual = latest.manual, clock = ReviewClock())))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Diagnostics.event("QUALITY failure=${errorLabel(e)}")
                update(status.value.copy(review = previous.copy(clock = previous.clock.after(start, true, prefs.getInt("reviewSpeed", 1)))))
            } finally {
                if (isActive && session === u && tunnel != null) {
                    update(status.value.copy(checking = false))
                    report(u)
                    scheduleReview(u)
                }
            }
        }
    }

    private fun closeTunnel() {
        schedule?.cancel()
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
        handover?.cancel()
        handover = null
        candidate = null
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
