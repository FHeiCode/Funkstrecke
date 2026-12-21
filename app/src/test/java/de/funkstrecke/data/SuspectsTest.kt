package de.funkstrecke.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SuspectsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = AppDatabase.open(context, "suspects.db")
    private val here = 49.0 to 11.0

    @After
    fun cleanUp() {
        db.close()
        context.deleteDatabase("suspects.db")
    }

    private suspend fun cell(id: String, mnc: String, cellId: Long? = 1, pci: Int = 1) = db.cellDao().upsertCell(
        CellEntity(
            id = id, groupKey = id, rat = "4G", mcc = "262", mnc = mnc, plmnInferred = false, area = 1, cellId = cellId,
            nodeId = null, sector = null, pci = pci, arfcn = 1300, band = "B3", bandMhz = null, freqMhz = null, firstSeen = 0,
            lastSeen = 0, samples = 1, servingSamples = 1, bestDbm = -90, lastDbm = -90, lastQuality = null, lastSinr = null,
            minDistanceM = null,
        ),
    )

    private suspend fun measure(cell: String, times: IntRange) = times.forEach {
        db.cellDao().insertMeasurement(
            MeasurementEntity(
                cellKey = cell, groupKey = cell, time = it.toLong(), latitude = 49.0, longitude = 11.0, accuracyM = 5f, dbm = -90,
                quality = null, sinr = null, timingAdvance = null, serving = true,
            ),
        )
    }

    /** Verdächtige Station „s“ (Netz 262-03), vor dem Markieren einmal gemessen */
    private suspend fun suspect() {
        cell("s", "03")
        measure("s", 1..1)
        db.suspectDao().insert(listOf(SuspectEntity("s", "s", 100, 49.0, 11.0, auto = true)))
    }

    private suspend fun check(at: Pair<Double, Double> = here) = Suspects.check(db, 1, at, now = 1_000, force = true)

    @Test
    fun nichtMehrGehoertWirdGeloescht() = runBlocking {
        suspect()
        cell("o", "03")
        measure("o", 101..109)
        assertEquals(0, check())
        measure("o", 110..110)
        assertEquals(1, check())
        assertNull(db.cellDao().getCell("s"))
        assertEquals(10, db.cellDao().countMeasurements())
    }

    @Test
    fun scansImAnderenNetzZaehlenNicht() = runBlocking {
        suspect()
        cell("t", "01")
        measure("t", 101..150)
        assertEquals(0, check())
    }

    @Test
    fun wiederGemessenIstBestaetigt() = runBlocking {
        suspect()
        measure("s", 101..101)
        cell("o", "03")
        measure("o", 102..150)
        assertEquals(0, check())
        assertEquals(emptyList<SuspectEntity>(), db.suspectDao().all())
    }

    @Test
    fun alsNachbarzelleGemessenIstBestaetigt() = runBlocking {
        suspect()
        cell("4G|262-03|nb|1300|1", "03", cellId = null)
        measure("4G|262-03|nb|1300|1", 101..150)
        assertEquals(0, check())
        assertEquals(emptyList<SuspectEntity>(), db.suspectDao().all())
    }

    @Test
    fun weitEntferntWirdNichtsEntschieden() = runBlocking {
        suspect()
        cell("o", "03")
        measure("o", 101..150)
        assertEquals(0, check(50.0 to 11.0))
        assertEquals(1, db.suspectDao().all().size)
    }
}
