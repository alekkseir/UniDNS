package io.github.alekkseir.unidns

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.xbill.DNS.*
import java.net.InetAddress

class QualityTest {
    @Test fun detectPages() {
        assertEquals("region", classify(200, null, "Gemini пока не поддерживается <b>в вашей</b>&nbsp;стране").reason)
        assertEquals("region", classify(200, null, "Gemini isn&#39;t currently supported in your country").reason)
        assertEquals("blocked", classify(200, null, "Unable to load site").reason)
        assertEquals("unknown", classify(200, null, "<script>ok()</script>").reason)
        assertTrue(classify(200, null, "<title>Welcome</title><script>Access denied</script>").good)
        assertEquals("region", classify(302, "/unavailable", null).reason)
        for (code in listOf(204, 302, 403)) assertFalse(classify(code, null, null).good)
        assertFalse(publicProbeAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(publicProbeAddress(InetAddress.getByName("100.64.1.2")))
    }
    @Test fun pageCountBeforeSpeed() {
        fun row(name: String, vararg replies: Pair<Int, Long>) = ServerRow(name,
            services.keys.zip(replies.map { Website(it.first, webMs = it.second) }).toMap())
        val fast = row("fast", 403 to 78L, 302 to 78L, 200 to 375L)
        val better = row("better", 200 to 547L, 403 to 234L, 200 to 469L)
        val rows = listOf(fast, better)
        assertEquals("better", bestServer(rows, "fast", ""))
        assertEquals("better", bestServer(rows, "better", ""))
        assertEquals("old", bestServer(listOf(row("old", 200 to 800L), row("new", 200 to 600L)), "old", ""))
    }
    @Test fun independentTimersAndDegradation() = runBlocking {
        var fail = false
        val names = listOf("a","b")
        val run: (String, String) -> Website = { s, host ->
            Website(if (fail && s == "a" && host == "claude.ai") 403 else 200)
        }
        val initial = compareSites(names, "", ReviewState(), true, 0, run)
        assertEquals(120000L, initial.clock.next())
        val partial = compareSites(names, "", initial, false, 120000, run)
        assertSame(initial.rows[1], partial.rows[1])
        fail = true
        val slow = compareSites(names, "", partial, false, 240000, run)
        assertEquals("a", slow.selected)
        assertEquals(300000L, slow.clock.next())
        val all = compareSites(names, "", slow, true, 300000, run)
        assertEquals("b", all.selected)
        assertEquals(600000L, all.clock.all)
        val early = compareSites(names, "", slow, false, 280000, run)
        assertEquals("b", early.selected)
        assertEquals(300000L, early.clock.all)
        val pinned = compareSites(names, "a", initial, true, 0, run)
        assertFalse(pinned.rows[1].replies.containsKey("Gemini"))
        assertTrue(pinned.rows[0].replies.containsKey("Gemini"))
    }
    @Test fun manualChoiceSurvivesUntilFailureAndPinStays() {
        var fail = false
        val pool = listOf("a.example", "b.example").map { name ->
            Resolver(name) { bytes ->
                if (fail && name == "b.example") throw java.io.IOException()
                Message(bytes).apply {
                    header.setFlag(Flags.QR.toInt())
                    addRecord(ARecord(question.name, DClass.IN, 60, InetAddress.getByName("8.8.8.8")), Section.ANSWER)
                }.toWire()
            }
        }
        val shared = Router(emptyList(), pool, true, GeminiPolicy("a.example"), allDomains = true)
        shared.choose(shared.choice(), "b.example", true)
        assertEquals("b.example", shared.resolve(Wire.query("ordinary.example"))?.source)
        assertEquals("a.example", shared.resolve(Wire.query(ROBIN_HOST))?.source)
        val router = Router(emptyList(), pool, true, GeminiPolicy("a.example"))
        assertNull(router.resolve(Wire.query("ordinary.example")))
        val old = router.choice()
        assertTrue(router.choose(old, "b.example", true))
        assertFalse(router.choose(old, "a.example", false))
        assertEquals("b.example", router.resolve(Wire.query("chatgpt.com"))?.source)
        assertEquals("a.example", router.resolve(Wire.query(ROBIN_HOST))?.source)
        fail = true
        assertEquals("a.example", router.resolve(Wire.query("chatgpt.com"))?.source)
        assertFalse(router.choice().manual)
    }

    @Test fun onlyRecommendRecentImprovementsForTheAffectedSite() {
        fun sample(name: String, ms: Long, at: Long = 900, code: Int = 200) = ServerRow(name,
            mapOf("Claude" to Website(code, webMs = ms), "Gemini" to Website(code, webMs = ms)), at)
        val state = ReviewState(listOf(sample("current", 3000), sample("expired", 1, 200),
            sample("failed", 5, code = 403), sample("slower", 3500), sample("slow", 400), sample("fast", 125)), "current")
        assertEquals("fast", state.alternative("Claude", "current", 1000, 100)?.server)
        assertNull(state.alternative("Gemini", "current", 1000, 100))
        assertNull(state.alternative("Claude", "", 1001, 100))
        assertNull(state.copy(rows = state.rows.take(4)).alternative("Claude", "", 1000, 100))
        assertEquals(ReviewClock(60000, 180000), ReviewClock().after(0, true, 0))
        assertEquals(ReviewClock(300000, 900000), ReviewClock().after(0, true, 2))
        assertEquals(ReviewClock(120000, 300000), ReviewClock().after(0, true, -1))
    }
}
