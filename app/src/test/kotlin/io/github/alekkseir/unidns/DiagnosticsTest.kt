package io.github.alekkseir.unidns

import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.xbill.DNS.*
import java.net.InetAddress
import java.net.SocketTimeoutException

class DiagnosticsTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val query = Wire.query(ROBIN_HOST)
    private val fallback = Resolver("Cloudflare") { response(it) }
    private fun response(bytes: ByteArray) = Message(bytes).apply {
        header.setFlag(Flags.QR.toInt())
        addRecord(ARecord(question.name, DClass.IN, 60, InetAddress.getByName("192.0.2.1")), Section.ANSWER)
    }.toWire()

    @After fun finish() {
        Diagnostics.stop()
        runBlocking { Diagnostics.clear(dir) }
    }

    @Test fun privateLabelsAreAllowlisted() {
        assertEquals("other", targetLabel("session-id.private.example", false))
        assertEquals("other", targetLabel("chatgpt.com.private.example", false))
        assertEquals("chatgpt.com", targetLabel("session-id.chatgpt.com", false))
        assertEquals("login.example", targetLabel("Login.example.", true))
        assertEquals("other", targetLabel("host\nMARK fake", true))
        assertEquals("custom-1", resolverLabel("user.dns.example", listOf("user.dns.example")))
        assertEquals("dns.geohide.ru", resolverLabel("dns.geohide.ru", emptyList()))
        assertEquals("tls_timeout", errorLabel(TransportError("tls", SocketTimeoutException("secret"))))
    }

    @Test fun logSeparatesFailuresSkipsAndFallbackWithoutRawAddresses() = runBlocking {
        var clock = 0L
        val resolver = Resolver("account.example") { throw TransportError("tcp853", SocketTimeoutException("secret")) }
        val router = Router(listOf(fallback), listOf(resolver), true, GeminiPolicy(resolver.name)) { clock }
        assertFalse(Diagnostics.hasLog(dir))
        Diagnostics.start(dir, false, "test") { clock }
        router.resolve(query)
        clock += 1000
        router.resolve(query)
        router.resolve(Wire.query("private.example"))
        Diagnostics.stop()
        val log = Diagnostics.snapshot(dir)
        assertTrue(log.contains("origin=device group=GEMINI target=$ROBIN_HOST type=A"))
        assertTrue(log.contains("resolver=custom-1"))
        assertTrue(log.contains("failure=tcp853_timeout"))
        assertTrue(log.contains("skip=cooldown remaining_ms=29000"))
        assertTrue(log.contains("fallback=public"))
        assertTrue(log.contains("resolver=Cloudflare"))
        assertTrue(log.contains("answer=NOERROR matching_records=1"))
        for (hidden in listOf("secret", "account.example", "private.example", "192.0.2.1"))
            assertFalse(log.contains(hidden))
        assertTrue(log.trimEnd().endsWith("STOP"))
    }

    @Test fun checksAndDeviceDoNotShareCooldownOrUiState() = runBlocking {
        var offline = true
        val resolver = Resolver("dns.geohide.ru") { check(!offline); response(it) }
        val router = Router(listOf(fallback), listOf(resolver), true)
        Diagnostics.start(dir, false, "test") { 0 }
        assertFalse(router.checkSite(query)!!.smart)
        assertFalse(router.smartFallback)
        assertEquals("", router.current.get())
        offline = false
        assertTrue(router.resolve(query)!!.smart)
        offline = true
        assertFalse(router.resolve(query)!!.smart)
        offline = false
        assertTrue(router.checkSite(query)!!.smart)
        assertTrue(router.smartFallback)
        assertFalse(router.resolve(query)!!.smart)
        router.resolve(Wire.query("example.com"), probe = true)
        Diagnostics.stop()
        val text = Diagnostics.snapshot(dir)
        for (origin in listOf("health", "website", "device")) assertTrue(text.contains("origin=$origin"))
    }

    @Test fun stopExpiryReplacementAndLateEvents() = runBlocking {
        var now = 0L
        val q = Wire.request(Wire.query("private.example"))
        Diagnostics.event("ignored")
        assertFalse(Diagnostics.hasLog(dir))
        Diagnostics.start(dir, true, "one") { now }
        val late = Diagnostics.lookup(q, "device", Group.PUBLIC, emptyList())!!
        late.log("Google", "attempt=PUBLIC")
        now = Diagnostics.DURATION
        Diagnostics.event("too_late")
        assertFalse(Diagnostics.recording.value)
        val text = Diagnostics.snapshot(dir)
        assertTrue(text.contains("private.example"))
        assertFalse(text.contains("too_late"))
        Diagnostics.start(dir, false, "two") { now }
        late.log("Google", "stale")
        Diagnostics.stop()
        val next = Diagnostics.snapshot(dir)
        assertFalse(next.contains("private.example"))
        assertFalse(next.contains("stale"))
        assertTrue(next.contains("two"))
        Diagnostics.clear(dir)
        assertFalse(Diagnostics.hasLog(dir))
    }

    @Test fun rotationKeepsLatestTwoSegmentsInOrderAcrossReopening() {
        val store = LogStore(dir, 6)
        for (i in 1..8) store.append("0$i")
        assertEquals("05\n06\n07\n08\n", LogStore(dir, 6).read())
        store.clear()
        assertTrue(store.read().isEmpty())
    }

    @Test fun preferFamilyDiversityButAllowTwoIpsOfOneFamily() {
        val a = InetAddress.getByName("192.0.2.1")
        val b = InetAddress.getByName("192.0.2.2")
        val c = InetAddress.getByName("192.0.2.3")
        val v6 = InetAddress.getByName("2001:db8::1")
        assertEquals(listOf(a, b), dotCandidates(listOf(a, a, b, c)))
        assertEquals(listOf(a, v6), dotCandidates(listOf(a, b, v6)))
        assertTrue(dotCandidates(emptyList()).isEmpty())
    }
}
