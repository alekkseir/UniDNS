package io.github.alekkseir.unidns

import org.junit.Assert.*
import org.junit.Test
import org.xbill.DNS.*
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

class StabilityTest {
    @Test fun activeTunnelSurvivesOneRoutineProbeFailure() {
        val r = Recovery()
        assertTrue(r.check(true, false, false, true).useTunnel)
        assertEquals(Decision(true, 1000, "confirm_failure"), r.check(false, true, false, true))
        assertTrue(r.check(true, true, false, true).useTunnel)
        assertTrue(r.check(false, true, false, true).useTunnel)
        assertFalse(r.check(false, true, false, true).useTunnel)
    }

    @Test fun exhaustedRequestsPlusFailedProbeTriggerImmediateFallback() {
        val r = Recovery()
        assertFalse(r.check(false, true, true, true).useTunnel)
        repeat(5) {
            assertFalse(r.check(true, false, false, true).useTunnel)
            assertFalse(r.check(false, false, false, true).useTunnel)
        }
        assertFalse(r.check(true, false, false, true).useTunnel)
        assertTrue(r.check(true, false, false, true).useTunnel)
        assertEquals(5000L, r.check(false, true, true, true).waitMs)
    }

    @Test fun recoveryBackoffIsCappedAndHealthyIdleChecksAreLessFrequent() {
        val r = Recovery()
        for (seconds in listOf(5, 10, 20, 30, 60, 60)) {
            assertEquals(1000L * seconds, r.check(false, false, false, true).waitMs)
        }
        assertEquals("confirm_recovery", r.check(true, false, false, true).reason)
        assertEquals("recovered", r.check(true, false, false, true).reason)
        repeat(4) { r.check(true, true, false, true) }
        assertEquals(180_000L, r.check(true, true, false, true).waitMs)
        assertEquals(300_000L, r.check(true, true, false, false).waitMs)
    }

    @Test fun concurrentFailuresDoNotExtendPauseAndLateFailureCannotUndoSuccess() {
        val c = Cooldowns()
        val key = Group.AI to "one"
        assertEquals(5000L, c.fail(key, 0, 100))
        repeat(40) { c.fail(key, 2, 200) }
        assertEquals(1L, c.remaining(key, 5099))
        assertEquals(0L, c.remaining(Group.GEMINI to "one", 5099))
        assertEquals(10000L, c.fail(key, 5100, 5200))
        c.success(key, 5300)
        assertEquals(0L, c.fail(key, 5100, 5400))
        assertEquals(5000L, c.fail(key, 5500, 5600))
        repeat(15) { c.fail(key, it * 400000L, it * 400000L) }
        assertEquals(300000L, c.fail(key, 8000000, 8000500))
    }

    @Test fun profilesAreIndependentAndAdaptive() {
        val wifi = NetworkProfile()
        val mobile = NetworkProfile(true)
        assertTrue(mobile.timeoutMs("public") > wifi.timeoutMs("public"))
        repeat(10) { mobile.record(Group.PUBLIC, "public", 0, false, 10L) }
        assertEquals(6000L, mobile.timeoutMs("public"))
        assertEquals(8, mobile.parallelism())
        repeat(10) { mobile.record(Group.PUBLIC, "public", 40, true, 12L) }
        assertEquals(3500L, mobile.timeoutMs("public"))
        assertEquals(12, mobile.parallelism())
        assertEquals(16, wifi.parallelism())
        assertTrue(wifi.summary().isEmpty())
    }

    @Test fun rankingHonorsPinnedOrHealthyFirstChoiceAndIsScopedByGroup() {
        val p = NetworkProfile()
        val pool = listOf("first", "slow", "fast").map { Resolver(it) { error("unused") } }
        p.record(Group.AI, "slow", 850, true, 100)
        p.record(Group.AI, "fast", 40, true, 100)
        assertEquals(pool, p.ranked(Group.AI, pool, 500))
        repeat(2) { p.record(Group.AI, "first", 5000, false, 500) }
        assertEquals("fast", p.ranked(Group.AI, pool, 510).first().name)
        assertEquals(pool, p.ranked(Group.GEMINI, pool, 510))
        assertEquals(pool.take(1), p.ranked(Group.AI, pool.take(1), 510))
        assertEquals(pool, p.ranked(Group.AI, pool, 60_500))
        assertEquals(pool, p.ranked(Group.AI, pool, 700_000))
    }

    private fun answer(query: ByteArray, ttl: Long = 60) = Message(query).apply {
        header.setFlag(Flags.QR.toInt())
        addRecord(ARecord(question.name, DClass.IN, ttl, InetAddress.getByName("192.0.2.3")), Section.ANSWER)
    }

    @Test fun parallelConfirmationOnlySendsHealthNameAndPublishesOneWinner() = runBlocking {
        val latch = CountDownLatch(2)
        val public = listOf("first", "second").map { name -> Resolver(name) { bytes ->
            assertEquals("example.com.", Wire.request(bytes).question.name.toString())
            latch.countDown()
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            answer(bytes).toWire()
        } }
        val r = Router(public, listOf(Resolver("secret") { throw AssertionError() }))
        assertTrue(r.confirmPublic())
        assertEquals("first", r.current.get())
        assertEquals(0, r.switches.get())
    }

    private fun packet(host: String, id: Int): Packet {
        val query = Message(Wire.query(host)).apply { header.id = id }.toWire()
        val b = ByteArray(28 + query.size)
        b[0] = 0x45
        b[3] = b.size.toByte()
        b[9] = 17
        byteArrayOf(10,77,0,1, 10,77,0,2, 4,id.toByte(),0,53,0,(8 + query.size).toByte()).copyInto(b,12)
        query.copyInto(b,28)
        return Packet.read(b, b.size)!!
    }

    private fun QueryBuffer.add(p: Packet) = offer(p, Wire.request(p.query), 0)

    @Test fun burstOfDistinctQueriesQueuesInFifoOrderWithBoundedConcurrency() {
        val b = QueryBuffer()
        repeat(112) { assertEquals(QueryBuffer.Offer.ACCEPTED, b.add(packet("host$it.example", it))) }
        assertEquals(QueryBuffer.Offer.FULL, b.add(packet("overflow.example", 200)))
        val workers = List(8) { b.take(8)!! }
        assertNull(b.take(8))
        workers.forEachIndexed { id, batch ->
            assertEquals(id, batch.q.header.id)
            assertEquals(1, b.finish(batch).size)
        }
        repeat(104) {
            val batch = b.take(8)!!
            assertEquals(it + 8, batch.q.header.id)
            b.finish(batch)
        }
        assertNull(b.take(8))
    }

    @Test fun duplicateBurstHasOneExchangeAndSeparateIdsAndPorts() {
        val b = QueryBuffer()
        val p = packet("test.example", 1)
        b.add(p)
        val task = b.take(8)!!
        repeat(99) { assertEquals(QueryBuffer.Offer.MERGED, b.add(packet("test.example", it + 2))) }
        assertNull(b.take(8))
        val response = answer(p.query).toWire()
        val all = b.finish(task)
        assertEquals(100, all.size)
        assertEquals(100, all.map { it.port }.distinct().size)
        all.forEach { Wire.valid(Wire.request(it.query), response.withId(it.query)) }
        assertEquals(QueryBuffer.Offer.ACCEPTED, b.add(p))
    }

    @Test fun cacheRewritesIdAndRemainingTtlAndIsolatesNetworksAndProviders() {
        val c = AddressCache()
        val q = Wire.query("example.com")
        val key = QuestionKey.from(q, Wire.request(q))!!
        c.put("a", key, answer(q), 0)
        val response = Message(c.get("a", key, 123, 12345))
        assertEquals(123, response.header.id)
        assertEquals(47L, response.getSection(Section.ANSWER).first().ttl)
        assertEquals(46L, Message(c.get("a", key, 2, 14000)).getSection(Section.ANSWER).first().ttl)
        assertNull(c.get("b", key, 1, 100))
        assertNull(AddressCache().get("a", key, 1, 100))
        assertNull(c.get("a", key, 1, 60000))
    }

    @Test fun cacheRejectsNegativeZeroTtlAndCookieQueriesAndRespectsLru() {
        val c = AddressCache(1)
        val q = Wire.query("example.com")
        val key = QuestionKey.from(q, Wire.request(q))!!
        c.put("a", key, answer(q, 0), 0)
        assertNull(c.get("a", key, 1, 0))
        c.put("a", key, answer(q).apply { header.rcode = Rcode.NXDOMAIN }, 0)
        assertNull(c.get("a", key, 1, 0))
        c.put("a", key, answer(q), 0)
        c.put("b", key, answer(q), 0)
        assertNull(c.get("a", key, 1, 0))
        val withOption = Message(q).apply {
            addRecord(OPTRecord(1232, 0, 0, 0, listOf(GenericEDNSOption(65000, byteArrayOf(42)))), Section.ADDITIONAL)
        }
        assertNull(QuestionKey.from(withOption.toWire(), withOption))
    }

    @Test fun backupCacheCannotMaskPrimaryRecoveryAndProbesBypassCache() {
        var now = 0L
        var calls = 0
        val primary = Resolver("p") { calls++; check(now >= 5000); answer(it).toWire() }
        val other = Resolver("b") { calls++; answer(it).toWire() }
        val r = Router(listOf(primary, other), emptyList()) { now }
        val c = AddressCache()
        fun request(id: Int): Answer {
            val b = QueryBuffer()
            b.add(packet("example.com", id))
            return r.device(b.take(1)!!, c)!!
        }
        assertEquals("b", request(1).source)
        assertTrue(request(2).cached)
        assertEquals(2, calls)
        now = 5100
        assertEquals("p", request(3).source)
        assertEquals(3, calls)
        assertFalse(r.resolve(Wire.query("example.com"), true)!!.cached)
        assertEquals(4, calls)
    }

    @Test fun slowSmartListRetainsPublicRescueAndStopsStartingExtraAttempts() {
        var time = 0L
        var calls = 0
        val slow = List(8) { i -> Resolver("slow$i") { time += 3500; calls++; error("timeout") } }
        val rescue = Resolver("public") { answer(it).toWire() }
        val router = Router(listOf(rescue), slow) { time }
        assertEquals("public", router.resolve(Wire.query("claude.ai"))?.source)
        assertEquals(2, calls)
    }

    @Test fun oldNetworkMustStayValidatedAndUnblockedDuringHandover() {
        val n = NetworkPool<String>()
        for (name in listOf("cell", "wifi")) {
            n.available(name)
            n.capabilities(name, true, name == "cell")
            n.properties(name, false)
        }
        assertEquals("wifi", n.selected)
        assertTrue(n.usable("cell"))
        n.blocked("cell", true)
        assertFalse(n.usable("cell"))
        n.blocked("cell", false)
        n.properties("cell", true)
        assertFalse(n.usable("cell"))
        n.lost("cell")
        assertFalse(n.usable("cell"))
    }
}
