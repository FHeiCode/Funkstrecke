package de.funkstrecke.data

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import de.funkstrecke.radio.Bands
import de.funkstrecke.radio.CellRecord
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
class NeighbourSplitTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = AppDatabase.open(context, "split.db")
    private val dao = db.cellDao()
    private val base = "4G|262-03|nb|6200|35"
    private val nuernberg = 49.45 to 11.12
    private val muenchen = 48.12 to 11.60

    @After
    fun cleanUp() {
        db.close()
        context.deleteDatabase("split.db")
    }

    private fun neighbour() = CellRecord(
        rat = "4G", registered = false, mcc = "262", mnc = "03", plmnInferred = true, area = null, cellId = null, nodeId = null,
        sector = null, pci = 35, arfcn = 6200, band = Bands.lte(6200, 1), dbm = -100, quality = null, sinr = null, timingAdvance = null,
    )

    private suspend fun record(at: Pair<Double, Double>?, t: Long) = Recorder.record(
        db, listOf(neighbour()),
        at?.let { Location("test").apply { latitude = it.first; longitude = it.second; accuracy = 5f } }, t,
    )

    private suspend fun ids() = dao.allMeasurements().map { it.cellKey }

    @Test
    fun aufzeichnungTrenntNachOrt() = runBlocking {
        record(null, 1)
        record(nuernberg, 2)
        record(muenchen, 3)
        record(nuernberg.first + 0.02 to nuernberg.second, 4)
        record(muenchen, 5)
        assertEquals(listOf(base, "$base|r2", base, "$base|r2"), ids())
        assertEquals(2, dao.countCells())
    }

    @Test
    fun bestandWirdGetrennt() = runBlocking {
        record(nuernberg, 1)
        // Alter, vermischter Stand: München unter derselben Kennung, falsches Band, TAC-Platzhalter
        val m = dao.allMeasurements().single()
        (2L..4L).forEach { dao.insertMeasurement(m.copy(id = 0, time = it, latitude = muenchen.first, longitude = muenchen.second, dbm = -80)) }
        dao.upsertCell(dao.getCell(base)!!.copy(band = "B1", bandMhz = "2100", area = 65_535, samples = 4, lastSeen = 4, bestDbm = -80))

        assertEquals(1, NeighbourSplit.run(db))
        val recent = dao.getCell(base)!!
        val old = dao.getCell("$base|r2")!!
        assertEquals("B20", recent.band)
        assertNull(recent.area)
        assertEquals(listOf(3, 1), listOf(recent.samples, old.samples))
        assertEquals(listOf(-80, -100), listOf(recent.bestDbm, old.bestDbm))
        assertEquals(listOf("$base|r2", base, base, base), ids())
        // Zweiter Lauf ändert nichts.
        assertEquals(0, NeighbourSplit.run(db))
    }

    @Test
    fun aehnlicheKennungenBleibenGetrennt() = runBlocking {
        record(nuernberg, 1)
        dao.upsertCell(dao.getCell(base)!!.copy(id = "4G|262-03|nb|6200|3", groupKey = "4G|262-03|nb|6200|3"))
        assertEquals(listOf("4G|262-03|nb|6200|3"), dao.neighbourIds("4G|262-03|nb|6200|3"))
    }

    @Test
    fun bandKommtAusDemKanal() {
        assertEquals("B20", Bands.lte(6200, 1)!!.label)
        assertEquals("B1", Bands.lte(null, 1)!!.label)
        assertEquals("B66", Bands.lte(66_500, 66)!!.label)
        assertNull(Bands.lte(66_500, 1))
        // n7 und n41 überlappen: hier hilft die Angabe des Modems.
        assertEquals("n41", Bands.nr(528_000, 41)!!.label)
        assertEquals("n7", Bands.nr(528_000, null)!!.label)
        assertEquals("n78", Bands.nr(640_000, 1)!!.label)
    }
}
