package de.funkstrecke.util

import android.content.Context
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import de.funkstrecke.radio.ModemPace

/** Was beim Scannen passiert, während telefoniert oder viel übertragen wird. */
enum class CallBehavior {
    PAUSE,
    PASSIVE,
    NORMAL,
    ;

    val label: String
        get() = when (this) {
            PAUSE -> tr("Pausieren", "Pause")
            PASSIVE -> tr("Nur mitlesen", "Listen only")
            NORMAL -> tr("Weiter scannen", "Keep scanning")
        }

    /** Bezeichnung in der Auswahl für Datenverkehr */
    val dataLabel: String get() = if (this == PASSIVE) tr("Schonend", "Gentle") else label

    val callDescription: String
        get() = when (this) {
            PAUSE -> tr(
                "Keine Zell-Scans während eines Gesprächs. Die Position läuft weiter, nach dem Auflegen geht es normal weiter.",
                "No cell scans during a call. Location keeps running; scanning resumes normally after hanging up.",
            )
            PASSIVE -> tr(
                "Das Modem wird nicht um neue Messungen gebeten; die App liest nur, was es ohnehin meldet, höchstens alle 30 s.",
                "The modem is not asked for new measurements; the app only reads what it reports anyway, at most every 30 s.",
            )
            NORMAL -> tr(
                "Scans wie sonst. Kann auf manchen Geräten zu Aussetzern im Gespräch führen.",
                "Scans as usual. May cause audio dropouts during calls on some devices.",
            )
        }

    val dataDescription: String
        get() = when (this) {
            PAUSE -> tr(
                "Keine Zell-Scans, solange viel übertragen wird. Achtung: Gerade dann liefert die verbundene Zelle Timing Advance.",
                "No cell scans while lots of data is transferred. Note: that is exactly when the serving cell provides timing advance.",
            )
            PASSIVE -> tr(
                "Höchstens alle 10 s eine frische Messung. Empfohlen, auch für Fahrten mit Musik oder Navigation.",
                "A fresh measurement at most every 10 s. Recommended, also for trips with music or navigation.",
            )
            NORMAL -> tr(
                "Scans wie sonst. Kann auf manchen Geräten den Datendurchsatz kurz bremsen.",
                "Scans as usual. May briefly slow down data throughput on some devices.",
            )
        }
}

/** Warum gerade Rücksicht genommen wird. */
enum class Busy { NONE, CALL, DATA }

/** Ergebnis für einen anstehenden Scan: [forceRefresh] = null heißt auslassen. */
data class ScanDecision(val busy: Busy, val forceRefresh: Boolean?)

/**
 * Erkennt Telefonate (über den Audio-Modus, auch VoLTE/WLAN-Call, ohne zusätzliche Berechtigung)
 * und starken mobilen Datenverkehr (über TrafficStats) und entscheidet, wie gescannt wird.
 */
object CallGuard {
    /** Mindestabstand zwischen passiven Scans während eines Gesprächs */
    const val PASSIVE_CALL_INTERVAL_MS = 30_000L

    /** „Schonend“ bei Datenverkehr: höchstens so oft eine frische Messung */
    const val GENTLE_DATA_INTERVAL_MS = 10_000L

    /** Länger wird der Zwischenspeicher des Modems nie ohne frische Messung gelesen (außer im Telefonat) */
    const val MAX_CACHED_MS = 25_000L

    /** Ab diesem mobilen Durchsatz gilt die Verbindung als ausgelastet: 32 kB/s ≈ 256 kbit/s */
    const val BUSY_BYTES_PER_SECOND = 32_000.0

    /** AudioManager.MODE_CALL_SCREENING (ab Android 10), als Zahl für ältere Versionen */
    private const val MODE_CALL_SCREENING = 4

    fun inCall(context: Context): Boolean {
        val mode = context.getSystemService(AudioManager::class.java)?.mode ?: return false
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == MODE_CALL_SCREENING
    }

    private var lastBytes = -1L
    private var lastSampleAt = 0L
    private var lastBusy = false

    /**
     * Mobiler Datendurchsatz anderer Apps seit dem letzten Aufruf (mindestens 1 s Fenster) über der Schwelle?
     * Der eigene Verkehr (Kartenkacheln, OSM-Masten, Geländedaten) zählt nicht: Sonst schaltete schon das
     * Laden der Karte auf „schonend“.
     */
    @Synchronized
    fun dataBusy(): Boolean {
        val rx = TrafficStats.getMobileRxBytes()
        val tx = TrafficStats.getMobileTxBytes()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) return false
        val uid = Process.myUid()
        val ownRx = TrafficStats.getUidRxBytes(uid)
        val ownTx = TrafficStats.getUidTxBytes(uid)
        val own = if (ownRx == TrafficStats.UNSUPPORTED.toLong() || ownTx == TrafficStats.UNSUPPORTED.toLong()) 0L else ownRx + ownTx
        // Eigener Zähler umfasst auch WLAN; bei mobiler Verbindung ist er nahezu vollständig mobil.
        val bytes = rx + tx - own
        val now = SystemClock.elapsedRealtime()
        if (lastBytes < 0 || bytes < lastBytes) {
            lastBytes = bytes
            lastSampleAt = now
            return false
        }
        val elapsed = now - lastSampleAt
        if (elapsed < 1_000) return lastBusy
        lastBusy = (bytes - lastBytes) * 1000.0 / elapsed >= BUSY_BYTES_PER_SECOND
        lastBytes = bytes
        lastSampleAt = now
        return lastBusy
    }

    fun decide(context: Context, forceRefresh: Boolean, lastScanAt: Long, now: Long): ScanDecision {
        if (inCall(context)) {
            val f = when (SettingsStore.callBehavior.value) {
                CallBehavior.PAUSE -> null
                CallBehavior.PASSIVE -> if (now - lastScanAt >= PASSIVE_CALL_INTERVAL_MS) false else null
                CallBehavior.NORMAL -> forceRefresh
            }
            return ScanDecision(Busy.CALL, f)
        }
        val sinceFresh = ModemPace.sinceRequestMs()
        if (dataBusy()) return ScanDecision(Busy.DATA, duringData(SettingsStore.dataBehavior.value, forceRefresh, sinceFresh))
        return ScanDecision(Busy.NONE, freshOrDue(forceRefresh, sinceFresh))
    }

    /**
     * Bei starkem Datenverkehr. „Schonend“ fragt seltener, aber es fragt: Der Zwischenspeicher des Modems
     * erneuert sich nicht von selbst. Bis 2.34.3 las die App hier nur ihn; lief auf der Autobahn Musik oder
     * Navigation, blieben die Werte bis zu 33 Minuten stehen (Messprotokoll 20.12.2026).
     */
    internal fun duringData(behavior: CallBehavior, wanted: Boolean, sinceFreshMs: Long): Boolean? = when (behavior) {
        CallBehavior.PAUSE -> null
        CallBehavior.PASSIVE -> if (sinceFreshMs >= GENTLE_DATA_INTERVAL_MS) true else null
        CallBehavior.NORMAL -> freshOrDue(wanted, sinceFreshMs)
    }

    /** Auch ohne „frische Messung“ (Profil Sparsam) spätestens nach [MAX_CACHED_MS] einmal neu messen. */
    internal fun freshOrDue(wanted: Boolean, sinceFreshMs: Long): Boolean = wanted || sinceFreshMs >= MAX_CACHED_MS
}
