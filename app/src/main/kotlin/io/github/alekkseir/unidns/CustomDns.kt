package io.github.alekkseir.unidns

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.Message
import org.xbill.DNS.Rcode
import org.xbill.DNS.Section

internal enum class DnsIssue { FORMAT, DUPLICATE, FULL, NETWORK, TLS, TIMEOUT, CONNECTION, REPLY }

internal fun customHostname(input: String): String? {
    val host = input.trim().lowercase().removePrefix("tls://").removeSuffix(":853").removeSuffix(".")
    return runCatching { parseHosts(host).single() }.getOrNull()?.takeIf { it == host }
}

internal fun inputIssue(host: String?, saved: List<String>): DnsIssue? = when {
    host == null -> DnsIssue.FORMAT
    host in saved -> DnsIssue.DUPLICATE
    saved.size >= MAX_HOSTS -> DnsIssue.FULL
    else -> null
}

// Accept an address only for the question or an alias reachable from it.
// Exclude sinkhole replies such as 0.0.0.0 from the public-domain test.
internal fun usableAddress(reply: Message): Boolean {
    if (reply.rcode != Rcode.NOERROR) return false
    val answers = reply.getSection(Section.ANSWER)
    var name = reply.question.name
    val aliases = answers.filterIsInstance<CNAMERecord>().associate { it.name to it.target }
    val addresses = answers.filterIsInstance<ARecord>()
    repeat(aliases.size + 1) {
        if (addresses.any { record ->
            record.name == name && record.address.run {
                !isAnyLocalAddress && !isLoopbackAddress && !isLinkLocalAddress &&
                    !isSiteLocalAddress && !isMulticastAddress
            }
        }) return true
        name = aliases[name] ?: return false
    }
    return false
}

internal fun validateServer(exchange: (ByteArray) -> ByteArray): DnsIssue? {
    val query = Wire.query("example.com")
    val data = try {
        exchange(query)
    } catch (e: Exception) {
        val reason = errorLabel(e)
        return when {
            "handshake" in reason || "peer_unverified" in reason || "tls_error" in reason -> DnsIssue.TLS
            "timeout" in reason -> DnsIssue.TIMEOUT
            else -> DnsIssue.CONNECTION
        }
    }
    return try {
        if (usableAddress(Wire.valid(Wire.request(query), data))) null else DnsIssue.REPLY
    } catch (_: Exception) {
        DnsIssue.REPLY
    }
}

// Run on the IO dispatcher. Use the same physical network and TLS client as
// the VPN, with no rescue resolver to mask an unavailable candidate.
internal fun checkCustomDns(cm: ConnectivityManager, underlying: Network?, host: String): DnsIssue? {
    val net = underlying ?: cm.activeNetwork ?: return DnsIssue.NETWORK
    val caps = cm.getNetworkCapabilities(net) ?: return DnsIssue.NETWORK
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return DnsIssue.NETWORK
    return DotClient(net, caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)).use { client ->
        validateServer { client.exchange(host, it) }
    }
}
