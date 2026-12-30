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

class Upstreams(private val network: Network, preferred: Provider, hosts: List<String>) {
    // All outbound sockets are bound to a non-VPN network, including bootstrap DNS.
    private val base = OkHttpClient.Builder()
        .socketFactory(network.socketFactory)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(1400, TimeUnit.MILLISECONDS)
        .callTimeout(2600, TimeUnit.MILLISECONDS)
        .build()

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
                    require(r.code == 200)
                    val body = requireNotNull(r.body)
                    require(body.contentType()?.subtype == "dns-message")
                    require(!body.source().request(65536))
                    body.bytes()
                }
            }
        },
        hosts.map { host -> Resolver(host) { dot(host, it) } }
    )

    private fun dot(host: String, data: ByteArray): ByteArray {
        val ip = network.getAllByName(host).first()
        network.socketFactory.createSocket().use { raw ->
            raw.connect(InetSocketAddress(ip, 853), 1500)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(raw, host, 853, true) as SSLSocket).use { tls ->
                tls.soTimeout = 2000
                tls.sslParameters = tls.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    serverNames = listOf(SNIHostName(host))
                }
                tls.startHandshake()
                DataOutputStream(tls.outputStream).apply {
                    writeShort(data.size)
                    write(data)
                    flush()
                }
                val input = DataInputStream(tls.inputStream)
                return ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
            }
        }
    }

    // Only on explicit request. No cookies, credentials, response body or redirect chains.
    fun check(host: String): Int {
        val result = requireNotNull(router.resolve(Wire.query(host)))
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
