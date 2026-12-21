package de.funkstrecke.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** Eine erkannte Funkzelle mit zusammengefassten Messwerten. */
@Entity(tableName = "cells")
data class CellEntity(
    /** Zellkennung, siehe CellRecord.key */
    @PrimaryKey val id: String,
    /** Basisstation, zu der die Zelle gehört (4G: eNodeB, sonst die Zelle selbst) */
    val groupKey: String,
    val rat: String,
    val mcc: String?,
    val mnc: String?,
    val plmnInferred: Boolean,
    val area: Int?,
    val cellId: Long?,
    val nodeId: Long?,
    val sector: Int?,
    val pci: Int?,
    val arfcn: Int?,
    val band: String?,
    val bandMhz: String?,
    val freqMhz: Double?,
    val firstSeen: Long,
    val lastSeen: Long,
    val samples: Int,
    val servingSamples: Int,
    val bestDbm: Int?,
    val lastDbm: Int?,
    val lastQuality: Int?,
    val lastSinr: Int?,
    val minDistanceM: Int?,
    /** LTE-Ankerzelle: Scans, in denen EN-DC (5G NSA) verbunden war */
    @ColumnInfo(defaultValue = "0") val endcConnectedSamples: Int = 0,
    /** LTE-Ankerzelle: Scans, in denen EN-DC verfügbar oder verbunden war */
    @ColumnInfo(defaultValue = "0") val endcAvailableSamples: Int = 0,
    /** NR-Zelle: Station der LTE-Ankerzelle, mit der sie zuletzt als NR-Zweig gemessen wurde */
    val nrAnchorKey: String? = null,
    /** Zelle ohne Cell-ID, zuletzt als Sekundärzelle (Trägerbündelung) gemessen: Station der verbundenen Zelle */
    val caAnchorKey: String? = null,
)

/** Eine einzelne Messung mit GPS-Position, Grundlage der Standortschätzung. */
@Entity(
    tableName = "measurements",
    indices = [Index("groupKey"), Index("cellKey")],
)
data class MeasurementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cellKey: String,
    val groupKey: String,
    val time: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float?,
    val dbm: Int?,
    val quality: Int?,
    val sinr: Int?,
    val timingAdvance: Int?,
    val serving: Boolean,
    /** EN-DC-Zustand beim Scan (Name von EndcMode), null = unbekannt */
    val endc: String? = null,
)

/** Aktuelle Standortschätzung einer Basisstation. */
@Entity(tableName = "estimates")
data class EstimateEntity(
    @PrimaryKey val groupKey: String,
    val latitude: Double,
    val longitude: Double,
    /** Radius, in dem der Mast mit etwa 95 % Wahrscheinlichkeit steht */
    val radiusM: Double,
    val method: String,
    /** Anzahl der Messorte (nach Zusammenfassen auf ein 20-m-Raster) */
    val spots: Int,
    val measurements: Int,
    val updatedAt: Long,
)

@Dao
interface CellDao {
    // Große Listen in einer Transaktion lesen: Sonst kann Android sie in mehreren Stücken (CursorWindow)
    // nachladen, und wenn dazwischen Zeilen gelöscht werden, stürzt das Lesen ab („Couldn't read row …“).
    // Gilt für alle beobachteten Listen in dieser Datei.
    @Transaction
    @Query("SELECT * FROM cells ORDER BY lastSeen DESC")
    fun observeCells(): Flow<List<CellEntity>>

    @Query("SELECT COUNT(*) FROM cells")
    fun observeCellCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM cells")
    suspend fun countCells(): Int

    @Query("SELECT COUNT(*) FROM measurements")
    suspend fun countMeasurements(): Int

    @Query("SELECT MAX(time) FROM measurements")
    suspend fun lastMeasurementAt(): Long?

    @Query("SELECT * FROM cells WHERE id = :id")
    suspend fun getCell(id: String): CellEntity?

    @Query("SELECT * FROM cells")
    suspend fun allCells(): List<CellEntity>

    @Query("SELECT * FROM cells WHERE groupKey = :groupKey")
    suspend fun cellsOfGroup(groupKey: String): List<CellEntity>

    /** Stationen, die eine Zelle mit dieser Technik, diesem Träger und dieser PCI mit Cell-ID kennen */
    @Query("SELECT DISTINCT groupKey FROM cells WHERE rat = :rat AND arfcn = :arfcn AND pci = :pci AND cellId IS NOT NULL")
    suspend fun groupsWithCell(rat: String, arfcn: Int, pci: Int): List<String>

    /** Nachbarzelle [base] und ihre Geschwister an anderen Orten („[base]|r2“ …), zuletzt gesehene zuerst */
    @Query("SELECT id FROM cells WHERE id = :base OR (id > :base || '|r' AND id < :base || '|s') ORDER BY lastSeen DESC")
    suspend fun neighbourIds(base: String): List<String>

    @Query(
        "SELECT EXISTS (SELECT 1 FROM measurements WHERE cellKey = :id " +
            "AND latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east)",
    )
    suspend fun measuredIn(id: String, south: Double, north: Double, west: Double, east: Double): Boolean

    @Query("SELECT EXISTS (SELECT 1 FROM measurements WHERE cellKey = :id)")
    suspend fun hasMeasurements(id: String): Boolean

    @Query("SELECT * FROM measurements WHERE cellKey = :id")
    suspend fun measurementsOfCell(id: String): List<MeasurementEntity>

    @Query("UPDATE measurements SET cellKey = :newId, groupKey = :newId WHERE id IN (:ids)")
    suspend fun moveMeasurements(ids: List<Long>, newId: String)

    /** TAC-Platzhalter „unbekannt“ (16 Bit bei 4G, 24 Bit bei 5G) entfernen */
    @Query("UPDATE cells SET area = NULL WHERE (rat = '4G' AND area >= 65534) OR (rat = '5G' AND area >= 16777214)")
    suspend fun clearPlaceholderAreas()

    @Upsert
    suspend fun upsertCell(cell: CellEntity)

    @Insert
    suspend fun insertMeasurement(measurement: MeasurementEntity)

    @Query("SELECT COUNT(*) FROM measurements")
    fun observeMeasurementCount(): Flow<Int>

    @Query("SELECT * FROM measurements ORDER BY time")
    suspend fun allMeasurements(): List<MeasurementEntity>

    /** Messungen seitenweise (für den Export großer Protokolle, ohne alles im Speicher zu halten) */
    @Query("SELECT * FROM measurements WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun measurementsAfter(afterId: Long, limit: Int): List<MeasurementEntity>

    @Query("SELECT * FROM measurements WHERE groupKey = :groupKey ORDER BY time DESC LIMIT :limit")
    suspend fun measurementsForGroup(groupKey: String, limit: Int): List<MeasurementEntity>


    @Transaction
    @Query("SELECT * FROM measurements WHERE groupKey = :groupKey ORDER BY time DESC LIMIT :limit")
    fun observeMeasurementsForGroup(groupKey: String, limit: Int): Flow<List<MeasurementEntity>>


    @Transaction
    @Query("SELECT * FROM estimates")
    fun observeEstimates(): Flow<List<EstimateEntity>>

    /** Mittelpunkt der Messorte je Zelle, für die Zuordnung über die PCI-Gruppe */
    @Transaction
    @Query(
        "SELECT cellKey, AVG(latitude) AS latitude, AVG(longitude) AS longitude, COUNT(*) AS n " +
            "FROM measurements WHERE accuracyM IS NULL OR accuracyM <= 100 GROUP BY cellKey",
    )
    fun observeCentroids(): Flow<List<CellCentroid>>

    /**
     * Abdeckung: genaue Messpunkte je ~50-m-Feld, Betreiber und Technik zusammengefasst.
     * Rastergröße wie COVERAGE_LAT_STEP / COVERAGE_LON_STEP (Room erlaubt hier keine Konstanten-Ausdrücke).
     */
    @Transaction
    @Query(
        "SELECT c.mcc AS mcc, c.mnc AS mnc, c.rat AS rat, " +
            "CAST(m.latitude / 0.00045 AS INTEGER) AS latIdx, " +
            "CAST(m.longitude / 0.0007 AS INTEGER) AS lonIdx, " +
            "MAX(m.dbm) AS bestDbm, AVG(m.dbm) AS avgDbm, COUNT(*) AS n, MAX(m.time) AS lastTime " +
            "FROM measurements m JOIN cells c ON c.id = m.cellKey " +
            "WHERE m.dbm IS NOT NULL AND m.accuracyM IS NOT NULL AND m.accuracyM <= 100 " +
            "GROUP BY c.mcc, c.mnc, c.rat, latIdx, lonIdx",
    )
    fun observeCoverage(): Flow<List<CoverageTile>>

    /** Messpunkte der verbundenen Zelle mit TAC/LAC, zeitlich sortiert (für die Tracking-Area-Karte). */
    @Query(
        "SELECT m.time AS time, m.latitude AS latitude, m.longitude AS longitude, m.accuracyM AS accuracyM, " +
            "c.area AS area, c.rat AS rat, c.mcc AS mcc, c.mnc AS mnc " +
            "FROM measurements m JOIN cells c ON c.id = m.cellKey " +
            "WHERE m.serving = 1 AND c.area IS NOT NULL AND m.accuracyM IS NOT NULL AND m.accuracyM <= 100 " +
            "ORDER BY m.time",
    )
    suspend fun servingTaPoints(): List<TaPoint>

    /** 5G-NSA-Abdeckung: bester EN-DC-Zustand je ~50-m-Feld und Betreiber der verbundenen Zelle. */
    @Transaction
    @Query(
        "SELECT c.mcc AS mcc, c.mnc AS mnc, " +
            "CAST(m.latitude / 0.00045 AS INTEGER) AS latIdx, " +
            "CAST(m.longitude / 0.0007 AS INTEGER) AS lonIdx, " +
            "MAX(CASE m.endc WHEN 'SA' THEN 4 WHEN 'CONNECTED' THEN 3 WHEN 'AVAILABLE' THEN 2 " +
            "WHEN 'RESTRICTED' THEN 1 ELSE 0 END) AS endcRank, COUNT(*) AS n " +
            "FROM measurements m JOIN cells c ON c.id = m.cellKey " +
            "WHERE m.serving = 1 AND m.endc IS NOT NULL AND m.accuracyM IS NOT NULL AND m.accuracyM <= 100 " +
            "GROUP BY c.mcc, c.mnc, latIdx, lonIdx",
    )
    fun observeEndcCoverage(): Flow<List<EndcTile>>


    @Transaction
    @Query("SELECT * FROM measurements WHERE groupKey IN (:groupKeys) ORDER BY time DESC LIMIT :limit")
    fun observeMeasurementsForGroups(groupKeys: List<String>, limit: Int): Flow<List<MeasurementEntity>>

    @Query("SELECT * FROM estimates")
    suspend fun allEstimatesOnce(): List<EstimateEntity>

    /** Alle Stationen mit Messpunkten, für eine vollständige Neuberechnung der Schätzungen. */
    @Query("SELECT DISTINCT m.groupKey AS groupKey, c.rat AS rat FROM measurements m JOIN cells c ON c.id = m.cellKey")
    suspend fun measuredGroups(): List<GroupRat>

    /** Messungen der verbundenen Zellen, nach Zelle und Zeit sortiert (Suche nach eingefrorenen Werten) */
    @Query(
        "SELECT cellKey, time, latitude, longitude, dbm, quality, sinr, timingAdvance FROM measurements " +
            "WHERE serving = 1 ORDER BY cellKey, time",
    )
    suspend fun servingSnapshots(): List<ServingSnapshot>

    /** Alle Messungen ganzer Scans löschen (ein Scan = ein Zeitpunkt) */
    @Query("DELETE FROM measurements WHERE time IN (:times)")
    suspend fun deleteMeasurementsAt(times: List<Long>): Int

    @Upsert
    suspend fun upsertEstimate(estimate: EstimateEntity)

    @Query("DELETE FROM estimates WHERE groupKey = :groupKey")
    suspend fun deleteEstimate(groupKey: String)

    @Query("DELETE FROM cells")
    suspend fun clearCells()


    @Transaction
    @Query("SELECT * FROM opencellid")
    fun observeOcid(): Flow<List<OcidEntity>>

    @Query("SELECT * FROM opencellid")
    suspend fun allOcid(): List<OcidEntity>

    @Query("SELECT * FROM opencellid WHERE cellKey = :cellKey")
    suspend fun getOcid(cellKey: String): OcidEntity?

    @Upsert
    suspend fun upsertOcid(entity: OcidEntity)

    @Query("DELETE FROM opencellid")
    suspend fun clearOcid()

    @Query("DELETE FROM measurements")
    suspend fun clearMeasurements()

    @Query("DELETE FROM estimates")
    suspend fun clearEstimates()
}

@Database(
    entities = [
        CellEntity::class, MeasurementEntity::class, EstimateEntity::class, OcidEntity::class,
        OsmMastEntity::class, OsmTileEntity::class, SuspectEntity::class,
    ],
    version = AppDatabase.VERSION,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun cellDao(): CellDao
    abstract fun osmDao(): OsmDao
    abstract fun suspectDao(): SuspectDao

    companion object {
        const val VERSION = 10
        const val NAME = "funkstrecke.db"

        @Volatile
        private var instance: AppDatabase? = null

        /**
         * 6 → 7: Sammelzellen mit ungültiger Cell-ID entfernen (2^28 − 1 bzw. 2^36 − 1). Unter ihnen waren
         * alle Nachbarzellen vermischt gespeichert; ihre Messungen lassen sich keiner Zelle mehr zuordnen.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val bad = "SELECT id FROM cells WHERE cellId IN (268435455, 68719476735)"
                val badGroups = "SELECT groupKey FROM cells WHERE cellId IN (268435455, 68719476735)"
                db.execSQL("DELETE FROM measurements WHERE cellKey IN ($bad)")
                db.execSQL("DELETE FROM opencellid WHERE cellKey IN ($bad)")
                db.execSQL("DELETE FROM estimates WHERE groupKey IN ($badGroups)")
                db.execSQL("DELETE FROM cells WHERE cellId IN (268435455, 68719476735)")
            }
        }

        /** 9 → 10: Zuordnung von Sekundärzellen (Trägerbündelung) zur Station der verbundenen Zelle. */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `cells` ADD COLUMN `caAnchorKey` TEXT")
            }
        }

        /** 8 → 9: automatische Markierung möglicher Artefakte; aufgehobene Markierungen bleiben stehen. */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `suspects` ADD COLUMN `auto` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `suspects` ADD COLUMN `clearedAt` INTEGER")
            }
        }

        /** 7 → 8: als verdächtig markierte Stationen. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `suspects` (`groupKey` TEXT NOT NULL, `stationKey` TEXT NOT NULL, " +
                        "`markedAt` INTEGER NOT NULL, `latitude` REAL NOT NULL, `longitude` REAL NOT NULL, PRIMARY KEY(`groupKey`))",
                )
            }
        }

        /** 5 → 6: Zwischenspeicher für Funkmasten aus OpenStreetMap. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `osm_masts` (`id` TEXT NOT NULL, `latitude` REAL NOT NULL, " +
                        "`longitude` REAL NOT NULL, `kind` TEXT, `operator` TEXT, `heightM` REAL, `name` TEXT, " +
                        "`tile` TEXT NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_osm_masts_tile` ON `osm_masts` (`tile`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `osm_tiles` (`tile` TEXT NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`tile`))",
                )
            }
        }

        /** 4 → 5: Zwischenspeicher für den OpenCelliD-Abgleich. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `opencellid` (`cellKey` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                        "`latitude` REAL, `longitude` REAL, `rangeM` INTEGER, `samples` INTEGER, " +
                        "`fetchedAt` INTEGER NOT NULL, `message` TEXT, PRIMARY KEY(`cellKey`))",
                )
            }
        }

        /**
         * 3 → 4: Timing-Advance-Werte von Nachbarzellen und unrealistische Werte entfernen
         * (Modem-Platzhalter wie 1242 ≈ 97 km). Die Schätzungen werden danach neu berechnet.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE measurements SET timingAdvance = NULL WHERE serving = 0 OR timingAdvance > 640 OR timingAdvance < 0")
                db.execSQL("UPDATE cells SET minDistanceM = NULL WHERE servingSamples = 0 OR minDistanceM > 50000")
            }
        }

        /** 2 → 3: EN-DC-Zähler an Zellen, NR-Anker, EN-DC-Zustand je Messpunkt. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cells ADD COLUMN endcConnectedSamples INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cells ADD COLUMN endcAvailableSamples INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cells ADD COLUMN nrAnchorKey TEXT")
                db.execSQL("ALTER TABLE measurements ADD COLUMN endc TEXT")
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    // Eine vorgemerkte Sicherung einsetzen, solange die Datenbank noch zu ist.
                    Backup.applyPending(context.applicationContext, NAME)
                    open(context, NAME).also { instance = it }
                }
            }

        /** Öffnet eine Datenbankdatei mit allen Migrationen; [get] liefert die eine der App. */
        internal fun open(context: Context, name: String): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                // Messdaten bleiben bei Updates erhalten: jede Schemaänderung bekommt eine Migration.
                .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                // Nur Version 1 (altes Erfassungsformular) wird verworfen.
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1)
                .build()
    }
}

/** Station und Funktechnik, für die Neuberechnung. */
data class GroupRat(val groupKey: String, val rat: String)
