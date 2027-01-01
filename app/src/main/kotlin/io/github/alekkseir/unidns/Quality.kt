package io.github.alekkseir.unidns

import kotlinx.coroutines.*

data class Website(val code: Int, val reason: String? = null, val dnsMs: Long = 0, val webMs: Long = 0) {
    val total get() = dnsMs + webMs
    val good get() = code == 200 && reason == null
}

data class ServerRow(val server: String, val replies: Map<String, Website>, val updated: Long = System.currentTimeMillis()) {
    // When Gemini is pinned its result cannot influence the shared server.
    fun eligible(pin: String) = replies.filterKeys { pin.isEmpty() || it != "Gemini" }.values
    fun degraded(pin: String) = eligible(pin).any { !it.good || it.total >= 2500 }
}

internal val intervals = listOf(1 to 3, 2 to 5, 5 to 15)
internal fun timing(index: Int) = intervals.getOrNull(index) ?: intervals[1]

// Never suggest a different server for a pinned service. Prefer routes that
// also serve the other websites. Old results are not evidence of availability.
internal fun ReviewState.alternative(site: String, pin: String, now: Long, lifetime: Long): ServerRow? {
    if (site == "Gemini" && pin.isNotEmpty()) return null
    val current = rows.find { it.server == selected }?.replies?.get(site)
    return rows.filter { it.server != selected && it.replies[site]?.good == true &&
        (current?.good != true || it.replies.getValue(site).total < current.total) &&
        now - it.updated in 0..lifetime }
        .sortedWith(compareByDescending<ServerRow> { row -> row.eligible(pin).count { it.good } }
            .thenBy { it.replies.getValue(site).total }).firstOrNull()
}

data class ReviewClock(val active: Long = 0, val all: Long = 0) {
    fun after(start: Long, full: Boolean, speed: Int = 1): ReviewClock {
        val (activeMinutes, allMinutes) = timing(speed)
        return ReviewClock(start + activeMinutes * 60_000L, if (full) start + allMinutes * 60_000L else all)
    }
    fun next() = minOf(active, all)
}

data class ReviewState(
    val rows: List<ServerRow> = emptyList(), val selected: String = "", val manual: Boolean = false,
    val clock: ReviewClock = ReviewClock(), val failures: Int = 0
)

internal fun bestServer(rows: List<ServerRow>, current: String, pin: String): String {
    data class Score(val host: String, val count: Int, val fast: Int, val cost: Long)
    val scores = rows.map { row ->
        val good = row.eligible(pin).filter { it.good }
        Score(row.server, good.size, good.count { it.total < 2500 }, good.sumOf { it.total })
    }
    val old = scores.find { it.host == current } ?: return current
    val top = scores.sortedWith(compareByDescending<Score> { it.count }.thenByDescending { it.fast }.thenBy { it.cost }).first()
    if (top.count == 0) return current
    return if (top.count > old.count || top.fast > old.fast ||
        old.cost - top.cost >= 500 && top.cost * 5 <= old.cost * 4) top.host else current
}

internal fun classify(code: Int, location: String?, html: String?): Website {
    if (code in 300..399) {
        val path = location.orEmpty().substringBefore('?').substringBefore('#').lowercase()
        return Website(code, if (listOf("/unavailable", "/unsupported-country", "/restricted-region").any { it in path })
            "region" else "redirect")
    }
    if (code == 204) return Website(code, "empty")
    if (code != 200) return Website(code, "http")
    if (html == null) return Website(code, "unknown")
    if (html.isEmpty()) return Website(code, "empty")
    val page = html.lowercase()
    // Linear scan. Exclude translation bundles, comments and unfinished scripts.
    val text = buildString {
        var i = 0
        while (i < page.length) {
            val start = page.indexOf('<', i)
            if (start == -1) { append(page, i, page.length); break }
            append(page, i, start).append(' ')
            val end = when {
                page.startsWith("<!--", start) -> "-->"
                page.startsWith("<script", start) -> "</script>"
                page.startsWith("<style", start) -> "</style>"
                else -> ">"
            }
            val stop = page.indexOf(end, start)
            if (stop == -1) break
            i = stop + end.length
        }
    }.replace(Regex("&(apos|rsquo|#39|#x27);|’"), "'").replace("…", "...")
        .replace(Regex("&nbsp;|&#160;|[\\s\\u00a0]+"), " ").replace(Regex(" +"), " ").trim()
    val reason = when {
        text.isBlank() -> "unknown"
        listOf("only available in certain regions", "app unavailable", "unsupported country",
            "not available in your region", "not available in your country", "not yet available in your country",
            "isn't available in your region", "isn't available in your country", "isn't currently supported in your country",
            "isn't supported in your country", "not supported in your country", "не поддерживается в вашей стране",
            "недоступен в вашей стране", "недоступен в вашем регионе", "недоступно в вашем регионе").any { it in text } -> "region"
        listOf("unable to load site", "access denied", "just a moment...", "verify you are human",
            "you have been blocked", "доступ запрещен", "доступ запрещён").any { it in text } -> "blocked"
        else -> null
    }
    return Website(code, reason)
}

// Run in the VPN service (or an isolated preview), never on its packet reader.
internal suspend fun compareSites(
    servers: List<String>, pin: String, old: ReviewState, full: Boolean, start: Long,
    measure: (String, String) -> Website
): ReviewState = coroutineScope {
    val active = old.selected.takeIf { it in servers } ?: servers.first()
    val partial = !full && old.rows.isNotEmpty()
    val fresh = mutableMapOf<String, ServerRow>()
    suspend fun sample(hosts: List<String>) {
        for (batch in hosts.chunked(2)) {
            ensureActive()
            batch.map { server ->
                async {
                    val sites = services.filterKeys { it != "Gemini" || pin.isBlank() || pin == server }
                    val results = sites.map { (name, site) ->
                        async(Dispatchers.IO) { name to measure(server, site) }
                    }.awaitAll().toMap()
                    ServerRow(server, results)
                }
            }.awaitAll().forEach { fresh[it.server] = it }
        }
    }
    if (partial) sample(listOf(active) + listOf(pin).filter { it.isNotBlank() && it != active })
    val current = fresh[active]
    val failed = if (current?.degraded(pin) == true) old.failures + 1 else 0
    val compare = current == null || failed >= 2 || current.eligible(pin).none { it.good }
    if (compare) sample(servers.filterNot { it in fresh })
    val rows = servers.map { host -> fresh[host] ?: old.rows.first { it.server == host } }
    ReviewState(rows, if (compare) bestServer(rows, active, pin) else active,
        clock = old.clock.after(start, full || old.clock.all == 0L), failures = if (compare) 0 else failed)
}
