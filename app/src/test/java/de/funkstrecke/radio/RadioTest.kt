package de.funkstrecke.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioTest {
    @Test
    fun mindestabstandDesModems() {
        assertEquals(10_000L, ModemPace.limitMs(screenOn = false, wifi = false, charging = true))
        assertEquals(10_000L, ModemPace.limitMs(screenOn = true, wifi = true, charging = false))
        assertEquals(2_000L, ModemPace.limitMs(screenOn = true, wifi = false, charging = false))
        assertEquals(2_000L, ModemPace.limitMs(screenOn = true, wifi = true, charging = true))
    }

    @Test
    fun timingAdvance() {
        assertEquals(3476.3, timingDistance("4G", 44)!!, 0.1)
        assertNull(plausibleTa("4G", 1242, true))
        assertNull(plausibleTa("4G", 5, false))
    }

    @Test
    fun betreiber() {
        assertEquals("China Mobile", Operators.name("460", "00"))
        assertEquals("Telefónica (O2)", Operators.name("262", "3"))
        assertNull(Operators.name("999", "99"))
    }
}
