package de.funkstrecke.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Absturzbericht: Hält Abstürze fest, damit die Ursache gefunden werden kann.
 *
 * - Abstürze im Kotlin-Code: eigener Handler schreibt den Stacktrace in eine Datei.
 * - Ab Android 11 zusätzlich die Gründe, aus denen Android die App beendet hat
 *   (Absturz, „App reagiert nicht“ samt Thread-Abbild, Speichermangel).
 * Beim nächsten Start zeigt die App den Bericht einmal an (teilen oder schließen).
 */
object CrashLog {
    private const val PREFS = "crash_log"
    private const val MAX_TRACE_CHARS = 60_000

    @Volatile
    private var installed = false

    private fun file(context: Context) = File(context.applicationContext.filesDir, "crash/last.txt")

    /** Eigenen Handler einhängen; der bisherige (Android) läuft danach weiter. */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val text = buildString {
                    appendLine("${header(app)} · ${stamp(System.currentTimeMillis())}")
                    appendLine("Thread: ${thread.name}")
                    append(sw.toString().take(MAX_TRACE_CHARS))
                }
                file(app).apply { parentFile?.mkdirs() }.writeText(text)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Bericht seit dem letzten Anzeigen, oder null. */
    fun pending(context: Context): String? {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val since = prefs.getLong("shownUntil", 0L)
        val parts = ArrayList<String>()
        file(app).takeIf { it.exists() }?.let { f -> runCatching { f.readText() }.getOrNull()?.let { parts += it } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) parts += exitReasons(app, since)
        // Beim allerersten Start nach dem Update keine alten Einträge von früher zeigen.
        if (since == 0L && !file(app).exists()) {
            markShown(app)
            return null
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n— — —\n\n")
    }

    /** Bericht als gesehen markieren. */
    fun markShown(context: Context) {
        val app = context.applicationContext
        file(app).delete()
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("shownUntil", System.currentTimeMillis()).apply()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasons(context: Context, since: Long): List<String> {
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val infos = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 10) }.getOrNull().orEmpty()
        return infos.filter { it.timestamp > since && it.reason in REPORTED }.map { info ->
            buildString {
                appendLine("${header(context)} · ${stamp(info.timestamp)}")
                appendLine("Android: ${reasonName(info.reason)}${info.description?.let { " – $it" } ?: ""}")
                appendLine("Prozess: ${info.processName} · Speicher (PSS): ${info.pss / 1024} MB")
                if (info.reason == ApplicationExitInfo.REASON_ANR) {
                    runCatching {
                        info.traceInputStream?.bufferedReader()?.use { r ->
                            val buf = CharArray(MAX_TRACE_CHARS)
                            val n = r.read(buf)
                            if (n > 0) append(String(buf, 0, n))
                        }
                    }
                }
            }
        }
    }

    private val REPORTED = setOf(
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    )

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "Absturz"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Absturz (nativ)"
        ApplicationExitInfo.REASON_ANR -> "App reagiert nicht (ANR)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Speichermangel"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "zu hoher Verbrauch"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Start fehlgeschlagen"
        else -> "Grund $reason"
    }

    private fun header(context: Context): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return "Funkstrecke $version · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}"
    }

    private fun stamp(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(ms))
}
