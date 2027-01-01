package io.github.alekkseir.unidns

import org.xbill.DNS.Message

data class Performance(
    val since: Long = 0, val failures: Int = 0, val hits: Int = 0, val merged: Int = 0,
    val overloaded: Int = 0, val averageMs: Long = 0, val resolvers: List<ResolverStats> = emptyList(),
    val history: List<SwitchInfo> = emptyList(), val retryAt: Long = 0, val confirming: Boolean = false
)

// Track completions on the IO workers. The UI samples these counters at most
// four times a second, even if a large batch completes together.
internal class SessionStats(private val since: Long) {
    private var count = 0
    private var failures = 0
    private var hits = 0
    private var merged = 0
    private var overloaded = 0
    private var duration = 0L
    private var mobile = 0
    private var extended = 0
    private var fallbacks = 0
    private var last: MobileRoute? = null
    private var robin = RobinStatus()

    @Synchronized fun record(q: Message, group: Group, result: Answer?, size: Int, elapsed: Long,
                             busy: Boolean = false) {
        count += size
        merged += size - 1
        if (busy) overloaded += size
        if (result == null) failures += size else duration += elapsed * size
        if (result?.cached == true) hits += size
        if (group == Group.GEMINI) {
            mobile += size
            last = MobileRoute(result?.source.orEmpty(), result?.smart == true)
            val next = robin.observe(q, result)
            if (next !== robin) robin = next.copy(count = robin.count + size)
        } else if (group == Group.OTHER) {
            extended += size
            if (result?.smart != true) fallbacks += size
        }
    }

    @Synchronized fun snapshot(old: Status, u: Upstreams) = old.copy(
        dns = u.router.current.get(), smart = u.router.special.get(), smartFallback = u.router.smartFallback,
        switches = u.router.switches.get(), queries = count, mobileQueries = mobile, lastMobile = last,
        robin = robin, extendedQueries = extended, extendedFallbacks = fallbacks,
        performance = Performance(since, failures, hits, merged, overloaded, duration / maxOf(1, count - failures),
            u.profile.summary(), u.router.history)
    )
}
