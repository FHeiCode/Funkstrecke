package de.funkstrecke.radio

import de.funkstrecke.data.distanceM

/**
 * Erkennt veraltete Modemwerte. Android gibt bei zu häufigen Anfragen den zwischengespeicherten Stand zurück;
 * bei schneller Fahrt blieb so dieselbe Zelle mit demselben Pegel und Timing Advance über 50 km stehen
 * (Messprotokoll 20.12.2026). Veraltet ist ein Scan, wenn eines davon gilt:
 * - Zeitstempel des Modems: älter als [MAX_AGE_MS], oder seit der Messung mehr als [MAX_SHIFT_M] gefahren.
 *   Bis [FRESH_AGE_MS] gilt eine Messung immer als frisch, denn ihr Ort wird hochgerechnet (im ICE sind
 *   200 m schon nach 2,5 s gefahren).
 * - Genau dieselben Werte der verbundenen Zellen, obwohl man seit ihrem ersten Auftreten mehr als
 *   [MIN_MOVE_M] weiter ist. Gilt auch mit Zeitstempel, falls ein Modem alte Werte neu stempelt.
 */
class StaleDetector {
    private var signature: String? = null
    private var firstLat = 0.0
    private var firstLon = 0.0

    /** [nowMs] und die Zeitstempel der Zellen in SystemClock.elapsedRealtime, [speedMs] in m/s */
    fun isStale(cells: List<CellRecord>, latitude: Double, longitude: Double, speedMs: Float?, nowMs: Long): Boolean {
        val serving = cells.filter { it.registered }
        if (serving.isEmpty()) return false
        val current = serving.sortedBy { it.key }
            .joinToString("|") { "${it.key},${it.dbm},${it.quality},${it.sinr},${it.timingAdvance}" }
        val frozen = if (current == signature) {
            distanceM(firstLat, firstLon, latitude, longitude) > MIN_MOVE_M
        } else {
            signature = current
            firstLat = latitude
            firstLon = longitude
            false
        }
        if (frozen) return true
        val ageMs = nowMs - (serving.mapNotNull { it.measuredAtMs }.maxOrNull() ?: return false)
        if (ageMs <= FRESH_AGE_MS) return false
        return ageMs > MAX_AGE_MS || (speedMs ?: 0f) * ageMs / 1000f > MAX_SHIFT_M
    }

    companion object {
        const val FRESH_AGE_MS = 5_000L
        const val MAX_AGE_MS = 60_000L
        const val MAX_SHIFT_M = 200f
        const val MIN_MOVE_M = 300.0
    }
}
