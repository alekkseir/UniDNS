package io.github.alekkseir.unidns

import org.xbill.DNS.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

val services = linkedMapOf(
    "ChatGPT" to "chatgpt.com",
    "Claude" to "claude.ai",
    "Gemini" to "gemini.google.com"
)

internal val smartSuffixes = services.values + listOf(
    "openai.com", "oaistatic.com", "oaiusercontent.com", "anthropic.com", "claude.com"
)

// Exact names only. Some of these APIs are shared with Google Assistant.
// In selective mode, Google search and sign-in stay on ordinary DNS.
internal const val ROBIN_HOST = "robinfrontend-pa.googleapis.com"
internal val mobileHosts = setOf(
    ROBIN_HOST,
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

// Only a previously selected DoT host can be assigned. Removing it also revokes
// permission for broader DNS coverage, including when restoring stale preferences.
data class GeminiPolicy(val host: String = "", val extended: Boolean = false) {
    fun validated(allowed: List<String>, enabled: Boolean): GeminiPolicy =
        if (enabled && host.isNotEmpty() && host in allowed) this else GeminiPolicy()
}

internal enum class Group { PUBLIC, AI, GEMINI, OTHER }

internal fun groupFor(name: String, mobile: Boolean, extended: Boolean): Group {
    val host = name.lowercase().trimEnd('.')
    return when {
        host == "gemini.google.com" || host.endsWith(".gemini.google.com") -> Group.GEMINI
        mobile && isMobileHost(host) -> Group.GEMINI
        isSmartDomain(host) -> Group.AI
        mobile && extended -> Group.OTHER
        else -> Group.PUBLIC
    }
}

internal const val MAX_HOSTS = 8
internal val presets = listOf(
    "dns.geohide.ru", "dns.malw.link", "dns.dns-ai.ru", "d.webshiftvpn.ru",
    "free.pereval.top", "dns.magicdns.ru", "xbox-dns.ru", "dns.comss.one", "dns.bezmezhau.com"
)

fun parseHosts(input: String): List<String> {
    val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    return input.lowercase().split(Regex("[\\s,]+")).filter(String::isNotEmpty).distinct().also { hosts ->
        require(hosts.size <= MAX_HOSTS && hosts.all {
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
        if (r.rcode != Rcode.NOERROR && r.rcode != Rcode.NXDOMAIN) throw TransportError("dns_${Rcode.string(r.rcode)}")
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
data class Answer(val source: String, val data: ByteArray, val smart: Boolean, val cached: Boolean = false)

data class MobileRoute(val source: String, val smart: Boolean)

// Only retain the resolver and record status for one fixed endpoint. A late
// empty AAAA response must not obscure the outcome of an earlier IPv4 lookup.
data class AddressResult(val route: MobileRoute, val hasAddress: Boolean)

data class RobinStatus(
    val count: Int = 0,
    val ipv4: AddressResult? = null,
    val ipv6: AddressResult? = null
) {
    fun observe(query: Message, answer: Answer?): RobinStatus {
        if (!query.question.name.toString(true).equals(ROBIN_HOST, ignoreCase = true)) return this
        val type = query.question.type
        val next = copy(count = count + 1)
        if (type != Type.A && type != Type.AAAA) return next
        val route = MobileRoute(answer?.source.orEmpty(), answer?.smart == true)
        val found = answer != null && Message(answer.data).getSection(Section.ANSWER).any { it.type == type }
        val record = AddressResult(route, found)
        return if (type == Type.A) next.copy(ipv4 = record) else next.copy(ipv6 = record)
    }
}

class Router(
    private val regular: List<Resolver>,
    private val smart: List<Resolver>,
    private val mobile: Boolean = false,
    policy: GeminiPolicy = GeminiPolicy(),
    allDomains: Boolean = false,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    val policy = policy.validated(smart.map { it.name }, mobile)
    private val sharedAll = allDomains && !this.policy.extended && smart.isNotEmpty()
    private val hosts = smart.map { it.name }
    private val selected = smart.filter { it.name == this.policy.host }
    private val gemini = selected.ifEmpty { smart }
    private val websitePool = smart.ifEmpty { regular }
    val reviewHosts = websitePool.map { it.name }
    internal data class Choice(val server: String, val manual: Boolean)
    private val preferred = AtomicReference(Choice("", false))
    internal fun choice() = preferred.get()
    internal fun initialServer() = (if (smart.isEmpty()) current else special).get()
    internal fun choose(expected: Choice, server: String, manual: Boolean): Boolean {
        require(server in reviewHosts)
        if (!preferred.compareAndSet(expected, Choice(server, manual))) return false
        val reason = if (manual) "manual" else "quality"
        publish(if (smart.isEmpty()) current else special, server, reason, null)
        Diagnostics.event("QUALITY resolver=${resolverLabel(server, hosts)} reason=$reason")
        return true
    }

    internal fun direct(server: String, host: String): Message {
        require(host in services.values && (host != services["Gemini"] || policy.host.isEmpty() || policy.host == server))
        val resolver = websitePool.first { it.name == server }
        val bytes = Wire.query(host)
        val q = Wire.request(bytes)
        return Wire.valid(q, resolver.exchange(bytes)).also { require(usableAddress(it)) }
    }

    private val cooldowns = Cooldowns()
    internal var profile = NetworkProfile()
    @Volatile var history: List<SwitchInfo> = emptyList()
        private set
    val current = AtomicReference("")
    val special = AtomicReference("")
    private val geminiCurrent = AtomicReference("")
    private val otherCurrent = AtomicReference("")
    val switches = AtomicInteger()
    @Volatile var smartFallback = false
        private set

    internal fun group(name: String) = groupFor(name, mobile, policy.extended).let {
        if (it == Group.PUBLIC && sharedAll) Group.OTHER else it
    }

    // Health probes always validate the public rescue path. Keep cooldowns and switch
    // counters independent so a Gemini outage cannot sideline the ChatGPT resolver.
    fun resolve(bytes: ByteArray, probe: Boolean = false): Answer? =
        resolve(bytes, if (probe) "health" else "device")

    internal fun device(batch: QueryBuffer.Batch, cache: AddressCache): Answer? {
        val route = group(batch.q.question.name.toString())
        val trace = Diagnostics.lookup(batch.q, "device", route, hosts)
        return resolveQuery(batch.first.query, batch.q, route, false, trace, cache, batch.key)
    }

    // During an outage probe both public paths concurrently with the fixed health
    // name only. Commit one winner in preference order, regardless of completion order.
    internal suspend fun confirmPublic(): Boolean = coroutineScope {
        val replies = regular.map { resolver ->
            async(Dispatchers.IO) {
                val bytes = Wire.query("example.com")
                val q = Wire.request(bytes)
                val trace = Diagnostics.lookup(q, "health", Group.PUBLIC, hosts)
                attempt(listOf(resolver), bytes, q, Group.PUBLIC, true, trace, publish = false)
            }
        }.awaitAll()
        val winner = replies.firstOrNull { it != null } ?: return@coroutineScope false
        publish(current, winner.source, if (winner.source == regular.first().name) "priority" else "exchange_failure", null)
        true
    }

    @Synchronized private fun publish(active: AtomicReference<String>, name: String, reason: String, trace: LookupTrace?) {
        val before = active.getAndSet(name)
        if (before.isNotEmpty() && before != name) {
            switches.incrementAndGet()
            history = listOf(SwitchInfo(before, name, reason)) + history.take(19)
            val change = "switch_from=${resolverLabel(before, hosts)} reason=$reason"
            if (trace != null) trace.log(name, change)
            else Diagnostics.event("DNS resolver=${resolverLabel(name, hosts)} $change")
        }
    }

    // A user-requested test of each saved provider. A pinned Gemini target
    // stays on that provider. Never fall back or touch live routing state.
    internal fun testPlan(): Map<Resolver, Map<String, String>> = smart.associateWith { resolver ->
        services.filterKeys { it != "Gemini" || resolver in gemini }.mapValues { (service, site) ->
            if (service == "Gemini" && mobile) ROBIN_HOST else site
        }
    }

    internal fun testAddress(resolver: Resolver, name: String): Boolean {
        require(resolver in smart)
        val query = Wire.query(name)
        val q = Wire.request(query)
        val trace = Diagnostics.lookup(q, "resolver_test", group(name), hosts)
        trace?.log(resolver.name, "attempt=DoT")
        return try {
            val reply = Wire.valid(q, resolver.exchange(query))
            val count = reply.getSection(Section.ANSWER).count { it is ARecord }
            trace?.log(resolver.name, "answer=${Rcode.string(reply.rcode)} matching_records=$count")
            usableAddress(reply)
        } catch (e: Exception) {
            trace?.log(resolver.name, "failure=${errorLabel(e)}")
            false
        }
    }

    // A manual check must neither consume nor change the live resolver cooldowns.
    internal fun checkSite(bytes: ByteArray): Answer? =
        Router(regular, smart, mobile, policy, sharedAll, now).resolve(bytes, "website")

    private fun resolve(bytes: ByteArray, origin: String): Answer? {
        val probe = origin == "health"
        val q = Wire.request(bytes)
        val route = if (probe) Group.PUBLIC else group(q.question.name.toString())
        val trace = Diagnostics.lookup(q, origin, route, hosts)
        return resolveQuery(bytes, q, route, probe, trace)
    }

    private fun resolveQuery(
        bytes: ByteArray, q: Message, route: Group, probe: Boolean, trace: LookupTrace?,
        cache: AddressCache? = null, cacheKey: QuestionKey? = null
    ): Answer? {
        val began = now()
        val pool = when (route) {
            Group.GEMINI -> gemini
            Group.AI -> smart
            Group.OTHER -> if (sharedAll) smart else selected
            Group.PUBLIC -> emptyList()
        }
        if (pool.isNotEmpty()) {
            val result = attempt(pool, bytes, q, route, false, trace, cache, cacheKey,
                retryBefore = began + 6000)
            if (route == Group.AI || route == Group.GEMINI) smartFallback = result == null
            if (result != null) return result
            trace?.log("", "fallback=public")
        }
        return attempt(regular, bytes, q, Group.PUBLIC, probe, trace, cache, cacheKey,
            retryBefore = began + 9000).also {
            if (it == null) trace?.log("", "result=exhausted")
        }
    }

    private fun attempt(
        pool: List<Resolver>, bytes: ByteArray, q: Message, group: Group, probe: Boolean, trace: LookupTrace?,
        cache: AddressCache? = null, cacheKey: QuestionKey? = null, publish: Boolean = true,
        retryBefore: Long = Long.MAX_VALUE
    ): Answer? {
        val ai = group == Group.AI || group == Group.GEMINI
        val active = when (group) {
            Group.PUBLIC -> current
            Group.AI -> special
            Group.GEMINI -> geminiCurrent
            Group.OTHER -> otherCurrent
        }
        val time = now()
        val ready = pool.filter { cooldowns.remaining(group to it.name, time) == 0L }
        val baseline = if (probe) ready + (pool - ready.toSet()) else profile.ranked(group, ready, time)
        val shared = if (smart.isEmpty()) group == Group.PUBLIC else
            group == Group.AI || group == Group.GEMINI && policy.host.isEmpty() || group == Group.OTHER && sharedAll
        val choice = preferred.get()
        val choices = if (shared && choice.server.isNotBlank())
            baseline.sortedBy { it.name != choice.server } else baseline
        if (trace != null) for (resolver in pool - choices.toSet()) {
            val remaining = cooldowns.remaining(group to resolver.name, time)
            trace.log(resolver.name, "skip=cooldown remaining_ms=$remaining")
        }
        var reason = when {
            choices.firstOrNull() != ready.firstOrNull() -> "rating"
            choices.firstOrNull() != pool.firstOrNull() -> "cooldown"
            else -> "priority"
        }
        for ((index, resolver) in choices.withIndex()) {
            if (index > 0 && !probe && now() >= retryBefore) {
                trace?.log(resolver.name, "skip=retry_budget")
                break
            }
            val key = group to resolver.name
            val start = now()
            fun selected(data: ByteArray, cached: Boolean): Answer {
                if (publish && shared && choice.server.isNotEmpty()) {
                    // A late packet cannot undo a new manual or scheduled selection.
                    if (choice.server != resolver.name && preferred.compareAndSet(choice, Choice(resolver.name, false))) {
                        publish(if (smart.isEmpty()) current else special, resolver.name, "exchange_failure", trace)
                    }
                } else if (publish && (!shared || preferred.get() === choice)) publish(active, resolver.name, reason, trace)
                return Answer(resolver.name, data, group != Group.PUBLIC, cached)
            }
            if (cacheKey != null && cache != null) {
                cache.get(resolver.name, cacheKey, q.header.id, start)?.let {
                    trace?.log(resolver.name, "cache=hit")
                    return selected(it, true)
                }
            }
            try {
                trace?.log(resolver.name, "attempt=$group")
                val data = resolver.exchange(bytes)
                val response = Wire.valid(q, data)
                if (probe) require(usableAddress(response))
                if (ai && response.rcode == Rcode.NXDOMAIN) {
                    reason = "unusable_answer"
                    trace?.log(resolver.name, "reject=NXDOMAIN")
                    continue
                }
                // Some resolvers intentionally omit AAAA. Do not retry those over public DNS.
                if (ai && q.question.type == Type.A &&
                    response.getSection(Section.ANSWER).none { it is ARecord || it is CNAMERecord }) {
                    reason = "unusable_answer"
                    trace?.log(resolver.name, "reject=empty_A")
                    continue
                }
                trace?.log(resolver.name, "answer=${Rcode.string(response.rcode)} " +
                    "matching_records=${response.getSection(Section.ANSWER).count { it.type == q.question.type }}")
                val end = now()
                cooldowns.success(key, end)
                profile.record(group, resolver.name, end - start, true, end)
                if (cacheKey != null) cache?.put(resolver.name, cacheKey, response, end)
                return selected(data, false)
            } catch (e: Exception) {
                val end = now()
                val remaining = cooldowns.fail(key, start, end)
                if (remaining > 0) profile.record(group, resolver.name, end - start, false, end)
                reason = "exchange_failure"
                trace?.log(resolver.name, "failure=${errorLabel(e)} cooldown_ms=$remaining")
            }
        }
        return null
    }
}
