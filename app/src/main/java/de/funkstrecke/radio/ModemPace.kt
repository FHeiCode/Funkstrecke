package de.funkstrecke.radio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock

/**
 * Wie oft Android frische Zellmessungen erlaubt (AOSP, DeviceStateMonitor): alle 2 s bei eingeschaltetem
 * Display ohne WLAN oder am Ladegerät, sonst nur alle 10 s. Wer öfter fragt, bekommt den alten Stand.
 */
object ModemPace {
    const val SHORT_MS = 2_000L
    const val LONG_MS = 10_000L

    /** Zuschlag beim Planen, damit eine Anfrage nicht knapp vor Ablauf der Grenze kommt */
    const val MARGIN_MS = 500L

    @Volatile
    private var lastRequestAt = 0L

    /** Zeit seit der letzten Bitte um eine frische Messung */
    fun sinceRequestMs(): Long = if (lastRequestAt == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - lastRequestAt

    /** Mindestabstand für diesen Gerätezustand */
    fun limitMs(screenOn: Boolean, wifi: Boolean, charging: Boolean): Long =
        if (screenOn && (!wifi || charging)) SHORT_MS else LONG_MS

    fun limitMs(context: Context): Long {
        val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        if (!screenOn) return LONG_MS
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = runCatching {
            cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrNull() == true
        val charging = context.getSystemService(BatteryManager::class.java)?.isCharging == true
        return limitMs(screenOn, wifi, charging)
    }

    /**
     * Darf jetzt frisch gemessen werden? Merkt sich die Anfrage, wenn ja. Gilt für Aufzeichnung, Live-Tab und
     * Karte gemeinsam, damit sie sich nicht gegenseitig ausbremsen.
     */
    @Synchronized
    fun tryRequest(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastRequestAt != 0L && now - lastRequestAt < limitMs(context)) return false
        lastRequestAt = now
        return true
    }
}
