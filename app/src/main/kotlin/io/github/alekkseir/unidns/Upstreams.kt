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
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class Provider(val title: String, val host: String, val ip: String, val v6: String) {
    CLOUDFLARE("Cloudflare", "cloudflare-dns.com", "1.1.1.1", "2606:4700:4700::1111"),
    GOOGLE("Google", "dns.google", "8.8.8.8", "2001:4860:4860::8888")
}

private val dnsType = "application/dns-message".toMediaType()

class Upstreams(private val network: Network, preferred: Provider, hosts: List<String>, mobile: Boolean, policy: GeminiPolicy) {
    // All outbound sockets are bound to a non-VPN network, including bootstrap DNS.
    private val base = OkHttpClient.Builder()
        .socketFactory(network.socketFactory)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(1400, TimeUnit.MILLISECONDS)
        .callTimeout(2600, TimeUnit.MILLISECONDS)
        .build()

    private val dot = DotClient(network)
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
                val request = Request.Builder().url("https://" + provider.host + "/dns-query")
                    .header("Accept", dnsType.toString()).post(data.toRequestBody(dnsType)).build()
                client.newCall(request).execute().use { r ->
                    if (r.code != 200) throw TransportError("DoH_HTTP_${r.code}")
                    val body = requireNotNull(r.body)
                    require(body.contentType()?.subtype == "dns-message")
                    require(!body.source().request(65536))
                    body.bytes()
                }
            }
        },
        hosts.map { host -> Resolver(host) { dot.exchange(host, it) } }, mobile, policy
    )

    // Only on explicit request. No cookies, credentials, response body or redirect chains.
    fun check(host: String): SiteCheck {
        val result = router.checkSite(Wire.query(host)) ?: return SiteCheck("", false)
        val start = System.nanoTime()
        val response = runCatching { httpCode(host, result) }
        val code = response.getOrNull()
        val outcome = code?.let { "http=$it" } ?: "failure=${errorLabel(response.exceptionOrNull()!!)}"
        Diagnostics.event("HTTPS target=${targetLabel(host, false)} resolver=${resolverLabel(result.source, hostOrder)} " +
            "elapsed_ms=${(System.nanoTime() - start) / 1_000_000} $outcome")
        return SiteCheck(result.source, result.smart, code)
    }

    private fun httpCode(host: String, result: Answer): Int {
        val addresses = Message(result.data).getSection(Section.ANSWER)
            .filterIsInstance<ARecord>().map { it.address }.filterNot {
                it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress ||
                    it.isSiteLocalAddress || it.isMulticastAddress
            }
        require(addresses.isNotEmpty())
        val client = base.newBuilder().connectionPool(ConnectionPool()).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                require(hostname == host)
                return addresses
            }
        }).callTimeout(5, TimeUnit.SECONDS).build()
        return try {
            val request = Request.Builder().url("https://$host/").head().build()
            client.newCall(request).execute().use { it.code }
        } finally {
            client.connectionPool.evictAll()
        }
    }

    fun close() {
        base.dispatcher.cancelAll()
        base.connectionPool.evictAll()
    }
}

internal class DotClient(private val network: Network) {
    fun exchange(host: String, data: ByteArray): ByteArray {
        val ips = try {
            dotCandidates(network.getAllByName(host).toList())
        } catch (e: Exception) {
            throw TransportError("bootstrap", e)
        }
        if (ips.isEmpty()) throw TransportError("bootstrap_empty")
        val failures = mutableListOf<String>()
        for (ip in ips) {
            try {
                return dotAt(host, ip, data)
            } catch (e: java.io.IOException) {
                val family = if (ip.address.size == 4) "v4" else "v6"
                failures += "${family}_${errorLabel(e)}"
            }
        }
        throw TransportError(failures.joinToString("+"))
    }

    private inline fun <T> stage(name: String, block: () -> T): T = try {
        block()
    } catch (e: java.io.IOException) {
        throw TransportError(name, e)
    }

    private fun dotAt(host: String, ip: InetAddress, data: ByteArray): ByteArray {
        network.socketFactory.createSocket().use { raw ->
            stage("tcp853") { raw.connect(InetSocketAddress(ip, 853), 1500) }
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(raw, host, 853, true) as SSLSocket).use { tls ->
                tls.soTimeout = 2000
                tls.sslParameters = tls.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    serverNames = listOf(SNIHostName(host))
                }
                stage("tls") { tls.startHandshake() }
                return stage("dot_io") {
                    DataOutputStream(tls.outputStream).apply {
                        writeShort(data.size)
                        write(data)
                        flush()
                    }
                    val input = DataInputStream(tls.inputStream)
                    ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
                }
            }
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
