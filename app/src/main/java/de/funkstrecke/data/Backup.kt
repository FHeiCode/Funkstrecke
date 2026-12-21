package de.funkstrecke.data

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import de.funkstrecke.util.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Sicherung und Wiederherstellung der ganzen Datenbank als ZIP-Datei.
 *
 * Sichern: SQLite schreibt mit VACUUM INTO einen festen Stand in eine neue Datei, auch bei laufender Aufzeichnung.
 *
 * Wiederherstellen in zwei Schritten: [prepare] entpackt die Datei, prüft sie und hebt sie auf den aktuellen
 * Datenbankstand. Erst [commit] merkt sie zum Tausch vor. Getauscht wird beim nächsten Start in
 * [applyPending], bevor die Datenbank geöffnet wird. Bis dahin bleiben die alten Daten unberührt.
 */
object Backup {
    private const val ENTRY = "funkstrecke.db"
    private const val CHECK_DB = "restore_check.db"
    private const val PENDING_DB = "restore_pending.db"

    /** VACUUM INTO braucht SQLite 3.27, in Android ab Version 11 */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Inhalt einer geprüften Sicherung */
    data class Content(val cells: Int, val measurements: Int, val lastMeasurementAt: Long?)

    suspend fun write(context: Context, target: Uri) = withContext(Dispatchers.IO) {
        val out = context.contentResolver.openOutputStream(target, "wt") ?: throw IOException(tr("Datei lässt sich nicht öffnen", "Cannot open the file"))
        out.use { write(context, AppDatabase.get(context), it) }
    }

    internal fun write(context: Context, db: AppDatabase, out: OutputStream) {
        val copy = File(context.cacheDir, "backup.db")
        copy.delete()
        try {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO '${copy.path.replace("'", "''")}'")
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(ENTRY))
                copy.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        } finally {
            copy.delete()
        }
    }

    suspend fun prepare(context: Context, source: Uri): Content = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(source) ?: throw IOException(tr("Datei lässt sich nicht öffnen", "Cannot open the file"))
        input.use { prepare(context, it) }
    }

    internal suspend fun prepare(context: Context, input: InputStream): Content {
        discard(context)
        try {
            val file = context.getDatabasePath(CHECK_DB)
            file.parentFile?.mkdirs()
            unzip(input, file)
            checkFile(file)
            // Mit Room öffnen: führt fehlende Migrationen aus und prüft, ob alle Tabellen passen.
            val db = AppDatabase.open(context, CHECK_DB)
            try {
                val dao = db.cellDao()
                return Content(dao.countCells(), dao.countMeasurements(), dao.lastMeasurementAt())
            } finally {
                db.close()
            }
        } catch (e: Exception) {
            withContext(NonCancellable) { discard(context) }
            throw e
        }
    }

    private fun unzip(input: InputStream, target: File) {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == ENTRY) {
                    target.outputStream().use { zip.copyTo(it) }
                    return
                }
            }
        }
        throw IOException(tr("Das ist keine Funkstrecke-Sicherung", "This is not a Funkstrecke backup"))
    }

    private fun checkFile(file: File) {
        val (version, ok) = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val intact = db.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
                db.version to intact
            }
        } catch (e: android.database.sqlite.SQLiteException) {
            0 to false
        }
        if (!ok) throw IOException(tr("Die Sicherung ist beschädigt", "The backup is damaged"))
        if (version > AppDatabase.VERSION) {
            throw IOException(tr("Die Sicherung stammt aus einer neueren App-Version. Bitte zuerst die App aktualisieren.", "The backup is from a newer app version. Please update the app first."))
        }
        // Version 1 würde Room beim Öffnen verwerfen.
        if (version < 2) throw IOException(tr("Das ist keine Funkstrecke-Sicherung", "This is not a Funkstrecke backup"))
    }

    /** Verwirft eine geprüfte, noch nicht vorgemerkte Sicherung. */
    fun discard(context: Context) {
        context.deleteDatabase(CHECK_DB)
    }

    /** Merkt die mit [prepare] geprüfte Sicherung zum Tausch beim nächsten Start vor. */
    internal fun commit(context: Context) {
        val checked = context.getDatabasePath(CHECK_DB)
        // Nach dem Schließen steht alles in der Hauptdatei; ein Rest im WAL hieße, dass etwas fehlt.
        if (File(checked.path + "-wal").length() > 0L) throw IOException(tr("Die Sicherung ließ sich nicht vorbereiten", "The backup could not be prepared"))
        val pending = context.getDatabasePath(PENDING_DB)
        pending.delete()
        if (!checked.renameTo(pending)) throw IOException(tr("Die Sicherung ließ sich nicht vorbereiten", "The backup could not be prepared"))
        discard(context)
        // Bereinigung und Neuberechnung für die wiederhergestellten Daten noch einmal laufen lassen.
        context.getSharedPreferences("maintenance", Context.MODE_PRIVATE).edit()
            .remove("cleaned_stale_modem_values").remove("recomputed_with_one_place_spread")
            .remove("split_neighbours").commit()
    }

    /** Vormerken und App neu starten. */
    fun commitAndRestart(context: Context) {
        val app = context.applicationContext
        commit(app)
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.component?.let {
            app.startActivity(Intent.makeRestartActivityTask(it))
        }
        Runtime.getRuntime().exit(0)
    }

    /**
     * Tauscht eine vorgemerkte Sicherung ein. Nur aufrufen, solange die Datenbank [name] nicht geöffnet ist. Wird
     * der Tausch unterbrochen, ist die vorgemerkte Datei noch da, und er läuft beim nächsten Start noch einmal.
     */
    internal fun applyPending(context: Context, name: String) {
        val pending = context.getDatabasePath(PENDING_DB)
        if (!pending.exists()) return
        val target = context.getDatabasePath(name)
        listOf("-wal", "-shm", "-journal").forEach { File(target.path + it).delete() }
        pending.renameTo(target)
    }
}
