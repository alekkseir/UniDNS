package io.github.alekkseir.unidns

import android.net.Network
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.xbill.DNS.ARecord
import org.xbill.DNS.Message
import org.xbill.DNS.Section
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.io.Closeable
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class Provider(val title: String, val host: String, val ip: String, val v6: String) {
    CLOUDFLARE("Cloudflare", "cloudflare-dns.com", "1.1.1.1", "2606:4700:4700::1111"),
    GOOGLE("Google", "dns.google", "8.8.8.8", "2001:4860:4860::8888")
}

private val dnsType = "application/dns-message".toMediaType()

internal class Upstreams(private val network: Network, preferred: Provider, hosts: List<String>, mobile: Boolean,
                         policy: GeminiPolicy, val profile: NetworkProfile, allDomains: Boolean = false) {
    // All outbound sockets are bound to a non-VPN network, including bootstrap DNS.
    private val base = OkHttpClient.Builder()
        .socketFactory(network.socketFactory)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(if (profile.cellular) 2400L else 1400L, TimeUnit.MILLISECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val dot = DotClient(network, profile.cellular)
    @Volatile private var closed = false
    private val hostOrder = hosts.toList()
    val router = Router(
        Provider.entries.sortedBy { it != preferred }.map { provider ->
            val client = base.newBuilder().dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname == provider.host)
                    return listOf(provider.ip, provider.v6).map(InetAddress::getByName)
                }
            }).build()
            Resolver(provider.title) { data ->
                check(!closed)
                val request = Request.Builder().url("https://" + provider.host + "/dns-query")
                    .header("Accept", dnsType.toString()).post(data.toRequestBody(dnsType)).build()
                val call = client.newCall(request)
                call.timeout().timeout(profile.timeoutMs(provider.title), TimeUnit.MILLISECONDS)
                call.execute().use { r ->
                    if (r.code != 200) throw TransportError("DoH_HTTP_${r.code}")
                    val body = requireNotNull(r.body)
                    require(body.contentType()?.subtype == "dns-message")
                    require(!body.source().request(65536))
                    body.bytes()
                }
            }
        },
        hosts.map { host -> Resolver(host) { dot.exchange(host, it) } }, mobile, policy, allDomains
    ) { android.os.SystemClock.elapsedRealtime() }.also { it.profile = profile }

    // Direct checks never use the live caches, cooldowns or a rescue provider.
    fun measure(server: String, host: String): Website {
        val start = SystemClock.elapsedRealtime()
        var dns = -1L
        val budget = if (profile.cellular) 6000L else 4000L
        val result = try {
            val reply = router.direct(server, host)
            val addresses = reply.getSection(Section.ANSWER).filterIsInstance<ARecord>().map { it.address }
                .filter { publicProbeAddress(it) }
            require(addresses.isNotEmpty())
            dns = SystemClock.elapsedRealtime() - start
            if (dns >= budget) throw SocketTimeoutException()
            val client = base.newBuilder().connectionPool(ConnectionPool()).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    require(hostname == host)
                    return addresses
                }
            }).callTimeout(budget - dns, TimeUnit.MILLISECONDS).build()
            try {
                check(!closed)
                val request = Request.Builder().url("https://$host/").header("Accept", "text/html, application/xhtml+xml")
                    .header("Accept-Language", "ru, en;q=0.8").build()
                client.newCall(request).execute().use { r ->
                    val type = r.body?.contentType()?.subtype
                    val html = if (r.code == 200 && (type == "html" || type == "xhtml+xml"))
                        r.peekBody(128L * 1024).string() else null
                    classify(r.code, r.header("Location"), html)
                }
            } finally { client.connectionPool.evictAll() }
        } catch (e: Exception) {
            Website(0, when {
                e is java.io.InterruptedIOException || "timeout" in errorLabel(e) -> "timeout"
                dns < 0 -> "dns"
                else -> "https"
            })
        }
        val total = SystemClock.elapsedRealtime() - start
        if (dns < 0) dns = total
        Diagnostics.event("HTTPS target=${targetLabel(host, false)} resolver=${resolverLabel(server, hostOrder)} " +
            "dns_ms=$dns https_ms=${total - dns} http=${result.code} result=${result.reason ?: "reply"}")
        return result.copy(dnsMs = dns, webMs = total - dns)
    }

    fun close() {
        closed = true
        dot.close()
        base.dispatcher.cancelAll()
        base.connectionPool.evictAll()
    }
}

// A socket belongs to one validated network and one authenticated hostname.
// Borrow it exclusively and keep at most one idle connection per host.
internal class DotClient(private val network: Network, private val cellular: Boolean = false) : Closeable {
    private data class Connection(val raw: Socket, val tls: SSLSocket, val saved: Long)
    private val idle = ConcurrentHashMap<String, Connection>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var closed = false

    private fun discard(raw: Socket) {
        sockets.remove(raw)
        runCatching { raw.close() }
    }

    override fun close() {
        closed = true
        idle.clear()
        sockets.forEach { discard(it) }
    }

    fun exchange(host: String, data: ByteArray): ByteArray {
        check(!closed)
        val start = SystemClock.elapsedRealtime()
        val end = start + if (cellular) 5500 else 4000
        idle.remove(host)?.let { connection ->
            if (start - connection.saved < 20_000) {
                try {
                    return request(host, connection.raw, connection.tls, data, end)
                } catch (_: java.io.IOException) {
                    // The peer may have closed an idle stream. Reconnect once.
                }
            } else discard(connection.raw)
        }
        check(!closed)
        val ips = try {
            dotCandidates(network.getAllByName(host).toList())
        } catch (e: Exception) {
            throw TransportError("bootstrap", e)
        }
        if (ips.isEmpty()) throw TransportError("bootstrap_empty")
        val failures = mutableListOf<String>()
        for (ip in ips) {
            check(!closed)
            try {
                val raw = network.socketFactory.createSocket()
                sockets.add(raw)
                try {
                    check(!closed)
                    stage("tcp853") { raw.connect(InetSocketAddress(ip, 853), remaining(end, 1500)) }
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val tls = factory.createSocket(raw, host, 853, true) as SSLSocket
                    tls.soTimeout = remaining(end, 2000)
                    tls.sslParameters = tls.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        serverNames = listOf(SNIHostName(host))
                    }
                    stage("tls") { tls.startHandshake() }
                    return request(host, raw, tls, data, end)
                } catch (e: Exception) {
                    discard(raw)
                    throw e
                }
            } catch (e: java.io.IOException) {
                val family = if (ip.address.size == 4) "v4" else "v6"
                failures += "${family}_${errorLabel(e)}"
            }
        }
        throw TransportError(failures.joinToString("+"))
    }

    private fun remaining(end: Long, cap: Int): Int {
        val left = end - SystemClock.elapsedRealtime()
        if (left <= 0) throw SocketTimeoutException()
        return minOf(left.toInt(), if (cellular) cap + 800 else cap)
    }

    private inline fun <T> stage(name: String, block: () -> T): T = try {
        block()
    } catch (e: java.io.IOException) {
        throw TransportError(name, e)
    }

    private fun request(host: String, raw: Socket, tls: SSLSocket, data: ByteArray, end: Long): ByteArray {
        try {
            val reply = stage("dot_io") {
                tls.soTimeout = remaining(end, 2000)
                DataOutputStream(tls.outputStream).apply {
                    writeShort(data.size)
                    write(data)
                    flush()
                }
                val input = DataInputStream(tls.inputStream)
                ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
            }
            Wire.valid(Wire.request(data), reply)
            val conn = Connection(raw, tls, SystemClock.elapsedRealtime())
            if (closed || idle.putIfAbsent(host, conn) != null) discard(raw)
            else if (closed && idle.remove(host, conn)) discard(raw)
            return reply
        } catch (e: Exception) {
            discard(raw)
            throw e
        }
    }
}

// Keep the two-attempt limit. When no other family is available a second
// address of the same family is preferable to skipping straight to fallback.
internal fun dotCandidates(addresses: List<InetAddress>): List<InetAddress> {
    val unique = addresses.distinct()
    val families = unique.distinctBy { it.address.size }
    return if (families.size > 1) families else unique.take(2)
}

internal fun publicProbeAddress(ip: InetAddress): Boolean {
    val octets = ip.address.map { it.toInt() and 255 }
    if (octets.size != 4 || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress) return false
    val (a, b, c) = octets
    return a in 1..223 && !(a == 100 && b in 64..127) && !(a == 198 && b in 18..19) &&
        !(a == 192 && b == 0 && c in listOf(0, 2)) && !(a == 198 && b == 51 && c == 100) &&
        !(a == 203 && b == 0 && c == 113)
}
