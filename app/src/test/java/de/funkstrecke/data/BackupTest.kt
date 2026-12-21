package de.funkstrecke.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "test.db"

    @After
    fun cleanUp() {
        listOf(name, "restore_check.db", "restore_pending.db").forEach { context.deleteDatabase(it) }
    }

    private fun measurement(t: Long) = MeasurementEntity(
        cellKey = "c", groupKey = "g", time = t, latitude = 49.0, longitude = 11.0, accuracyM = 5f,
        dbm = -90, quality = -10, sinr = 5, timingAdvance = 3, serving = true,
    )

    private fun backup(db: AppDatabase) = ByteArrayOutputStream().also { Backup.write(context, db, it) }.toByteArray()

    private fun zip(entry: String, bytes: ByteArray) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry(entry))
            it.write(bytes)
        }
    }.toByteArray()

    @Test
    fun sichernUndWiederherstellen() = runBlocking {
        var db = AppDatabase.open(context, name)
        db.cellDao().insertMeasurement(measurement(1))
        db.cellDao().insertMeasurement(measurement(2))
        val file = backup(db)
        db.cellDao().insertMeasurement(measurement(3))

        assertEquals(Backup.Content(cells = 0, measurements = 2, lastMeasurementAt = 2), Backup.prepare(context, file.inputStream()))
        // Prüfen allein ändert nichts.
        assertEquals(3, db.cellDao().countMeasurements())
        Backup.commit(context)
        db.close()
        Backup.applyPending(context, name)

        db = AppDatabase.open(context, name)
        assertEquals(listOf(1L, 2L), db.cellDao().allMeasurements().map { it.time })
        db.close()
        // Kein zweiter Tausch beim nächsten Start
        assertFalse(context.getDatabasePath("restore_pending.db").exists())
    }

    /** Sicherung aus Datenbankstand 9 (App 2.28): Spalte caAnchorKey fehlt noch */
    @Test
    fun alteSicherungWirdAngepasst() = runBlocking {
        val db = AppDatabase.open(context, name)
        db.cellDao().insertMeasurement(measurement(1))
        db.close()
        val path = context.getDatabasePath(name)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            // Tabelle ohne die neue Spalte anlegen (DROP COLUMN kennt das SQLite älterer Android-Versionen nicht).
            val sql = it.rawQuery("SELECT sql FROM sqlite_master WHERE name = 'cells'", null).use { c ->
                c.moveToFirst()
                c.getString(0)
            }
            val old = sql.replace(", `caAnchorKey` TEXT", "")
            assertFalse(old == sql)
            it.execSQL("DROP TABLE cells")
            it.execSQL(old)
            it.version = 9
        }
        assertEquals(1, Backup.prepare(context, zip("funkstrecke.db", path.readBytes()).inputStream()).measurements)
    }

    @Test
    fun falscheDateienWerdenAbgelehnt() {
        for (bytes in listOf("kein zip".toByteArray(), zip("foto.jpg", ByteArray(10)), zip("funkstrecke.db", ByteArray(5_000) { 7 }))) {
            assertThrows(IOException::class.java) { runBlocking { Backup.prepare(context, bytes.inputStream()) } }
            assertFalse(File(context.getDatabasePath("restore_check.db").path).exists())
        }
    }

    @Test
    fun neuereSicherungWirdAbgelehnt() {
        val db = AppDatabase.open(context, name)
        runBlocking { db.cellDao().countCells() }
        db.close()
        val path = context.getDatabasePath(name)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = AppDatabase.VERSION + 1 }
        assertThrows(IOException::class.java) { runBlocking { Backup.prepare(context, zip("funkstrecke.db", path.readBytes()).inputStream()) } }
    }
}
