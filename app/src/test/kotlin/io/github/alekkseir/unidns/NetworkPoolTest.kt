package io.github.alekkseir.unidns

import org.junit.Assert.*
import org.junit.Test

class NetworkPoolTest {
    private val pool = NetworkPool<String>()
    private fun connect(name: String) {
        pool.available(name)
        pool.capabilities(name, valid = true, cellular = name == "cell")
        pool.properties(name, strict = false)
    }

    @Test fun waitsUntilCapabilitiesAndLinkPropertiesArrive() {
        pool.available("wifi")
        pool.capabilities("wifi", true, false)
        assertNull(pool.selected)
        pool.properties("wifi", false)
        assertEquals("wifi", pool.selected)
    }

    @Test fun lossAndRestoreWithoutServiceRestart() {
        connect("wifi")
        pool.lost("wifi")
        assertNull(pool.selected)
        pool.capabilities("wifi", true, false)
        pool.properties("wifi", false)
        assertNull(pool.selected)
        connect("wifi")
        assertEquals("wifi", pool.selected)
    }

    @Test fun handoverPrefersValidatedWifiAndFallsBackToMobile() {
        connect("cell")
        connect("wifi")
        assertEquals("wifi", pool.selected)
        pool.capabilities("wifi", false, false)
        assertEquals("cell", pool.selected)
        pool.blocked("cell", true)
        assertNull(pool.selected)
        pool.blocked("cell", false)
        assertEquals("cell", pool.selected)
    }

    @Test fun repeatedStopIgnoresLateCallbacks() {
        connect("wifi")
        pool.clear()
        pool.clear()
        pool.properties("wifi", false)
        pool.capabilities("wifi", true, false)
        assertNull(pool.selected)
    }

    @Test fun privateDnsTransitionRequiresNoRestart() {
        connect("wifi")
        pool.properties("wifi", true)
        assertNull(pool.selected)
        assertTrue(pool.hasPrivateDns)
        pool.properties("wifi", false)
        assertEquals("wifi", pool.selected)
        assertFalse(pool.hasPrivateDns)
    }
}
