package de.funkstrecke.util

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Wie oft und wie gründlich gescannt wird. Beeinflusst den Akkuverbrauch am stärksten. */
data class ScanSettings(
    /** Aufzeichnung: frühestens alle n Sekunden ein Scan */
    val recordIntervalS: Int = 10,
    /** Aufzeichnung: erst nach so vielen Metern Bewegung erneut scannen (0 = immer) */
    val recordMinDistanceM: Int = 15,
    /** Live-Ansicht: Aktualisierung alle n Sekunden */
    val liveIntervalS: Int = 5,
    /** Modem um eine frische Messung bitten statt den letzten Stand zu lesen */
    val forceRefresh: Boolean = true,
    /**
     * Aufzeichnung nach Strecke: In Fahrt schon nach so vielen Metern scannen statt erst nach
     * [recordIntervalS] (0 = aus). Im ICE sonst nur alle 800 m ein Messpunkt.
     */
    val recordTargetM: Int = 150,
    /** Schnellster Takt bei schneller Fahrt (Sekunden); das Modem braucht 1–2 s für eine frische Messung */
    val recordMinIntervalS: Int = 3,
) {
    /** Scan-Abstand in ms für die Geschwindigkeit [speedMs] (m/s, null = unbekannt). */
    fun recordIntervalMs(speedMs: Float?): Long {
        val max = recordIntervalS * 1000L
        if (recordTargetM <= 0 || speedMs == null || speedMs < 0.5f) return max
        val byDistance = (recordTargetM / speedMs * 1000).toLong()
        return byDistance.coerceIn(minOf(recordMinIntervalS * 1000L, max), max)
    }
}

enum class ScanPreset(private val de: String, private val en: String, private val descDe: String, private val descEn: String, val settings: ScanSettings) {
    PRECISE(
        "Genau",
        "Precise",
        "Scan alle 3 s, auch im Stand; in Fahrt alle 50 m (höchstens alle 2 s). Höchster Verbrauch.",
        "Scan every 3 s, even when standing still; when travelling every 50 m (at most every 2 s). Highest consumption.",
        ScanSettings(recordIntervalS = 3, recordMinDistanceM = 0, liveIntervalS = 3, forceRefresh = true, recordTargetM = 50, recordMinIntervalS = 2),
    ),
    BALANCED(
        "Ausgewogen",
        "Balanced",
        "Scan alle 10 s, nur wenn du dich 15 m bewegt hast; in Fahrt alle 150 m (höchstens alle 3 s).",
        "Scan every 10 s, only after you have moved 15 m; when travelling every 150 m (at most every 3 s).",
        ScanSettings(recordIntervalS = 10, recordMinDistanceM = 15, liveIntervalS = 5, forceRefresh = true, recordTargetM = 150, recordMinIntervalS = 3),
    ),
    SAVER(
        "Sparsam",
        "Saver",
        "Scan alle 30 s nach 50 m Bewegung, in Fahrt alle 400 m (höchstens alle 5 s), Zellwerte meist aus dem Zwischenspeicher des Modems, etwa alle 30 s frisch gemessen.",
        "Scan every 30 s after 50 m of movement, when travelling every 400 m (at most every 5 s), cell values mostly from the modem cache, freshly measured about every 30 s.",
        ScanSettings(recordIntervalS = 30, recordMinDistanceM = 50, liveIntervalS = 15, forceRefresh = false, recordTargetM = 400, recordMinIntervalS = 5),
    ),
    ;

    val label: String get() = tr(de, en)
    val description: String get() = tr(descDe, descEn)

    companion object {
        fun matching(settings: ScanSettings): ScanPreset? = entries.firstOrNull { it.settings == settings }
    }
}

object SettingsStore {
    private const val FILE = "settings"
    private var prefs: SharedPreferences? = null
    private val state = MutableStateFlow(ScanPreset.BALANCED.settings)
    val flow: StateFlow<ScanSettings> = state.asStateFlow()
    val current: ScanSettings get() = state.value

    private val callState = MutableStateFlow(CallBehavior.PAUSE)
    val callBehavior: StateFlow<CallBehavior> = callState.asStateFlow()

    fun setCallBehavior(value: CallBehavior) {
        callState.value = value
        prefs?.edit()?.putString("callBehavior", value.name)?.apply()
    }

    private val ocidKeyState = MutableStateFlow("")
    /** API-Schlüssel für OpenCelliD (leer = Abgleich aus) */
    val openCellIdKey: StateFlow<String> = ocidKeyState.asStateFlow()

    fun setOpenCellIdKey(value: String) {
        ocidKeyState.value = value.trim()
        prefs?.edit()?.putString("openCellIdKey", value.trim())?.apply()
    }

    private val strictOsmState = MutableStateFlow(true)
    /**
     * true: Ein OSM-Mast bestätigt eine Station nur, wenn er eindeutig ist (kein anderer Maststandort im Umkreis
     * von 300 m). false: wie bis Version 2.24 jeder Mast höchstens 100 m neben der Schätzung.
     */
    val strictOsm: StateFlow<Boolean> = strictOsmState.asStateFlow()

    fun setStrictOsm(value: Boolean) {
        strictOsmState.value = value
        prefs?.edit()?.putBoolean("strictOsm", value)?.apply()
    }

    private val suspectMinState = MutableStateFlow(1)
    /** So oft muss eine verdächtige Station neu gemessen werden, damit sie bleibt */
    val suspectMinMeasurements: StateFlow<Int> = suspectMinState.asStateFlow()

    fun setSuspectMinMeasurements(value: Int) {
        suspectMinState.value = value.coerceIn(1, 50)
        prefs?.edit()?.putInt("suspectMin", suspectMinState.value)?.apply()
    }

    private val autoArtefactsState = MutableStateFlow(true)
    /** Mögliche Artefakte automatisch als verdächtig markieren (und so ggf. löschen lassen) */
    val autoArtefacts: StateFlow<Boolean> = autoArtefactsState.asStateFlow()

    fun setAutoArtefacts(value: Boolean) {
        autoArtefactsState.value = value
        prefs?.edit()?.putBoolean("autoArtefacts", value)?.apply()
    }

    private val dataSimOnlyState = MutableStateFlow(false)
    /** Dual-SIM: nur die aktuelle Daten-SIM scannen (folgt der Android-Einstellung) */
    val dataSimOnly: StateFlow<Boolean> = dataSimOnlyState.asStateFlow()

    fun setDataSimOnly(value: Boolean) {
        dataSimOnlyState.value = value
        prefs?.edit()?.putBoolean("dataSimOnly", value)?.apply()
    }

    private val excludedSimsState = MutableStateFlow<Set<Int>>(emptySet())
    /** Dual-SIM: abgewählte SIMs (Subscription-IDs). Neue SIMs sind automatisch dabei. */
    val excludedSims: StateFlow<Set<Int>> = excludedSimsState.asStateFlow()

    fun setSimEnabled(subscriptionId: Int, enabled: Boolean) {
        val next = if (enabled) excludedSimsState.value - subscriptionId else excludedSimsState.value + subscriptionId
        excludedSimsState.value = next
        prefs?.edit()?.putStringSet("excludedSims", next.map { it.toString() }.toSet())?.apply()
    }

    private val dataState = MutableStateFlow(CallBehavior.PASSIVE)
    val dataBehavior: StateFlow<CallBehavior> = dataState.asStateFlow()

    fun setDataBehavior(value: CallBehavior) {
        dataState.value = value
        prefs?.edit()?.putString("dataBehavior", value.name)?.apply()
    }

    /** Einmal beim Start von App oder Dienst aufrufen; weitere Aufrufe sind wirkungslos. */
    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        Lang.init(context)
        de.funkstrecke.locate.Terrain.init(context)
        de.funkstrecke.locate.SignalModelStore.init(context)
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        val defaults = ScanPreset.BALANCED.settings
        state.value = ScanSettings(
            recordIntervalS = p.getInt("recordIntervalS", defaults.recordIntervalS),
            recordMinDistanceM = p.getInt("recordMinDistanceM", defaults.recordMinDistanceM),
            liveIntervalS = p.getInt("liveIntervalS", defaults.liveIntervalS),
            forceRefresh = p.getBoolean("forceRefresh", defaults.forceRefresh),
            recordTargetM = p.getInt("recordTargetM", defaults.recordTargetM),
            recordMinIntervalS = p.getInt("recordMinIntervalS", defaults.recordMinIntervalS),
        ).let { s ->
            // Bisher gespeicherte Profile ohne die neuen Werte: Werte des passenden Profils übernehmen.
            if (p.contains("recordTargetM")) {
                s
            } else {
                ScanPreset.entries.firstOrNull {
                    it.settings.recordIntervalS == s.recordIntervalS && it.settings.recordMinDistanceM == s.recordMinDistanceM &&
                        it.settings.liveIntervalS == s.liveIntervalS && it.settings.forceRefresh == s.forceRefresh
                }?.settings ?: s
            }
        }
        callState.value = CallBehavior.entries.firstOrNull { it.name == p.getString("callBehavior", null) } ?: CallBehavior.PAUSE
        dataState.value = CallBehavior.entries.firstOrNull { it.name == p.getString("dataBehavior", null) } ?: CallBehavior.PASSIVE
        ocidKeyState.value = p.getString("openCellIdKey", "").orEmpty()
        suspectMinState.value = p.getInt("suspectMin", 1)
        autoArtefactsState.value = p.getBoolean("autoArtefacts", true)
        strictOsmState.value = p.getBoolean("strictOsm", true)
        dataSimOnlyState.value = p.getBoolean("dataSimOnly", false)
        excludedSimsState.value = p.getStringSet("excludedSims", emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()
    }

    fun update(transform: (ScanSettings) -> ScanSettings) {
        val next = transform(state.value)
        state.value = next
        prefs?.edit()
            ?.putInt("recordIntervalS", next.recordIntervalS)
            ?.putInt("recordMinDistanceM", next.recordMinDistanceM)
            ?.putInt("liveIntervalS", next.liveIntervalS)
            ?.putBoolean("forceRefresh", next.forceRefresh)
            ?.putInt("recordTargetM", next.recordTargetM)
            ?.putInt("recordMinIntervalS", next.recordMinIntervalS)
            ?.apply()
    }
}
