package io.github.alekkseir.unidns

// No queried domain names or response addresses. One profile per transport, kept for the life of the service.
internal class NetworkProfile(val cellular: Boolean = false) {
    private class Metric {
        var good = 0
        var bad = 0
        var streak = 0
        var latency = 0L
        var lastOk: Long? = null
        var lastFailure = 0L
        var reliability = 1.0

        fun score(now: Long): Double {
            val age = lastOk?.let { now - it } ?: Long.MAX_VALUE
            return reliability * 100 - 12 * streak - minOf(latency, 4000) / 100.0 -
                if (age > 600_000) 15 else 0
        }
    }

    private val metrics = mutableMapOf<Pair<Group, String>, Metric>()

    @Synchronized fun record(group: Group, host: String, ms: Long, ok: Boolean, now: Long) {
        val m = metrics.getOrPut(group to host) { Metric() }
        m.reliability = m.reliability * .8 + if (ok) .2 else 0.0
        if (ok) {
            m.latency = if (m.good == 0) ms else (3 * m.latency + ms) / 4
            m.good++
            m.streak = 0
            m.lastOk = now
        } else {
            m.lastFailure = now
            m.bad++
            m.streak++
        }
    }

    // Honor the user's first choice. Only promote a proven backup over a struggling
    // alternative. An untried list keeps its ordering.
    @Synchronized fun ranked(group: Group, ready: List<Resolver>, now: Long): List<Resolver> {
        if (ready.size < 2) return ready
        val first = metrics[group to ready.first().name] ?: return ready
        if (first.streak < 2 || now - first.lastFailure >= 60_000) return ready
        val best = ready.drop(1).filter {
            val m = metrics[group to it.name]
            m != null && m.good > 0 && m.streak == 0 && now - (m.lastOk ?: 0L) <= 600_000
        }.maxByOrNull { metrics.getValue(group to it.name).score(now) } ?: return ready
        return listOf(best) + (ready - best)
    }

    @Synchronized fun timeoutMs(host: String): Long {
        val m = metrics[Group.PUBLIC to host]
        val floor = if (cellular) 3500L else 2000L
        val normal = if (cellular) 4500L else 2600L
        val estimate = if (m == null || m.good < 3) normal else 1000 + 3 * m.latency
        return (maxOf(floor, estimate) + 750L * (m?.streak ?: 0)).coerceAtMost(6000)
    }

    @Synchronized fun parallelism(): Int {
        val slow = metrics.any { (key, m) ->
            key.first == Group.PUBLIC && (m.streak > 0 || m.latency > 1000)
        }
        return if (slow) 8 else if (cellular) 12 else 16
    }

    @Synchronized fun summary(): List<ResolverStats> = metrics.map { (key, m) ->
        ResolverStats(key.first.name, key.second, m.good, m.bad, m.latency)
    }
}

data class ResolverStats(val group: String, val host: String, val ok: Int, val failed: Int, val latency: Long)

// A burst of concurrent timeouts counts as a single outage. Ignore late failures
// from attempts which started before a more recent successful reply.
internal class Cooldowns {
    private class State(var until: Long = 0, var streak: Int = 0, var lastOk: Long = Long.MIN_VALUE)
    private val entries = mutableMapOf<Pair<Group, String>, State>()
    @Synchronized fun remaining(key: Pair<Group, String>, now: Long): Long =
        entries[key]?.let { maxOf(0, it.until - now) } ?: 0

    @Synchronized fun success(key: Pair<Group, String>, now: Long) {
        entries[key] = State(lastOk = now)
    }

    @Synchronized fun fail(key: Pair<Group, String>, start: Long, now: Long): Long {
        val state = entries.getOrPut(key) { State() }
        if (state.lastOk > start) return 0
        if (state.until <= now) {
            state.until = now + minOf(300_000L, 5000L shl minOf(state.streak++, 6))
        }
        return state.until - now
    }
}

internal data class Decision(val useTunnel: Boolean, val waitMs: Long, val reason: String)

internal class Recovery {
    private var fallback = false
    private var failures = 0
    private var successes = 0
    private val delays = longArrayOf(5000, 10000, 20000, 30000, 60000)

    fun check(ok: Boolean, active: Boolean, urgent: Boolean, interactive: Boolean): Decision {
        if (!ok) {
            successes = 0
            if (active && failures == 0 && !urgent) {
                failures++
                return Decision(true, 1000, "confirm_failure")
            }
            if (!fallback) failures = 0
            fallback = true
            return Decision(false, delays[minOf(failures++, delays.lastIndex)], "public_unavailable")
        }
        successes++
        if (fallback && successes < 2) return Decision(false, 2500, "confirm_recovery")
        val reason = if (fallback) "recovered" else "healthy"
        failures = 0
        fallback = false
        val interval = when {
            !interactive -> 300_000L
            successes >= 4 -> 180_000L
            else -> 60_000L
        }
        return Decision(true, interval, reason)
    }
}

data class SwitchInfo(val from: String, val to: String, val reason: String, val at: Long = System.currentTimeMillis())
