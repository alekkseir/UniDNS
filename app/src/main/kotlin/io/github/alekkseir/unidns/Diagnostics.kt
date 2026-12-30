package io.github.alekkseir.unidns

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.xbill.DNS.Message
import org.xbill.DNS.Type

// One private capture, including after process death. Disk operations run on a
// single worker. Never block the tunnel or the UI on a document provider.
internal class LogStore(dir: File, private val limit: Int = 256 * 1024) {
    private val current = File(dir, "dns-current.log")
    private val previous = File(dir, "dns-previous.log")

    fun clear() {
        for (f in listOf(previous, current)) check(f.delete() || !f.exists())
    }

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray()
        if (current.length() + bytes.size > limit) {
            check(previous.delete() || !previous.exists())
            check(current.renameTo(previous))
        }
        current.appendBytes(bytes)
    }

    fun available() = current.length() > 0 || previous.length() > 0
    fun read() = listOf(previous, current).filter { it.exists() }.joinToString("") { it.readText() }
}

internal val presets = listOf("dns.geohide.ru", "dns.malw.link", "dns.dns-ai.ru", "d.webshiftvpn.ru")

internal fun resolverLabel(name: String, hosts: List<String>) = when (name) {
    "" -> "none"
    "Google", "Cloudflare", in presets -> name
    else -> "custom-${hosts.indexOf(name) + 1}"
}

private val validName = Regex("[a-z0-9._-]{1,253}")
internal fun targetLabel(name: String, includeNames: Boolean): String {
    val host = name.lowercase().trimEnd('.')
    return when {
        host in mobileHosts -> host
        includeNames && validName.matches(host) -> host
        else -> smartSuffixes.firstOrNull { host == it || host.endsWith(".$it") } ?: "other"
    }
}

// Exception messages and stack traces can contain addresses or user data.
internal class TransportError(val stage: String, cause: Throwable? = null) : IOException(cause)
internal fun errorLabel(e: Throwable): String = when (e) {
    is TransportError -> e.stage + (e.cause?.let { "_${errorLabel(it)}" } ?: "")
    is java.net.UnknownHostException -> "unknown_host"
    is java.net.SocketTimeoutException -> "timeout"
    is javax.net.ssl.SSLHandshakeException -> "handshake"
    is javax.net.ssl.SSLPeerUnverifiedException -> "peer_unverified"
    is javax.net.ssl.SSLException -> "tls_error"
    is java.net.ConnectException -> "connect_failed"
    is java.net.NoRouteToHostException -> "unreachable"
    is java.io.EOFException -> "eof"
    is java.io.InterruptedIOException -> "interrupted_or_timeout"
    is java.net.SocketException -> "socket_error"
    is IOException -> "io_error"
    is SecurityException -> "permission"
    is IllegalArgumentException -> "invalid_data"
    else -> "internal_error"
}

internal object Diagnostics {
    const val DURATION = 600_000L
    val recording = MutableStateFlow(false)
    val failed = MutableStateFlow(false)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "UniDNS log").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val pending = AtomicInteger()

    private class Session(val store: LogStore, val names: Boolean, val clock: () -> Long) {
        val expires = clock() + DURATION
        val dropped = AtomicInteger()
        val sequence = AtomicInteger()
    }
    @Volatile private var active: Session? = null

    @Synchronized fun start(
        dir: File, names: Boolean, header: String,
        clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    ) {
        if (active != null) return
        val s = Session(LogStore(dir), names, clock)
        failed.value = false
        enqueue(s, "START names=$names $header", reset = true)
        active = s
        recording.value = true
        scope.launch {
            delay(DURATION)
            synchronized(this@Diagnostics) { if (active === s) stop() }
        }
    }

    @Synchronized fun stop() {
        val s = active ?: return
        active = null
        recording.value = false
        enqueue(s, "STOP")
    }

    // Reject events from lookups that started during a previous recording.
    private fun session(): Session? {
        val s = active ?: return null
        if (s.clock() < s.expires) return s
        synchronized(this) { if (active === s) stop() }
        return null
    }

    fun event(message: String) {
        val s = session() ?: return
        write(s, message)
    }

    fun lookup(q: Message, origin: String, group: Group, hosts: List<String>): LookupTrace? {
        val s = session() ?: return null
        val id = s.sequence.incrementAndGet()
        val target = targetLabel(q.question.name.toString(true), s.names)
        val type = Type.string(q.question.type)
        return LookupTrace(hosts) { detail ->
            write(s, "id=$id origin=$origin group=$group target=$target type=$type $detail")
        }
    }

    @Synchronized private fun write(s: Session, message: String) {
        if (session() !== s) return
        if (pending.get() >= 256) s.dropped.incrementAndGet() else enqueue(s, message)
    }

    private fun enqueue(s: Session, message: String, reset: Boolean = false) {
        val time = System.currentTimeMillis()
        pending.incrementAndGet()
        scope.launch {
            try {
                if (reset) s.store.clear()
                val lost = s.dropped.getAndSet(0)
                val prefix = if (lost > 0) "dropped_events=$lost " else ""
                s.store.append("${Instant.ofEpochMilli(time)} $prefix$message")
            } catch (_: Exception) {
                synchronized(this@Diagnostics) {
                    if (active === s || active == null) {
                        active = null
                        failed.value = true
                        recording.value = false
                    }
                }
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    suspend fun hasLog(dir: File) = withContext(worker) { LogStore(dir).available() }
    suspend fun snapshot(dir: File) = withContext(worker) { LogStore(dir).read() }
    suspend fun clear(dir: File) = withContext(worker) {
        check(active == null)
        LogStore(dir).clear()
        failed.value = false
    }
}

internal class LookupTrace(private val hosts: List<String>, private val emit: (String) -> Unit) {
    private val start = System.nanoTime()
    fun log(source: String, result: String) {
        val ms = (System.nanoTime() - start) / 1_000_000
        emit("resolver=${resolverLabel(source, hosts)} elapsed_ms=$ms $result")
    }
}
