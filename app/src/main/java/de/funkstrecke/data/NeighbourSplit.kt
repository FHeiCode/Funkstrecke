package de.funkstrecke.data

import androidx.room.withTransaction
import de.funkstrecke.radio.Bands
import kotlin.math.floor

/**
 * Nachbarzellen melden nur Träger (ARFCN) und PCI. Diese Kombination wiederholt sich alle paar Kilometer: Unter
 * „ARFCN 6200, PCI 35“ standen so Zellen bei Nürnberg und bei München als eine Zelle mit ±158 km.
 *
 * Deshalb gehört eine Messung nur dann zur selben Nachbarzelle, wenn diese schon höchstens [LINK_M] entfernt
 * gemessen wurde. Sonst entsteht eine weitere mit derselben Kennung und dem Zusatz „|r2“, „|r3“ …
 */
object NeighbourSplit {
    const val LINK_M = 5_000.0
    private const val GRID_LAT = 0.005
    private const val GRID_LON = 0.0075

    /** Kennung der Nachbarzelle [base] am Ort [at]; ohne Ort die zuletzt gesehene. */
    suspend fun idFor(dao: CellDao, base: String, at: Pair<Double, Double>?): String {
        val known = dao.neighbourIds(base)
        if (at == null) return known.firstOrNull() ?: base
        val dLat = LINK_M / 110_540.0
        val dLon = LINK_M / (111_320.0 * kotlin.math.cos(Math.toRadians(at.first)))
        known.firstOrNull { dao.measuredIn(it, at.first - dLat, at.first + dLat, at.second - dLon, at.second + dLon) }?.let { return it }
        // Bisher nur ohne Ort gehört (Live-Tab): bekommt jetzt seinen Ort.
        known.firstOrNull { !dao.hasMeasurements(it) }?.let { return it }
        return freeId(base, known)
    }

    private fun freeId(base: String, used: Collection<String>): String =
        if (base !in used) base else generateSequence(2) { it + 1 }.map { "$base|r$it" }.first { it !in used }

    /** Teilt Messungen in Gebiete: Orte im Abstand bis [LINK_M] hängen zusammen. */
    fun regions(list: List<MeasurementEntity>): List<List<MeasurementEntity>> {
        // Auf etwa 550 m zusammenfassen, damit auch lange Listen schnell gehen.
        val open = list.groupBy { floor(it.latitude / GRID_LAT) to floor(it.longitude / GRID_LON) }.values.toMutableList()
        val out = ArrayList<List<MeasurementEntity>>()
        while (open.isNotEmpty()) {
            val region = ArrayList<List<MeasurementEntity>>()
            val queue = ArrayDeque(listOf(open.removeAt(open.lastIndex)))
            while (queue.isNotEmpty()) {
                val here = queue.removeFirst()
                region += here
                val near = open.filter { distanceM(here[0].latitude, here[0].longitude, it[0].latitude, it[0].longitude) <= LINK_M }
                open.removeAll(near)
                queue += near
            }
            out += region.flatten()
        }
        return out
    }

    /**
     * Einmalige Bereinigung vorhandener Daten: vermischte Nachbarzellen trennen, falsche Bandnamen und den
     * TAC-Platzhalter berichtigen. Gibt die Zahl der getrennten Zellen zurück. Kann gefahrlos noch einmal laufen.
     */
    suspend fun run(db: AppDatabase): Int {
        val dao = db.cellDao()
        dao.clearPlaceholderAreas()
        var split = 0
        for (id in dao.allCells().map { it.id }) {
            // Je Zelle eine Transaktion, damit eine laufende Aufzeichnung nicht dazwischen schreibt.
            db.withTransaction {
                var c = dao.getCell(id) ?: return@withTransaction
                if (c.rat == "4G" && c.arfcn != null) {
                    val band = Bands.lte(c.arfcn, null)
                    if (band != null && band.label != c.band) {
                        c = c.copy(band = band.label, bandMhz = band.mhz, freqMhz = band.downlinkMhz)
                        dao.upsertCell(c)
                    }
                }
                if (c.cellId != null) return@withTransaction
                val regions = regions(dao.measurementsOfCell(id)).sortedByDescending { r -> r.maxOf { it.time } }
                if (regions.size < 2) return@withTransaction
                // Das zuletzt gemessene Gebiet behält die Kennung, die übrigen werden eigene Zellen.
                val used = dao.neighbourIds(id).toMutableList()
                for (r in regions.drop(1)) {
                    val newId = freeId(id, used)
                    used += newId
                    dao.upsertCell(
                        summary(c, r).copy(
                            id = newId, groupKey = newId, samples = r.map { it.time }.distinct().size,
                            servingSamples = 0, nrAnchorKey = null, caAnchorKey = null,
                        ),
                    )
                    r.map { it.id }.chunked(500).forEach { dao.moveMeasurements(it, newId) }
                }
                val moved = regions.drop(1).sumOf { r -> r.map { it.time }.distinct().size }
                dao.upsertCell(summary(c, regions[0]).copy(lastSeen = c.lastSeen, samples = (c.samples - moved).coerceAtLeast(1)))
                // Position und Markierung stammen noch von der vermischten Zelle.
                dao.deleteEstimate(id)
                db.suspectDao().delete(listOf(id))
                split++
            }
        }
        return split
    }

    private fun summary(c: CellEntity, r: List<MeasurementEntity>) = c.copy(
        firstSeen = r.minOf { it.time },
        lastSeen = r.maxOf { it.time },
        bestDbm = r.mapNotNull { it.dbm }.maxOrNull() ?: c.bestDbm,
    )
}
