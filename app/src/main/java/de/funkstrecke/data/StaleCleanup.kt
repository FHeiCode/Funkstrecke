package de.funkstrecke.data

import androidx.room.withTransaction

/** Werte einer Messung der verbundenen Zelle */
data class ServingSnapshot(
    val cellKey: String,
    val time: Long,
    val latitude: Double,
    val longitude: Double,
    val dbm: Int?,
    val quality: Int?,
    val sinr: Int?,
    val timingAdvance: Int?,
)

/**
 * Einmalige Bereinigung eingefrorener Modemwerte (2.33.0, Takt nach Strecke): Android lieferte bei schneller
 * Fahrt oft den zwischengespeicherten Stand, dieselbe Zelle mit denselben Werten über viele Kilometer.
 *
 * Erkennung wie im Dienst ohne Zeitstempel: Die verbundene Zelle hat genau dieselben Werte (Pegel, Qualität,
 * SINR, TA) wie bei ihrer vorigen Messung (höchstens [MAX_GAP_MS] davor), und der Messort liegt mehr als
 * [MIN_MOVE_M] vom Beginn dieser Folge entfernt. Gelöscht wird der ganze Scan (alle Zellen dieses Zeitpunkts),
 * denn die Nachbarwerte stammen aus demselben veralteten Stand. Die erste Messung jeder Folge bleibt.
 */
object StaleCleanup {
    private const val MIN_MOVE_M = 300.0
    private const val MAX_GAP_MS = 120_000L
    private const val CHUNK = 500

    /** Zeitpunkte veralteter Scans */
    fun staleTimes(snapshots: List<ServingSnapshot>): Set<Long> {
        val out = HashSet<Long>()
        var start: ServingSnapshot? = null
        var prev: ServingSnapshot? = null
        for (m in snapshots) {
            val p = prev
            val same = p != null && p.cellKey == m.cellKey && m.time - p.time <= MAX_GAP_MS &&
                p.dbm == m.dbm && p.quality == m.quality && p.sinr == m.sinr && p.timingAdvance == m.timingAdvance
            if (same) {
                val s = start!!
                if (distanceM(s.latitude, s.longitude, m.latitude, m.longitude) > MIN_MOVE_M) out += m.time
            } else {
                start = m
            }
            prev = m
        }
        return out
    }

    /** Löscht veraltete Scans und gibt ihre Zahl zurück. Die Schätzungen muss der Aufrufer neu rechnen. */
    suspend fun run(db: AppDatabase): Int {
        val dao = db.cellDao()
        val times = staleTimes(dao.servingSnapshots())
        if (times.isEmpty()) return 0
        db.withTransaction {
            times.chunked(CHUNK).forEach { dao.deleteMeasurementsAt(it) }
        }
        return times.size
    }
}
