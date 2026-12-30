package io.github.alekkseir.unidns

import org.junit.Assert.*
import org.junit.Test
import org.xbill.DNS.*
import java.net.InetAddress

class DnsTest {
    private val regular = Wire.query("example.com")
    private val smart = Wire.query("chatgpt.com")

    private fun answer(query: ByteArray, code: Int = Rcode.NOERROR): ByteArray = Message(query).apply {
        header.setFlag(Flags.QR.toInt())
        header.rcode = code
        if (code == Rcode.NOERROR) addRecord(
            ARecord(question.name, DClass.IN, 60, InetAddress.getByName("192.0.2.3")), Section.ANSWER)
    }.toWire()

    private val good = Resolver("regular") { answer(it) }
    private val broken = Resolver("broken") { error("Offline") }

    @Test fun smartRulesRespectDomainBoundaries() {
        assertTrue(isSmartDomain("api.OpenAI.com."))
        assertTrue(isSmartDomain("claude.ai"))
        assertTrue(isSmartDomain("gemini.google.com"))
        assertFalse(isSmartDomain("mail.google.com"))
        assertFalse(isSmartDomain("notchatgpt.com"))
        assertFalse(isSmartDomain("claude.ai.example.org"))
    }

    @Test fun mobileRulesRequireExplicitOptInAndMatchOnlyExactHosts() {
        val special = Resolver("special") { answer(it) }
        val off = Router(listOf(good), listOf(special))
        val enabled = Router(listOf(good), listOf(special), mobile = true)
        for (host in mobileHosts) {
            assertFalse(off.resolve(Wire.query(host))!!.smart)
            assertTrue(enabled.resolve(Wire.query(host))!!.smart)
            assertFalse(isMobileHost("sub.$host"))
            assertFalse(isMobileHost("$host.example.org"))
        }
        for (host in listOf("accounts.google.com", "www.google.com", "www.googleapis.com", "mail.google.com")) {
            assertFalse(enabled.resolve(Wire.query(host))!!.smart)
        }
    }

    @Test fun mobileFailoverDoesNotAlterWebProbeResults() {
        val api = Wire.query("proactivebackend-pa.googleapis.com")
        val enabled = Router(listOf(good), listOf(Resolver("custom") {
            if (it === api) answer(it, Rcode.NXDOMAIN) else answer(it)
        }), mobile = true)
        val web = enabled.resolve(Wire.query("gemini.google.com"))!!
        assertEquals("regular", enabled.resolve(api)?.source)
        assertTrue(enabled.smartFallback)
        assertTrue(web.smart)
        assertEquals("custom", web.source)
    }

    @Test fun emptySmartARecordTriesBackupButDoesNotLeakEmptyAAAA() {
        val empty = Resolver("first") { query ->
            Message(query).apply { header.setFlag(Flags.QR.toInt()) }.toWire()
        }
        val backup = Resolver("second") { answer(it) }
        val r = Router(listOf(good), listOf(empty, backup), mobile = true)
        val host = "proactivebackend-pa.googleapis.com"
        assertEquals("second", r.resolve(Wire.query(host))?.source)
        val aaaa = Message.newQuery(org.xbill.DNS.Record.newRecord(
            Name.fromString("$host."), Type.AAAA, DClass.IN)).toWire()
        assertEquals("first", r.resolve(aaaa)?.source)
    }

    private val aiList = listOf(Resolver("first") { answer(it) }, Resolver("second") { answer(it) })

    @Test fun androidRobinUsesGeminiPinEvenIfWebShiftIsFirst() {
        val api = Wire.query("RobinFrontend-PA.GoogleAPIs.com")
        for (extended in listOf(false, true)) {
            val router = Router(listOf(good), aiList, true, GeminiPolicy("second", extended))
            assertEquals("second", router.resolve(api)?.source)
            assertEquals("first", router.resolve(smart)?.source)
            assertEquals("first", router.resolve(Wire.query("claude.ai"))?.source)
        }
        assertEquals("regular", Router(listOf(good), aiList, false).resolve(api)?.source)
        val selective = Router(listOf(good), aiList, true)
        assertEquals("regular", selective.resolve(Wire.query("other.robinfrontend-pa.googleapis.com"))?.source)
        assertEquals("first", selective.resolve(api)?.source)
    }

    @Test fun androidApiCounterIgnoresWebAndRetainsBothFamilies() {
        val v4 = Wire.request(Wire.query("robinfrontend-pa.googleapis.com"))
        val v6 = Message.newQuery(org.xbill.DNS.Record.newRecord(v4.question.name, Type.AAAA, DClass.IN))
        val data = answer(v4.toWire())
        val state = RobinStatus().observe(v4, Answer("custom", data, true))
        val empty = Message(v6.toWire()).apply { header.setFlag(Flags.QR.toInt()) }.toWire()
        val latest = state.observe(v6, Answer("custom", empty, true))
        assertEquals(2, latest.count)
        assertEquals(AddressResult(MobileRoute("custom", true), true), latest.ipv4)
        assertEquals(AddressResult(MobileRoute("custom", true), false), latest.ipv6)
        assertSame(latest, latest.observe(Wire.request(Wire.query("gemini.google.com")), null))
        assertSame(latest, latest.observe(Wire.request(regular), null))
        assertEquals(AddressResult(MobileRoute("regular", false), true),
            latest.observe(v4, Answer("regular", data, false)).ipv4)
        assertEquals(AddressResult(MobileRoute("", false), false), latest.observe(v4, null).ipv4)
    }

    @Test fun pinSelectsGeminiOnlyAndDoesNotInflateSwitchCount() {
        val router = Router(listOf(good), aiList, true, GeminiPolicy("second"))
        repeat(2) {
            assertEquals("first", router.resolve(smart)?.source)
            assertEquals("second", router.resolve(Wire.query("gemini.google.com"))?.source)
            assertEquals("first", router.resolve(Wire.query("claude.ai"))?.source)
            for (host in mobileHosts) assertEquals("second", router.resolve(Wire.query(host))?.source)
            assertEquals("regular", router.resolve(regular)?.source)
            assertEquals("regular", router.resolve(Wire.query("accounts.google.com"))?.source)
            assertEquals("regular", router.resolve(Wire.query("gemini.google.com.example.org"))?.source)
        }
        assertEquals(0, router.switches.get())
    }

    @Test fun staleOrDisabledPolicyNeverSendsOrdinaryLookupsToCustomServers() {
        for (router in listOf(
            Router(listOf(good), aiList, false, GeminiPolicy("first", true)),
            Router(listOf(good), aiList, true, GeminiPolicy("removed", true)),
            Router(listOf(good), aiList, true, GeminiPolicy("", true))
        )) {
            assertEquals(GeminiPolicy(), router.policy)
            assertEquals("regular", router.resolve(regular)?.source)
        }
    }

    @Test fun extendedModeKeepsHealthProbesAndOtherAiSeparate() {
        val router = Router(listOf(good), aiList, true, GeminiPolicy("second", true))
        assertEquals("second", router.resolve(regular)?.source)
        assertEquals("regular", router.resolve(regular, probe = true)?.source)
        assertEquals("first", router.resolve(smart)?.source)
        assertEquals("first", router.resolve(Wire.query("api.anthropic.com"))?.source)
        assertEquals("second", router.resolve(Wire.query("gemini.google.com"))?.source)
    }

    @Test fun pinnedFailureUsesPublicRescueAndLeavesOtherServicesAlone() {
        val list = listOf(broken, aiList[0])
        val router = Router(listOf(good), list, true, GeminiPolicy("broken", true))
        assertEquals("regular", router.resolve(Wire.query("gemini.google.com"))?.source)
        assertEquals("regular", router.resolve(regular)?.source)
        assertEquals("first", router.resolve(smart)?.source)
        assertEquals("first", router.resolve(Wire.query("claude.ai"))?.source)
    }

    @Test fun cooldownIsScopedToTheAffectedGroup() {
        val custom = Resolver("one") {
            if (isMobileHost(Message(it).question.name.toString())) error("timeout")
            answer(it)
        }
        val router = Router(listOf(good), listOf(custom), true, GeminiPolicy("one"))
        assertEquals("regular", router.resolve(Wire.query(mobileHosts.first()))?.source)
        assertEquals("one", router.resolve(smart)?.source)
    }

    @Test fun smartNeverReceivesUnrelatedNames() {
        var calls = 0
        val router = Router(listOf(good), listOf(Resolver("smart") { calls++; answer(it) }))
        assertEquals("regular", router.resolve(regular)?.source)
        assertEquals(0, calls)
        assertTrue(router.resolve(smart)!!.smart)
        assertEquals(1, calls)
    }

    @Test fun smartFailureFallsBackToStandard() {
        assertEquals("regular", Router(listOf(good), listOf(broken)).resolve(smart)?.source)
    }

    @Test fun switchesAndRetriesAfterCooldown() {
        var time = 0L
        var online = true
        var calls = 0
        val first = Resolver("first") { calls++; check(online); answer(it) }
        val router = Router(listOf(first, good), emptyList()) { time }
        assertEquals("first", router.resolve(regular)?.source)
        online = false
        assertEquals("regular", router.resolve(regular)?.source)
        online = true
        assertEquals("regular", router.resolve(regular)?.source)
        assertEquals(2, calls)
        time = 30_001L
        assertEquals("first", router.resolve(regular)?.source)
        assertEquals(2, router.switches.get())
    }

    @Test fun validNegativeAnswerIsNotADnsOutage() {
        val nx = Resolver("nx") { answer(it, Rcode.NXDOMAIN) }
        val router = Router(listOf(nx, good), emptyList())
        assertEquals("nx", router.resolve(regular)?.source)
        assertEquals("regular", router.resolve(regular, probe = true)?.source)
    }

    @Test fun invalidResponseIsDiscarded() {
        val wrong = Resolver("unrelated") { answer(smart) }
        val corrupted = Resolver("corrupted") { byteArrayOf(1, 2) }
        val wrongId = Resolver("wrong id") { answer(it).also { r -> r[0] = r[0].inc() } }
        val error = Resolver("error") { answer(it, Rcode.SERVFAIL) }
        assertEquals("regular", Router(listOf(wrong, corrupted, wrongId, error, good), emptyList()).resolve(regular)?.source)
    }

    @Test fun allFailedSignalsRecoveryAndServfail() {
        val router = Router(listOf(broken), emptyList())
        assertNull(router.resolve(regular))
        assertNull(router.resolve(regular, probe = true))
        val failed = Message(Wire.failure(Wire.request(regular)))
        assertEquals(Rcode.SERVFAIL, failed.rcode)
        assertEquals(Message(regular).question, failed.question)
    }

    @Test fun hostInputIsNormalizedAndLimited() {
        assertEquals(listOf("one.example", "two.example"), parseHosts("one.EXAMPLE, two.example one.example"))
        assertTrue(parseHosts("").isEmpty())
        listOf("127.0.0.1", "localhost", ".x.com", "https://x.com", "x.com:853", "-hi.test", "a.b c.d e.f g.h i.j k.l m.n o.p q.r").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseHosts(it) }
        }
    }

    private fun frame(): ByteArray {
        val data = ByteArray(28 + regular.size)
        data[0] = 0x45
        data[3] = data.size.toByte()
        data[9] = 17
        byteArrayOf(10,77,0,1, 10,77,0,2, 4,21,0,53,0,(8 + regular.size).toByte()).copyInto(data,12)
        regular.copyInto(data,28)
        return data
    }

    @Test fun packetRoundTripHasCorrectEndpointsAndChecksum() {
        val raw = frame()
        val p = Packet.read(raw, raw.size)!!
        assertArrayEquals(regular, p.query)
        val data = answer(p.query)
        val reply = p.response(data)
        assertArrayEquals(byteArrayOf(10,77,0,2, 10,77,0,1, 0,53,4,21), reply.copyOfRange(12,24))
        assertArrayEquals(data, reply.copyOfRange(28,reply.size))
        val sum = (0 until 20 step 2).sumOf { (reply[it].toInt() and 255) * 256 + (reply[it+1].toInt() and 255) }
        assertEquals(65535, (sum and 65535) + (sum ushr 16))
    }

    @Test fun rejectsFragmentsTruncationAndOtherDestinations() {
        val frame = frame()
        for (i in 0 until frame.size) assertNull(Packet.read(frame, i))
        for (i in listOf(0, 3, 6, 9, 15, 19, 23, 25)) {
            val bad = frame.clone()
            bad[i] = bad[i].inc()
            assertNull(Packet.read(bad, bad.size))
        }
    }
}
