package de.funkstrecke.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlin.math.cos

/**
 * Als verdächtig markierte Station. Gespeichert wird je Messgruppe (bei einer vermuteten Station mehrere),
 * zusammen mit der Position der Schätzung beim Markieren.
 */
@Entity(tableName = "suspects")
data class SuspectEntity(
    @PrimaryKey val groupKey: String,
    /** Schlüssel der Station in der Liste (für die Anzeige) */
    val stationKey: String,
    val markedAt: Long,
    val latitude: Double,
    val longitude: Double,
    /** Automatisch markiert, weil die Station als mögliches Artefakt bewertet ist */
    @ColumnInfo(defaultValue = "0") val auto: Boolean = false,
    /**
     * Wann die Markierung aufgehoben wurde (oft genug neu gemessen oder von Hand), sonst null. Die Zeile bleibt
     * stehen, damit ein bestätigtes Artefakt nicht gleich wieder automatisch markiert wird.
     */
    val clearedAt: Long? = null,
)

/** Anzahl je Messgruppe */
data class GroupCount(val groupKey: String, val n: Int)

/** Mittelpunkt der Messorte */
data class LatLon(val lat: Double?, val lon: Double?)

@Dao
interface SuspectDao {
    @Transaction
    @Query("SELECT * FROM suspects WHERE clearedAt IS NULL")
    fun observe(): Flow<List<SuspectEntity>>

    /** Aktive Markierungen */
    @Query("SELECT * FROM suspects WHERE clearedAt IS NULL")
    suspend fun all(): List<SuspectEntity>

    /** Alle Messgruppen mit Zeile, auch aufgehobene */
    @Query("SELECT groupKey FROM suspects")
    suspend fun allKeys(): List<String>

    @Query("UPDATE suspects SET clearedAt = :now WHERE groupKey IN (:groupKeys)")
    suspend fun clear(groupKeys: List<String>, now: Long)

    @Query("DELETE FROM suspects WHERE auto = 1 AND clearedAt IS NULL")
    suspend fun deleteActiveAuto()

    @Query("SELECT AVG(latitude) AS lat, AVG(longitude) AS lon FROM measurements WHERE groupKey IN (:groupKeys)")
    suspend fun centroid(groupKeys: List<String>): LatLon

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rows: List<SuspectEntity>)

    @Query("DELETE FROM suspects WHERE groupKey IN (:groupKeys)")
    suspend fun delete(groupKeys: List<String>)

    /**
     * Scans (verschiedene Zeitpunkte) seit [since] in einem Rechteck um die Station, in denen das Handy
     * dasselbe Netz mit derselben Technik gehört hat. Mit einer SIM eines anderen Netzes wäre die Station
     * gar nicht zu hören; solche Scans sind kein Beleg gegen sie.
     */
    @Query(
        "SELECT COUNT(DISTINCT m.time) FROM measurements m JOIN cells c ON c.id = m.cellKey WHERE m.time > :since " +
            "AND m.latitude BETWEEN :south AND :north AND m.longitude BETWEEN :west AND :east " +
            "AND EXISTS (SELECT 1 FROM cells s WHERE s.groupKey = :groupKey " +
            "AND s.rat = c.rat AND s.mcc IS c.mcc AND s.mnc IS c.mnc)",
    )
    suspend fun scansNear(groupKey: String, since: Long, south: Double, north: Double, west: Double, east: Double): Int

    /** Neue eigene Messungen je aktiv markierter Gruppe seit dem Markieren; Gruppen ohne neue fehlen. */
    @Query(
        "SELECT s.groupKey AS groupKey, COUNT(*) AS n FROM suspects s " +
            "JOIN measurements m ON m.groupKey = s.groupKey AND m.time > s.markedAt " +
            "WHERE s.clearedAt IS NULL GROUP BY s.groupKey",
    )
    suspend fun newOwnMeasurements(): List<GroupCount>

    @Query("DELETE FROM measurements WHERE groupKey = :groupKey")
    suspend fun deleteMeasurements(groupKey: String)

    @Query("DELETE FROM opencellid WHERE cellKey IN (SELECT id FROM cells WHERE groupKey = :groupKey)")
    suspend fun deleteOcid(groupKey: String)

    @Query("DELETE FROM estimates WHERE groupKey = :groupKey")
    suspend fun deleteEstimate(groupKey: String)

    @Query("DELETE FROM cells WHERE groupKey = :groupKey")
    suspend fun deleteCells(groupKey: String)
}

/**
 * Verdächtige Stationen: Wer eine Station für ein Artefakt hält, markiert sie. Zeichnest du danach wieder in
 * ihrer Nähe auf ([NEAR_M], mindestens [NEAR_MIN_SCANS] Scans) und wird sie dabei seltener als die eingestellte
 * Mindestzahl neu gemessen, wird sie mit allen Zellen und Messungen gelöscht. Wird sie oft genug gemessen,
 * ist sie bestätigt, und die Markierung verschwindet.
 */
object Suspects {
    /** Umkreis um die Schätzung, in dem eine Aufzeichnung „in der Nähe“ zählt */
    const val NEAR_M = 1_000.0
    /** So viele Scans in der Nähe braucht es, bevor entschieden wird (bei 10 s Takt gut eineinhalb Minuten) */
    const val NEAR_MIN_SCANS = 10
    private const val CHECK_INTERVAL_MS = 60_000L
    /** Nur Stationen in diesem Umkreis können seit der letzten Prüfung neue Scans in der Nähe haben (300 km/h × 1 min + Reserve) */
    private const val CHECK_RADIUS_M = 10_000.0

    @Volatile
    private var lastCheck = 0L

    /** Stand einer markierten Station */
    data class Status(val markedAt: Long, val newMeasurements: Int, val scansNear: Int, val auto: Boolean)

    suspend fun mark(db: AppDatabase, station: BaseStation, now: Long = System.currentTimeMillis()) {
        // Ohne Schätzung lässt sich „in der Nähe“ nicht bestimmen.
        val e = station.estimate ?: return
        val lat = e.latitude
        val lon = e.longitude
        val rows = station.cells.map { it.groupKey }.distinct().map { SuspectEntity(it, station.key, now, lat, lon) }
        db.suspectDao().insert(rows)
    }

    suspend fun unmark(db: AppDatabase, station: BaseStation, now: Long = System.currentTimeMillis()) {
        db.suspectDao().clear(station.cells.map { it.groupKey }.distinct(), now)
    }

    /**
     * Markiert mögliche Artefakte automatisch und hebt automatische Markierungen auf, deren Station nicht mehr
     * als Artefakt gilt. Stationen mit einer (auch aufgehobenen) Zeile werden nicht erneut markiert. Ohne
     * Schätzung dient der Mittelpunkt der Messorte als Position; ohne Messorte wird nicht markiert.
     */
    suspend fun syncArtefacts(db: AppDatabase, stations: List<BaseStation>, now: Long = System.currentTimeMillis()) {
        val dao = db.suspectDao()
        val known = dao.allKeys().toSet()
        val active = dao.all().associateBy { it.groupKey }
        val rows = ArrayList<SuspectEntity>()
        val noLongerArtefact = ArrayList<String>()
        for (s in stations) {
            val keys = s.cells.map { it.groupKey }.distinct()
            // Nur von einem Ort gemessen (z. B. Homebase) ist kein Artefakt im Sinne des Aufräumens: Diese
            // Stationen würden dort ständig neu gehört und sonst alle markiert.
            if (s.assessment.reliability == Reliability.ARTEFACT && !s.assessment.onePlace) {
                if (keys.any { it in known }) continue
                val pos = s.estimate?.let { it.latitude to it.longitude }
                    ?: dao.centroid(keys).let { c -> if (c.lat != null && c.lon != null) c.lat to c.lon else null }
                    ?: continue
                keys.forEach { rows += SuspectEntity(it, s.key, now, pos.first, pos.second, auto = true) }
            } else {
                keys.filter { active[it]?.auto == true }.let { noLongerArtefact += it }
            }
        }
        if (rows.isNotEmpty()) dao.insert(rows)
        if (noLongerArtefact.isNotEmpty()) dao.clear(noLongerArtefact, now)
    }

    /** Neue Messungen der Gruppe seit dem Markieren, einschließlich passender Nachbarmessungen */
    private suspend fun newMeasurements(db: AppDatabase, groupKey: String, since: Long): Int =
        Recorder.measurementsForEstimate(db, groupKey).measurements.count { it.time > since }

    private suspend fun scansNear(db: AppDatabase, s: SuspectEntity): Int {
        val dLat = NEAR_M / 110_540.0
        val dLon = NEAR_M / (111_320.0 * cos(Math.toRadians(s.latitude)))
        return db.suspectDao().scansNear(s.groupKey, s.markedAt, s.latitude - dLat, s.latitude + dLat, s.longitude - dLon, s.longitude + dLon)
    }

    suspend fun status(db: AppDatabase, groupKeys: List<String>): Status? {
        val rows = db.suspectDao().all().filter { it.groupKey in groupKeys }
        if (rows.isEmpty()) return null
        val first = rows.minBy { it.markedAt }
        return Status(first.markedAt, rows.sumOf { newMeasurements(db, it.groupKey, it.markedAt) }, scansNear(db, first), rows.all { it.auto })
    }

    /**
     * Entscheidet über alle markierten Stationen. Höchstens einmal pro Minute (wird nach jedem Aufzeichnen
     * aufgerufen). Gibt die Zahl der gelöschten Stationen zurück.
     *
     * Erst das Billige: eigene neue Messungen aller Markierten in einer Abfrage. Scans in der Nähe werden nur für
     * Stationen im Umkreis der eigenen Position [here] gezählt, und die aufwendige Zählung passender
     * Nachbarmessungen läuft nur noch, bevor wirklich gelöscht würde.
     */
    suspend fun check(
        db: AppDatabase,
        minMeasurements: Int,
        here: Pair<Double, Double>,
        now: Long = System.currentTimeMillis(),
        force: Boolean = false,
    ): Int {
        if (!force && now - lastCheck < CHECK_INTERVAL_MS) return 0
        lastCheck = now
        val dao = db.suspectDao()
        val rows = dao.all()
        if (rows.isEmpty()) return 0
        val own = dao.newOwnMeasurements().associate { it.groupKey to it.n }
        var removed = 0
        for ((_, group) in rows.groupBy { it.stationKey }) {
            val first = group.minBy { it.markedAt }
            when {
                // Oft genug wieder gemessen: Die Station gibt es wirklich.
                group.sumOf { own[it.groupKey] ?: 0 } >= minMeasurements -> dao.clear(group.map { it.groupKey }, now)
                distanceM(here.first, here.second, first.latitude, first.longitude) > CHECK_RADIUS_M -> Unit
                scansNear(db, first) < NEAR_MIN_SCANS -> Unit
                // Auch passende Nachbarmessungen bestätigen die Station.
                group.sumOf { newMeasurements(db, it.groupKey, it.markedAt) } >= minMeasurements -> dao.clear(group.map { it.groupKey }, now)
                // In der Nähe aufgezeichnet, aber nicht (oft genug) gehört: löschen.
                else -> {
                    db.withTransaction {
                        for (s in group) {
                            dao.deleteMeasurements(s.groupKey)
                            dao.deleteOcid(s.groupKey)
                            dao.deleteEstimate(s.groupKey)
                            dao.deleteCells(s.groupKey)
                        }
                        dao.delete(group.map { it.groupKey })
                    }
                    removed++
                }
            }
        }
        return removed
    }
}
