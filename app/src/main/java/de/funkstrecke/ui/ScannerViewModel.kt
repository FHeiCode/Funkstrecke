package de.funkstrecke.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.funkstrecke.data.AppDatabase
import de.funkstrecke.data.BaseStation
import de.funkstrecke.data.CoverageTile
import de.funkstrecke.data.EndcTile
import de.funkstrecke.data.OcidProgress
import de.funkstrecke.data.OpenCellId
import de.funkstrecke.data.OsmIndex
import de.funkstrecke.data.OsmMastEntity
import de.funkstrecke.data.OsmMasts
import de.funkstrecke.data.OsmProgress
import de.funkstrecke.data.TaKey
import de.funkstrecke.data.TrackingAreaMap
import de.funkstrecke.data.buildTrackingAreas
import de.funkstrecke.data.MeasurementEntity
import de.funkstrecke.data.NeighbourSplit
import de.funkstrecke.data.Recorder
import de.funkstrecke.data.StaleCleanup
import de.funkstrecke.data.buildStations
import de.funkstrecke.data.distanceM
import de.funkstrecke.locate.LocationEstimator
import de.funkstrecke.data.SignalLearning
import de.funkstrecke.data.Suspects
import de.funkstrecke.locate.SignalModelStore
import de.funkstrecke.locate.Terrain
import de.funkstrecke.radio.CellScanner
import de.funkstrecke.radio.EndcMonitor
import de.funkstrecke.radio.LiveScan
import de.funkstrecke.util.Busy
import de.funkstrecke.util.CallGuard
import de.funkstrecke.util.CsvExport
import de.funkstrecke.util.SettingsStore
import de.funkstrecke.util.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ScannerViewModel(app: Application) : AndroidViewModel(app) {

    private val db = AppDatabase.get(app)

    /** Oberfläche sichtbar (siehe [setVisible]) */
    private val visible = MutableStateFlow(false)

    fun setVisible(value: Boolean) {
        visible.value = value
    }
    private val dao = db.cellDao()
    private val osmDao = db.osmDao()

    /** OSM-Funkmasten im Zwischenspeicher */
    val osmMasts: StateFlow<List<OsmMastEntity>> = osmDao.observeMasts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val osmIndex: Flow<OsmIndex> = combine(
        osmDao.observeMasts(),
        osmDao.observeFreshTiles(System.currentTimeMillis() - OsmMasts.CACHE_DAYS * 24 * 3600 * 1000),
    ) { masts, tiles -> OsmIndex(masts, tiles.toSet()) }

    init {
        // Einmalig nach dem Update auf Datenbankversion 4: Schätzungen ohne die falschen TA-Werte neu rechnen.
        val prefs = app.getSharedPreferences("maintenance", android.content.Context.MODE_PRIVATE)
        if (!prefs.getBoolean(RECOMPUTE_TA_FIX, false)) {
            viewModelScope.launch {
                Recorder.recomputeAll(db)
                prefs.edit().putBoolean(RECOMPUTE_TA_FIX, true).apply()
            }
        }
        // Gelände: einmalig alle Schätzungen neu rechnen (fordert dabei die Kacheln an) …
        if (!prefs.getBoolean(RECOMPUTE_TERRAIN, false)) {
            viewModelScope.launch {
                Recorder.recomputeAll(db)
                prefs.edit().putBoolean(RECOMPUTE_TERRAIN, true).apply()
            }
        }
        // Signalmodell höchstens einmal am Tag neu lernen, sobald die Stationen geladen sind.
        viewModelScope.launch {
            delay(20_000)
            // Ohne getrennte Prüfergebnisse (Stand vor der Aufteilung) sofort neu lernen.
            val learnedAt = SignalModelStore.state.value.takeIf { it.taCheck != null }?.learned?.learnedAt ?: 0L
            // Einmalig alle Schätzungen neu rechnen, damit vorhandene Nachbarmessungen sofort mitzählen.
            if (!prefs.getBoolean(RECOMPUTE_ADOPTION, false)) {
                Recorder.recomputeAll(db)
                prefs.edit().putBoolean(RECOMPUTE_ADOPTION, true).apply()
            }
            // Einmalig eingefrorene Modemwerte (2.33.0) löschen; danach muss ohnehin neu gerechnet werden.
            if (!prefs.getBoolean(CLEANED_STALE, false)) {
                val removed = runCatching { StaleCleanup.run(db) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(0)
                if (removed > 0) prefs.edit().putBoolean(RECOMPUTE_ONE_PLACE, false).apply()
                prefs.edit().putBoolean(CLEANED_STALE, true).putInt(CLEANED_STALE_COUNT, removed).apply()
            }
            // Einmalig vermischte Nachbarzellen trennen; bei einem Fehler beim nächsten Start noch einmal.
            if (!prefs.getBoolean(SPLIT_NEIGHBOURS, false)) {
                try {
                    withContext(Dispatchers.Default) { NeighbourSplit.run(db) }
                    prefs.edit().putBoolean(RECOMPUTE_ONE_PLACE, false).putBoolean(SPLIT_NEIGHBOURS, true).apply()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("Maintenance", "Nachbarzellen nicht getrennt", e)
                }
            }
            // Einmalig neu rechnen, damit Schätzungen „von einem Ort“ als solche erkannt werden.
            if (!prefs.getBoolean(RECOMPUTE_ONE_PLACE, false)) {
                Recorder.recomputeAll(db)
                prefs.edit().putBoolean(RECOMPUTE_ONE_PLACE, true).apply()
            }
            if (System.currentTimeMillis() - learnedAt > 24 * 3600 * 1000L) learnSignalModel()
        }
        // … und jedes Mal, wenn neue Kacheln angekommen sind (gesammelt, höchstens alle paar Sekunden).
        viewModelScope.launch {
            Terrain.ready.collectLatest {
                delay(5_000)
                Recorder.recomputeAll(db)
            }
        }
    }

    private val _learning = MutableStateFlow(false)
    /** Das Signalmodell wird gerade gelernt und geprüft */
    val learning: StateFlow<Boolean> = _learning.asStateFlow()

    /**
     * Lernt das Signalmodell an den gut verorteten Stationen, prüft es an Stationen mit OSM-Mast und rechnet
     * alle Schätzungen neu, wenn sich dadurch das verwendete Modell ändert.
     */
    fun learnSignalModel() {
        if (_learning.value) return
        _learning.value = true
        viewModelScope.launch {
            try {
                val before = SignalModelStore.active
                // Im Hintergrund oder kurz nach dem Start ist die Liste noch leer: warten, statt aus nichts zu lernen.
                val all = stations.value.ifEmpty {
                    withTimeoutOrNull(30_000) { stations.first { it.isNotEmpty() } } ?: return@launch
                }
                withContext(Dispatchers.Default) {
                    val references = SignalLearning.references(all)
                    val model = SignalLearning.learn(db, references)
                    val checks = SignalLearning.check(db, all, references)
                    SignalModelStore.save(model, checks.ta, checks.bands)
                }
                if (SignalModelStore.active != before) Recorder.recomputeAll(db)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("Learning", "Signalmodell nicht gelernt", e)
            } finally {
                _learning.value = false
            }
        }
    }

    fun setLearnedModelEnabled(value: Boolean) {
        val before = SignalModelStore.active
        SignalModelStore.setEnabled(value)
        if (SignalModelStore.active != before) viewModelScope.launch { Recorder.recomputeAll(db) }
    }

    /** Messgruppen, die als verdächtig markiert sind */
    val suspectGroups: StateFlow<Set<String>> = db.suspectDao().observe().map { list -> list.map { it.groupKey }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun markSuspect(station: BaseStation) {
        viewModelScope.launch { Suspects.mark(db, station) }
    }

    fun unmarkSuspect(station: BaseStation) {
        viewModelScope.launch { Suspects.unmark(db, station) }
    }

    /** Stand einer markierten Station (neue Messungen, Scans in der Nähe), null wenn nicht markiert */
    suspend fun suspectStatus(station: BaseStation): Suspects.Status? =
        withContext(Dispatchers.IO) { Suspects.status(db, station.cells.map { it.groupKey }.distinct()) }

    /** Geländemodell ein- oder ausschalten; alle Schätzungen werden neu berechnet. */
    fun setTerrainEnabled(value: Boolean) {
        Terrain.setEnabled(value)
        viewModelScope.launch { Recorder.recomputeAll(db) }
    }

    fun clearTerrain() {
        Terrain.clear()
        viewModelScope.launch { Recorder.recomputeAll(db) }
    }

    /** Ergebnis des Vergleichs mit und ohne Gelände an Stationen mit OSM-Mast in der Nähe. */
    data class TerrainEffect(
        val running: Boolean,
        val stations: Int = 0,
        val medianWithoutM: Double? = null,
        val medianWithM: Double? = null,
        val improved: Int = 0,
        val worse: Int = 0,
    )

    private val _terrainEffect = MutableStateFlow<TerrainEffect?>(null)
    val terrainEffect: StateFlow<TerrainEffect?> = _terrainEffect.asStateFlow()

    /**
     * Wirkung des Geländemodells messen: Für jede Station mit einem OSM-Mast höchstens 500 m neben der
     * Schätzung wird ohne und mit Gelände gerechnet und jeweils der Abstand zu diesem Mast bestimmt.
     */
    fun measureTerrainEffect() {
        if (_terrainEffect.value?.running == true) return
        _terrainEffect.value = TerrainEffect(running = true)
        viewModelScope.launch {
            val pairs = withContext(Dispatchers.Default) {
                stations.value.filter { !it.inferred && it.estimate != null }.mapNotNull { s ->
                    val input = Recorder.measurementsForEstimate(db, s.key)
                    val measurements = input.measurements
                    val model = SignalModelStore.active
                    val without = LocationEstimator.estimate(s.rat, measurements, null, model, input.bandOf) ?: return@mapNotNull null
                    val mast = s.osmMast?.takeIf { _ -> s.osmIsolated }?.takeIf {
                        distanceM(without.latitude, without.longitude, it.latitude, it.longitude) <= 500.0
                    } ?: return@mapNotNull null
                    val with = LocationEstimator.estimate(s.rat, measurements, Terrain::elevation, model, input.bandOf) ?: return@mapNotNull null
                    if (!with.method.contains("Gelände")) return@mapNotNull null
                    distanceM(without.latitude, without.longitude, mast.latitude, mast.longitude) to
                        distanceM(with.latitude, with.longitude, mast.latitude, mast.longitude)
                }
            }
            fun median(v: List<Double>) = v.sorted().let { if (it.isEmpty()) null else if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }
            _terrainEffect.value = TerrainEffect(
                running = false,
                stations = pairs.size,
                medianWithoutM = median(pairs.map { it.first }),
                medianWithM = median(pairs.map { it.second }),
                improved = pairs.count { it.second < it.first - 10 },
                worse = pairs.count { it.second > it.first + 10 },
            )
        }
    }

    val stations: StateFlow<List<BaseStation>> = combine(
        combine(
            dao.observeCells().atMostEvery(2_000).cursorSafe(),
            dao.observeEstimates().atMostEvery(2_000).cursorSafe(),
            // Teuerste Abfrage (alle Messungen); nur für die Zuordnung über die PCI-Gruppe, darf etwas nachhinken.
            dao.observeCentroids().atMostEvery(15_000).cursorSafe(),
            dao.observeOcid().cursorSafe(),
            osmIndex,
        ) { cells, estimates, centroids, ocid, osm ->
            buildStations(cells, estimates, centroids, ocid, osm)
        },
        SettingsStore.strictOsm,
    ) { list, strict -> if (strict) list else list.map { it.copy(osmStrict = false) } }
        .conflate()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        // Mögliche Artefakte automatisch markieren; ausgeschaltet werden aktive automatische Markierungen entfernt.
        // Nur solange die App sichtbar ist: Sonst hielte dieses Sammeln [stations] dauerhaft aktiv, und im
        // Hintergrund würden bei jeder Messung alle Stationen neu aufgebaut.
        viewModelScope.launch {
            visible.collectLatest { on ->
                if (!on) return@collectLatest
                delay(10_000)
                combine(stations, SettingsStore.autoArtefacts) { list, auto -> list to auto }
                    .conflate()
                    .collect { (list, auto) ->
                        withContext(Dispatchers.IO) {
                            if (!auto) {
                                db.suspectDao().deleteActiveAuto()
                            } else if (list.isNotEmpty()) {
                                Suspects.syncArtefacts(db, list)
                            }
                        }
                        delay(10_000)
                    }
            }
        }
    }

    // Nur die Anzahl abfragen, nicht die ganze Tabelle laden.
    val cellCount: StateFlow<Int> = dao.observeCellCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Abdeckungsfelder aller Betreiber; wird nur berechnet, solange die Karte sie anzeigt. */
    val coverage: StateFlow<List<CoverageTile>> = dao.observeCoverage()
        .conflate()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 5G-NSA-Felder aller Betreiber; nur berechnet, solange die Karte sie anzeigt. */
    val endcCoverage: StateFlow<List<EndcTile>> = dao.observeEndcCoverage()
        .conflate()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _trackingAreas = MutableStateFlow<Map<TaKey, TrackingAreaMap>>(emptyMap())
    val trackingAreas: StateFlow<Map<TaKey, TrackingAreaMap>> = _trackingAreas.asStateFlow()
    private var taJob: kotlinx.coroutines.Job? = null
    private var taLoadedAt = 0L

    /** Tracking-Area-Karte neu berechnen; während der Aufzeichnung höchstens alle 20 s. */
    fun loadTrackingAreas(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (taJob?.isActive == true) return
        if (!force && now - taLoadedAt < 20_000) return
        taLoadedAt = now
        taJob = viewModelScope.launch {
            val points = dao.servingTaPoints()
            _trackingAreas.value = withContext(Dispatchers.Default) { buildTrackingAreas(points) }
        }
    }

    val measurementCount: StateFlow<Int> = dao.observeMeasurementCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val _live = MutableStateFlow(LiveScan())
    val live: StateFlow<LiveScan> = _live.asStateFlow()

    /** Ein Live-Scan; die gehörten Zellen landen ohne Position in der Datenbank. */
    private val _liveBusy = MutableStateFlow(Busy.NONE)
    val liveBusy: StateFlow<Busy> = _liveBusy.asStateFlow()

    suspend fun refreshLive(forceRefresh: Boolean) {
        val app = getApplication<Application>()
        val now = System.currentTimeMillis()
        // Während eines Telefonats nach Einstellung pausieren oder nur mitlesen.
        val decision = CallGuard.decide(app, forceRefresh, _live.value.at ?: 0L, now)
        _liveBusy.value = decision.busy
        val force = decision.forceRefresh ?: return
        val cells = CellScanner.scan(app, force)
        val endc = EndcMonitor.snapshot(app, cells)
        _live.value = LiveScan(cells, now, endc)
        Recorder.record(db, cells, null, now, endc)
    }

    fun measurementsFor(groupKeys: List<String>): Flow<List<MeasurementEntity>> =
        if (groupKeys.size == 1) {
            dao.observeMeasurementsForGroup(groupKeys[0], 400)
        } else {
            dao.observeMeasurementsForGroups(groupKeys, 600)
        }

    fun recompute(station: BaseStation) {
        viewModelScope.launch {
            // Vermutete Stationen haben keinen eigenen Datensatz: ihre Zellen einzeln neu berechnen.
            val keys = if (station.inferred) station.cells.map { it.groupKey }.distinct() else listOf(station.key)
            keys.forEach { Recorder.updateEstimate(db, it, station.rat) }
        }
    }

    private val _ocidProgress = MutableStateFlow<OcidProgress?>(null)
    /** Stand des OpenCelliD-Abgleichs; null = noch keiner gelaufen */
    val ocidProgress: StateFlow<OcidProgress?> = _ocidProgress.asStateFlow()
    private var ocidJob: kotlinx.coroutines.Job? = null

    /**
     * Gleicht Zellen mit OpenCelliD ab: alle Stationen oder nur [station].
     * Bei einer einzelnen Station wird immer neu abgefragt, sonst nur Fehlendes und Veraltetes.
     */
    fun compareWithOpenCellId(station: BaseStation? = null) {
        val key = SettingsStore.openCellIdKey.value
        if (key.isBlank() || ocidJob?.isActive == true) return
        ocidJob = viewModelScope.launch {
            val cells = station?.cells ?: dao.allCells()
            OpenCellId.compare(db, key, cells, force = station != null) { _ocidProgress.value = it }
        }
    }

    private val _osmProgress = MutableStateFlow<OsmProgress?>(null)
    /** Stand des Ladens von OSM-Masten; null = noch nichts geladen */
    val osmProgress: StateFlow<OsmProgress?> = _osmProgress.asStateFlow()
    private var osmJob: kotlinx.coroutines.Job? = null
    private var osmPending: List<String>? = null

    private fun loadOsm(tiles: List<String>) {
        if (tiles.isEmpty()) return
        if (osmJob?.isActive == true) {
            osmPending = tiles
            return
        }
        osmJob = viewModelScope.launch {
            var next: List<String>? = tiles
            while (next != null) {
                osmPending = null
                OsmMasts.ensure(db, next) { _osmProgress.value = it }
                next = osmPending
            }
        }
    }

    /** OSM-Masten für einen Kartenausschnitt laden (nur bei ausreichend kleinem Ausschnitt). */
    fun loadOsmView(south: Double, west: Double, north: Double, east: Double) {
        val tiles = OsmMasts.tilesFor(south, west, north, east)
        if (tiles.size <= OsmMasts.MAX_VIEW_TILES) loadOsm(OsmMasts.sortedByDistance(tiles, (south + north) / 2, (west + east) / 2))
    }

    /** OSM-Masten im Umkreis einer Station laden. */
    fun loadOsmAround(lat: Double, lon: Double) = loadOsm(OsmMasts.tilesAround(lat, lon, OsmMasts.SEARCH_M))

    /** OSM-Masten rund um alle verorteten Stationen laden. */
    fun loadOsmForAllStations() {
        val tiles = stations.value.mapNotNull { it.estimate }
            .flatMap { OsmMasts.tilesAround(it.latitude, it.longitude, OsmMasts.SEARCH_M) }
            .distinct()
        loadOsm(tiles)
    }

    fun cancelOpenCellId() {
        ocidJob?.cancel()
        _ocidProgress.value = _ocidProgress.value?.copy(running = false, stopReason = tr("Abgebrochen", "Cancelled"))
    }

    fun clearAll() {
        viewModelScope.launch {
            dao.clearMeasurements()
            dao.clearEstimates()
            dao.clearOcid()
            dao.clearCells()
            Recorder.reset()
        }
    }

    fun exportCells() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                val csv = withContext(Dispatchers.IO) {
                    val cells = dao.allCells()
                    val estimates = dao.allEstimatesOnce()
                    // Bewertung je Zelle aus den Stationen (inkl. OpenCelliD-Abgleich)
                    val osm = OsmIndex(
                        osmDao.allMasts(),
                        osmDao.freshTiles(System.currentTimeMillis() - OsmMasts.CACHE_DAYS * 24 * 3600 * 1000).toSet(),
                    )
                    val assessments = buildStations(cells, estimates, emptyList(), dao.allOcid(), osm)
                        .flatMap { s -> s.cells.map { c -> c.id to de.funkstrecke.data.assessCell(s, c) } }
                        .toMap()
                    CsvExport.cellsCsv(cells, estimates, assessments)
                }
                CsvExport.share(app, tr("zellen", "cells"), csv)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                exportFailed(app, e)
            }
        }
    }

    private fun exportFailed(app: Application, e: Throwable) {
        android.util.Log.e("Export", "CSV-Export fehlgeschlagen", e)
        android.widget.Toast.makeText(
            app,
            tr("Export fehlgeschlagen: ", "Export failed: ") + (e.message ?: e.javaClass.simpleName),
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    fun exportMeasurements() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                // Seitenweise in die Datei schreiben: große Protokolle passen nicht am Stück in den Speicher.
                val name = tr("messprotokoll", "measurements")
                val file = withContext(Dispatchers.IO) {
                    val byKey = dao.allCells().associateBy { it.id }
                    val out = CsvExport.newFile(app, name)
                    out.bufferedWriter().use { w ->
                        var after = 0L
                        var first = true
                        while (true) {
                            val page = dao.measurementsAfter(after, 5_000)
                            if (page.isEmpty() && !first) break
                            w.write(CsvExport.measurementsCsv(page, byKey, withHeader = first))
                            first = false
                            if (page.isEmpty()) break
                            after = page.last().id
                        }
                    }
                    out
                }
                CsvExport.share(app, name, file)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                exportFailed(app, e)
            }
        }
    }

    private companion object {
        const val RECOMPUTE_TA_FIX = "recomputed_after_ta_fix"
        const val RECOMPUTE_TERRAIN = "recomputed_with_terrain"
        const val RECOMPUTE_ADOPTION = "recomputed_with_neighbour_adoption"
        const val RECOMPUTE_ONE_PLACE = "recomputed_with_one_place_spread"
        const val SPLIT_NEIGHBOURS = "split_neighbours"
        const val CLEANED_STALE = "cleaned_stale_modem_values"
        const val CLEANED_STALE_COUNT = "cleaned_stale_modem_values_count"
    }
}

/**
 * Sicherheitsnetz für große Listen aus der Datenbank: Scheitert das Lesen an einem Fehler des
 * CursorWindow (Tabelle wurde während des Lesens geändert), kurz warten und neu lesen statt abzustürzen.
 */
private fun <T> kotlinx.coroutines.flow.Flow<T>.cursorSafe(): kotlinx.coroutines.flow.Flow<T> = retry(5) { e ->
    val retry = e is IllegalStateException && e.message?.contains("CursorWindow") == true
    if (retry) kotlinx.coroutines.delay(500)
    retry
}

/**
 * Höchstens alle [ms] ein neuer Stand; der erste kommt sofort. Room fasst Änderungen während der Pause zusammen und
 * fragt danach einmal frisch ab, es geht also nichts verloren.
 */
private fun <T> Flow<T>.atMostEvery(ms: Long): Flow<T> = transform {
    emit(it)
    delay(ms)
}
