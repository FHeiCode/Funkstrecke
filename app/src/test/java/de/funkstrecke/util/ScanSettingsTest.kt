package de.funkstrecke.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ScanSettingsTest {
    private val s = ScanPreset.BALANCED.settings

    @Test
    fun taktNachGeschwindigkeit() {
        assertEquals(10_000L, s.recordIntervalMs(null))
        assertEquals(10_000L, s.recordIntervalMs(1.4f)) // zu Fuß
        assertEquals(5_000L, s.recordIntervalMs(30f)) // Auto
        assertEquals(3_000L, s.recordIntervalMs(83f)) // ICE
        assertEquals(10_000L, s.copy(recordTargetM = 0).recordIntervalMs(83f))
    }
}
