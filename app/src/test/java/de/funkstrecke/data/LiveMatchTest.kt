package de.funkstrecke.data

import de.funkstrecke.radio.Bands
import de.funkstrecke.radio.CellRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveMatchTest {
    private val stations = buildStations(
        listOf(
            CellEntity(
                id = "4G|262-03|1", groupKey = "s", rat = "4G", mcc = "262", mnc = "03", plmnInferred = false, area = 1, cellId = 1,
                nodeId = 1, sector = 1, pci = 35, arfcn = 6200, band = "B20", bandMhz = "800", freqMhz = null, firstSeen = 0, lastSeen = 0,
                samples = 1, servingSamples = 1, bestDbm = -90, lastDbm = -90, lastQuality = null, lastSinr = null, minDistanceM = null,
            ),
        ),
        listOf(EstimateEntity("s", 49.38, 11.04, 150.0, "Multilateration (Pegel + TA)", 20, 40, 0)),
    )

    // Modem meldet Band 1, der Kanal gehört zu Band 20
    private val neighbour = CellRecord(
        rat = "4G", registered = false, mcc = "262", mnc = "03", plmnInferred = true, area = null, cellId = null, nodeId = null,
        sector = null, pci = 35, arfcn = 6200, band = Bands.lte(6200, 1), dbm = -100, quality = null, sinr = null, timingAdvance = null,
    )

    private fun matched(metres: Int?) =
        matchLiveCells(stations, listOf(neighbour), metres?.let { 49.38 + it / 110_540.0 to 11.04 }).neighboursShown

    @Test
    fun nurStationenInDerNaehe() {
        assertEquals(1, matched(2_000))
        assertEquals(0, matched(4_000))
    }

    @Test
    fun ohneBezugspunktKeineZuordnung() = assertEquals(0, matched(null))
}
