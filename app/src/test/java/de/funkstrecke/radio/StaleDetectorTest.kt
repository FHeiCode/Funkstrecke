package de.funkstrecke.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleDetectorTest {
    private fun cell(dbm: Int, at: Long? = null) = CellRecord(
        rat = "4G", registered = true, mcc = "262", mnc = "03", plmnInferred = false, area = 1, cellId = 20578080,
        nodeId = 80383, sector = 32, pci = 100, arfcn = 1300, band = null, dbm = dbm, quality = -10, sinr = 5,
        timingAdvance = 44, measuredAtMs = at,
    )

    /** Breite nach [m] Metern Fahrt Richtung Norden */
    private fun lat(m: Int) = 49.0 + m / 110_540.0

    @Test
    fun eingefroreneWerteWerdenAuchInKleinenSchrittenErkannt() {
        val d = StaleDetector()
        // Alle 196 m derselbe Wert, wie am 20.12.2026
        val result = (0..5).map { d.isStale(listOf(cell(-94)), lat(it * 196), 11.0, 39f, 0) }
        assertEquals(listOf(false, false, true, true, true, true), result)
    }

    @Test
    fun eingefroreneWerteMitNeuemZeitstempelWerdenErkannt() {
        val d = StaleDetector()
        assertFalse(d.isStale(listOf(cell(-94, 1_000)), lat(0), 11.0, 39f, 1_100))
        assertTrue(d.isStale(listOf(cell(-94, 11_000)), lat(400), 11.0, 39f, 11_100))
    }

    @Test
    fun wechselndeWerteSindFrisch() {
        val d = StaleDetector()
        assertFalse((0..5).any { d.isStale(listOf(cell(-94 + it)), lat(it * 800), 11.0, 83f, 0) })
    }

    @Test
    fun alterZeitstempelInFahrtIstVeraltet() {
        assertTrue(StaleDetector().isStale(listOf(cell(-94, 0)), lat(0), 11.0, 39f, 8_000))
        assertFalse(StaleDetector().isStale(listOf(cell(-94, 0)), lat(0), 11.0, 0f, 8_000))
        assertTrue(StaleDetector().isStale(listOf(cell(-94, 0)), lat(0), 11.0, 0f, 61_000))
    }

    @Test
    fun iceMitDreiSekundenAlterMessungBleibtFrisch() {
        assertFalse(StaleDetector().isStale(listOf(cell(-94, 0)), lat(0), 11.0, 83f, 3_000))
    }
}
