package de.funkstrecke.data

import org.junit.Assert.assertEquals
import org.junit.Test

class StaleCleanupTest {
    private fun s(cell: String, t: Long, m: Int, dbm: Int) =
        ServingSnapshot(cell, t, 49.0 + m / 110_540.0, 11.0, dbm, -10, 5, 44)

    @Test
    fun loeschtNurEingefroreneFolge() {
        val list = listOf(
            s("a", 0, 0, -94), s("a", 5_000, 200, -94), s("a", 10_000, 400, -94), s("a", 15_000, 600, -94),
            s("a", 20_000, 800, -90),
            // gleiche Werte, aber andere Zelle bzw. lange Pause
            s("b", 25_000, 1_600, -90), s("b", 400_000, 9_000, -90),
        )
        assertEquals(setOf(10_000L, 15_000L), StaleCleanup.staleTimes(list))
    }

    @Test
    fun stillstandBleibt() {
        assertEquals(emptySet<Long>(), StaleCleanup.staleTimes((0..20).map { s("a", it * 5_000L, 0, -94) }))
    }
}
