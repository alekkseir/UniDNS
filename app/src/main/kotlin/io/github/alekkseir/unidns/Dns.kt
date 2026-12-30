package io.github.alekkseir.unidns

import org.xbill.DNS.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

val services = linkedMapOf(
    "ChatGPT" to "chatgpt.com",
    "Claude" to "claude.ai",
    "Gemini" to "gemini.google.com"
)

private val smartSuffixes = services.values + listOf(
    "openai.com", "oaistatic.com", "oaiusercontent.com", "anthropic.com", "claude.com"
)

// Exact names only. Some of these APIs are shared with Google Assistant.
// Never send all of googleapis.com, Google sign-in or search to a custom resolver.
internal val mobileHosts = setOf(
    "proactivebackend-pa.googleapis.com",
    "assistant-s3-pa.googleapis.com",
    "assistantfrontend-pa.googleapis.com",
    "generativelanguage.googleapis.com"
)

fun isMobileHost(name: String) = name.lowercase().trimEnd('.') in mobileHosts

fun isSmartDomain(name: String, mobile: Boolean = false): Boolean {
    val host = name.lowercase().trimEnd('.')
    if (mobile && isMobileHost(host)) return true
    return smartSuffixes.any { host == it || host.endsWith(".$it") }
}

fun parseHosts(input: String): List<String> {
    val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    return input.lowercase().split(Regex("[\\s,]+")).filter(String::isNotEmpty).distinct().also { hosts ->
        require(hosts.size <= 4 && hosts.all {
            it.length <= 253 && '.' in it && it.split('.').all(label::matches) &&
                it.substringAfterLast('.').any(Char::isLetter)
        })
    }
}

object Wire {
    fun query(host: String) = Message.newQuery(
        org.xbill.DNS.Record.newRecord(Name.fromString("$host."), Type.A, DClass.IN)
    ).toWire()

    fun request(data: ByteArray): Message {
        val q = Message(data)
        require(q.header.opcode == Opcode.QUERY && !q.header.getFlag(Flags.QR.toInt()))
        require(q.header.getCount(Section.QUESTION) == 1 && q.question.dClass == DClass.IN)
        require(q.header.getCount(Section.ANSWER) == 0 && q.header.getCount(Section.AUTHORITY) == 0)
        return q
    }

    fun valid(q: Message, data: ByteArray): Message {
        val r = Message(data)
        require(r.header.id == q.header.id && r.header.getFlag(Flags.QR.toInt()))
        require(r.header.opcode == Opcode.QUERY && !r.header.getFlag(Flags.TC.toInt()))
        require(r.header.getCount(Section.QUESTION) == 1 && r.question == q.question)
        require(r.rcode == Rcode.NOERROR || r.rcode == Rcode.NXDOMAIN)
        return r
    }

    fun failure(q: Message): ByteArray = Message(q.header.id).apply {
        header.setFlag(Flags.QR.toInt())
        header.setFlag(Flags.RA.toInt())
        if (q.header.getFlag(Flags.RD.toInt())) header.setFlag(Flags.RD.toInt())
        header.rcode = Rcode.SERVFAIL
        addRecord(q.question, Section.QUESTION)
    }.toWire()
}

class Resolver(val name: String, val exchange: (ByteArray) -> ByteArray)
data class Answer(val source: String, val data: ByteArray, val smart: Boolean)

data class SiteCheck(val source: String, val smart: Boolean, val code: Int? = null)
data class MobileRoute(val source: String, val smart: Boolean)

class Router(
    private val regular: List<Resolver>,
    private val smart: List<Resolver>,
    private val mobile: Boolean = false,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val retryAt = ConcurrentHashMap<String, Long>()
    val current = AtomicReference("")
    val special = AtomicReference("")
    val switches = AtomicInteger()
    @Volatile var smartFallback = false
        private set

    // A failed Smart DNS must never take ordinary sites down with it.
    fun resolve(bytes: ByteArray, probe: Boolean = false): Answer? {
        val q = Wire.request(bytes)
        val ai = !probe && smart.isNotEmpty() && isSmartDomain(q.question.name.toString(), mobile)
        if (ai) {
            attempt(smart, bytes, q, true, false)?.let {
                smartFallback = false
                return it
            }
            smartFallback = true
            special.set("")
        }
        return attempt(regular, bytes, q, false, probe)
    }

    private fun attempt(
        pool: List<Resolver>, bytes: ByteArray, q: Message, ai: Boolean, probe: Boolean
    ): Answer? {
        val active = if (ai) special else current
        val time = now()
        val ready = pool.filter { (retryAt[it.name] ?: 0L) <= time }
        val choices = if (ready.isEmpty() && probe) pool else ready
        for (resolver in choices) {
            try {
                val data = resolver.exchange(bytes)
                val response = Wire.valid(q, data)
                if (probe) require(response.getSection(Section.ANSWER).any { it is ARecord })
                if (ai && response.rcode == Rcode.NXDOMAIN) continue
                // Some resolvers intentionally omit AAAA. Do not retry those over public DNS.
                if (ai && q.question.type == Type.A &&
                    response.getSection(Section.ANSWER).none { it is ARecord || it is CNAMERecord }) continue
                retryAt.remove(resolver.name)
                val before = active.getAndSet(resolver.name)
                if (before.isNotEmpty() && before != resolver.name) switches.incrementAndGet()
                return Answer(resolver.name, data, ai)
            } catch (_: Exception) {
                retryAt[resolver.name] = now() + 30_000L
            }
        }
        return null
    }
}
