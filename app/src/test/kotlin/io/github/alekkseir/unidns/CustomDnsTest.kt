package io.github.alekkseir.unidns

import org.junit.Assert.*
import org.junit.Test
import org.xbill.DNS.*
import java.net.InetAddress
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class CustomDnsTest {
    private fun answer(query: ByteArray, ip: String = "192.0.2.3", owner: String? = null): ByteArray =
        Message(query).apply {
            header.setFlag(Flags.QR.toInt())
            val name = owner?.let { Name.fromString(it) } ?: question.name
            addRecord(ARecord(name, DClass.IN, 60, InetAddress.getByName(ip)), Section.ANSWER)
        }.toWire()

    @Test fun oneHostOnly() {
        assertEquals("my.example", customHostname(" TLS://MY.EXAMPLE.:853 "))
        assertEquals("my.example", customHostname("my.example"))
        for (invalid in listOf("", "my.example:443", "https://my.example/dns-query", "dns.example/path",
            "a.example,b.example", "a.example a.example", "a.example,", "1.1.1.1",
            "[::1]", "name@host.example", "-bad.example", "a..example", "example")) {
            assertNull(invalid, customHostname(invalid))
        }
        assertEquals(DnsIssue.DUPLICATE, inputIssue(customHostname("DNS.GEOHIDE.RU."), presets))
        assertEquals(DnsIssue.FORMAT, inputIssue(null, presets))
    }

    @Test fun sixPresetsLeaveRoomForTwoCustomHosts() {
        val selected = presets.take(6)
        val all = selected + listOf("one.example", "two.example")
        assertEquals(9, presets.distinct().size)
        assertTrue("free.pereval.top" in presets && "dns.magicdns.ru" in presets)
        assertEquals(all, parseHosts(all.joinToString(", ")))
        assertNull(inputIssue("one.example", selected))
        assertEquals(DnsIssue.FULL, inputIssue("another.example", all))
        assertEquals(GeminiPolicy(), GeminiPolicy("two.example", true).validated(all.dropLast(1), true))
    }

    @Test fun acceptsValidAnswerAndRejectsMismatches() {
        assertNull(validateServer { bytes ->
            assertEquals("example.com.", Wire.request(bytes).question.name.toString())
            answer(bytes)
        })
        assertEquals(DnsIssue.REPLY, validateServer { answer(it, "0.0.0.0") })
        assertEquals(DnsIssue.REPLY, validateServer { answer(it, owner = "unrelated.example.") })
        assertEquals(DnsIssue.REPLY, validateServer { Wire.failure(Wire.request(it)) })
        assertEquals(DnsIssue.REPLY, validateServer { it })
        assertEquals(DnsIssue.REPLY, validateServer { byteArrayOf(1,2) })
        assertEquals(DnsIssue.REPLY, validateServer { answer(it).also { bytes -> bytes[0] = bytes[0].inc() } })
    }

    @Test fun recognizesAliasAndRejectsLoop() {
        fun alias(query: ByteArray, loop: Boolean) = Message(query).apply {
            header.setFlag(Flags.QR.toInt())
            val target = Name.fromString("alias.example.")
            addRecord(CNAMERecord(question.name, DClass.IN, 60, target), Section.ANSWER)
            if (loop) addRecord(CNAMERecord(target, DClass.IN, 60, question.name), Section.ANSWER)
            else addRecord(ARecord(target, DClass.IN, 60, InetAddress.getByName("192.0.2.1")), Section.ANSWER)
        }.toWire()
        assertNull(validateServer { alias(it, false) })
        assertEquals(DnsIssue.REPLY, validateServer { alias(it, true) })
    }

    @Test fun reportsTransportFailuresWithoutRescue() {
        assertEquals(DnsIssue.TLS, validateServer { throw SSLHandshakeException("bad certificate") })
        assertEquals(DnsIssue.TIMEOUT, validateServer { throw TransportError("v4_tls_timeout") })
        assertEquals(DnsIssue.CONNECTION, validateServer { throw java.net.UnknownHostException() })
    }

    @Test fun resolverTestsAreDirectIsolatedAndRespectMobileConsentAndPin() {
        var online = false
        var rescue = 0
        val primary = Resolver("one.example") { check(online); answer(it) }
        val spare = Resolver("two.example") { answer(it) }
        val list = listOf(primary, spare)
        val public = listOf(Resolver("regular") { rescue++; answer(it) })
        val router = Router(public, list, true, GeminiPolicy(spare.name))
        val plan = router.testPlan()
        assertEquals(list, plan.keys.toList())
        assertEquals(setOf("ChatGPT", "Claude"), plan.getValue(primary).keys)
        assertEquals(ROBIN_HOST, plan.getValue(spare)["Gemini"])
        assertFalse(router.testAddress(primary, "chatgpt.com"))
        assertTrue(router.testAddress(spare, ROBIN_HOST))
        assertEquals(0, rescue)
        assertEquals(0, router.switches.get())
        assertEquals("", router.special.get())
        online = true
        assertEquals(primary.name, router.resolve(Wire.query("chatgpt.com"))?.source)
        val noMobile = Router(public, list).testPlan()
        assertTrue(noMobile.values.all { it["Gemini"] == "gemini.google.com" })
    }

    @Test fun orderedFailoverSkipsFailedServersThenRetriesFirstAfterFirstCooldown() {
        var now = 0L
        val calls = mutableListOf<String>()
        val smart = presets.map { name -> Resolver(name) { bytes ->
            calls += name
            if (now < 5000 && name != "free.pereval.top") throw SocketTimeoutException()
            answer(bytes)
        } }
        val router = Router(emptyList(), smart, true) { now }
        val q = Wire.query(ROBIN_HOST)
        assertEquals("free.pereval.top", router.resolve(q)?.source)
        assertEquals(presets.take(5), calls)
        calls.clear()
        now = 4999
        assertEquals("free.pereval.top", router.resolve(q)?.source)
        assertEquals(listOf("free.pereval.top"), calls)
        now = 5000
        assertEquals("dns.geohide.ru", router.resolve(q)?.source)
    }
}
