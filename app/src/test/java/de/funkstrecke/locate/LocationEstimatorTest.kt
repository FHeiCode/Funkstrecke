package de.funkstrecke.locate

import de.funkstrecke.data.MeasurementEntity
import de.funkstrecke.data.distanceM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

class LocationEstimatorTest {
    private val lat0 = 49.0
    private val lon0 = 11.0
    private val kx = 111_320.0 * cos(Math.toRadians(lat0))

    /** Messung [x] m östlich und [y] m nördlich des Masts, Pegel nach dem Vorgabemodell */
    private fun at(x: Double, y: Double, withTa: Boolean = false): MeasurementEntity {
        val d = max(hypot(x, y), 15.0)
        return MeasurementEntity(
            cellKey = "c", groupKey = "g", time = 0, latitude = lat0 + y / 110_540.0, longitude = lon0 + x / kx,
            accuracyM = 5f, dbm = (-5 - 30 * log10(d)).roundToInt(), quality = null, sinr = null,
            timingAdvance = if (withTa) (d / 78.12).toInt() else null, serving = true,
        )
    }

    private fun error(r: LocationEstimator.Result) = distanceM(lat0, lon0, r.latitude, r.longitude)

    @Test
    fun ohneMessungKeineSchaetzung() = assertNull(LocationEstimator.estimate("4G", emptyList()))

    @Test
    fun mastWirdAusMehrerenRichtungenGefunden() {
        val points = listOf(500.0 to 0.0, 0.0 to 700.0, -600.0 to 100.0, 100.0 to -800.0, 400.0 to 500.0, -300.0 to -400.0)
        val r = LocationEstimator.estimate("4G", points.map { (x, y) -> at(x, y, withTa = true) })!!
        assertTrue("Fehler ${error(r)} m", error(r) < 60)
        assertTrue(r.method.startsWith("Multilateration (Pegel + TA)"))
    }

    @Test
    fun homebaseGiltAlsEinOrt() {
        val r = LocationEstimator.estimate("4G", (0..5).map { at(1000.0 + it * 10, 0.0) })!!
        assertEquals(LocationEstimator.METHOD_ONE_PLACE, r.method)
    }

    /** Im ICE nur drei Messorte, aber weit auseinander: war in 2.32.1 fälschlich „ein Ort“ */
    @Test
    fun wenigeWeitVerteilteMessorteSindNichtEinOrt() {
        val r = LocationEstimator.estimate("4G", listOf(at(-800.0, 300.0), at(0.0, 300.0), at(800.0, 300.0)))!!
        assertEquals(LocationEstimator.METHOD_CENTROID, r.method)
    }
}
