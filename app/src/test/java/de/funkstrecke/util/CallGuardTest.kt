package de.funkstrecke.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallGuardTest {
    /** Autobahn mit Musik: Bis 2.34.3 wurde hier nie frisch gemessen. */
    @Test
    fun schonendMisstTrotzDatenverkehrAlleZehnSekunden() {
        assertNull(CallGuard.duringData(CallBehavior.PASSIVE, true, 5_000))
        assertEquals(true, CallGuard.duringData(CallBehavior.PASSIVE, true, 10_500))
        assertEquals(true, CallGuard.duringData(CallBehavior.PASSIVE, false, 10_500))
    }

    @Test
    fun anderesVerhaltenBeiDatenverkehr() {
        assertNull(CallGuard.duringData(CallBehavior.PAUSE, true, 60_000))
        assertEquals(true, CallGuard.duringData(CallBehavior.NORMAL, true, 1_000))
    }

    @Test
    fun sparsamMisstGelegentlichFrisch() {
        assertEquals(false, CallGuard.freshOrDue(false, 5_000))
        assertEquals(true, CallGuard.freshOrDue(false, 30_000))
    }
}
