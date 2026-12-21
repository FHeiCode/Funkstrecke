package de.funkstrecke

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.SettingsInputAntenna
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import de.funkstrecke.radio.EndcMonitor
import de.funkstrecke.service.Geofencer
import de.funkstrecke.service.ScanService
import de.funkstrecke.ui.HomeBaseScreen
import de.funkstrecke.ui.LiveScreen
import de.funkstrecke.ui.MapScreen
import de.funkstrecke.ui.ScannerViewModel
import de.funkstrecke.ui.SettingsScreen
import de.funkstrecke.ui.StationDetailScreen
import de.funkstrecke.ui.StationsScreen
import de.funkstrecke.ui.theme.FunkTheme
import de.funkstrecke.util.HomeStore
import de.funkstrecke.util.Lang
import de.funkstrecke.util.PauseStore
import de.funkstrecke.util.SettingsStore
import de.funkstrecke.util.tr

private data class Tab(val route: String, private val de: String, private val en: String, val icon: ImageVector) {
    val label: String get() = tr(de, en)
}

private val tabs = listOf(
    Tab("live", "Live", "Live", Icons.Filled.SettingsInputAntenna),
    Tab("stations", "Stationen", "Stations", Icons.AutoMirrored.Filled.List),
    Tab("map", "Karte", "Map", Icons.Filled.Map),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        de.funkstrecke.util.CrashLog.install(this)
        SettingsStore.init(this)
        de.funkstrecke.radio.Operators.init(this)
        Lang.init(this)
        HomeStore.init(this)
        PauseStore.init(this)
        EndcMonitor.start(this)
        // Heimatbasis neu anmelden (geht z. B. verloren, wenn der Standort zwischendurch aus war).
        Geofencer.sync(this)
        handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            FunkTheme {
                val nav = rememberNavController()
                val vm: ScannerViewModel = viewModel()
                androidx.lifecycle.compose.LifecycleStartEffect(vm) {
                    vm.setVisible(true)
                    onStopOrDispose { vm.setVisible(false) }
                }
                val backStack by nav.currentBackStackEntryAsState()
                val route = backStack?.destination?.route
                val showTabs = tabs.any { it.route == route }

                fun openStation(key: String) = nav.navigate("station/${Uri.encode(key)}")

                CrashReportDialog()

                Scaffold(
                    bottomBar = {
                        if (showTabs) {
                            NavigationBar {
                                tabs.forEach { tab ->
                                    NavigationBarItem(
                                        selected = route == tab.route,
                                        onClick = {
                                            nav.navigate(tab.route) {
                                                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                                launchSingleTop = true
                                                restoreState = true
                                            }
                                        },
                                        icon = { Icon(tab.icon, contentDescription = null) },
                                        label = { Text(tab.label) },
                                    )
                                }
                            }
                        }
                    },
                ) { padding ->
                    NavHost(
                        navController = nav,
                        startDestination = "live",
                        modifier = Modifier.padding(bottom = padding.calculateBottomPadding()),
                    ) {
                        composable("live") { LiveScreen(vm, onSettings = { nav.navigate("settings") }, onOpen = ::openStation) }
                        composable("settings") {
                            SettingsScreen(vm, onBack = { nav.popBackStack() }, onHomeBase = { nav.navigate("home") })
                        }
                        composable("home") { HomeBaseScreen(onBack = { nav.popBackStack() }) }
                        composable("stations") { StationsScreen(vm, onOpen = ::openStation) }
                        composable("map") { MapScreen(vm, onOpen = ::openStation) }
                        composable(
                            "station/{key}",
                            arguments = listOf(navArgument("key") { type = NavType.StringType }),
                        ) { entry ->
                            StationDetailScreen(
                                vm = vm,
                                stationKey = entry.arguments?.getString("key") ?: "",
                                onBack = { nav.popBackStack() },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Tippen auf den Hinweis „Heimatbasis verlassen“ startet die Aufzeichnung aus dem Vordergrund. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_START_RECORDING) {
            runCatching { ScanService.start(this, auto = true) }
        }
    }

    companion object {
        const val ACTION_START_RECORDING = "de.funkstrecke.START_RECORDING"
    }
}

/** Zeigt nach einem Absturz einmal den Bericht, zum Teilen mit der Entwicklung. */
@androidx.compose.runtime.Composable
private fun CrashReportDialog() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var report by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { de.funkstrecke.util.CrashLog.pending(context) }
    }
    val text = report ?: return
    fun close() {
        de.funkstrecke.util.CrashLog.markShown(context)
        report = null
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { close() },
        title = { Text(de.funkstrecke.util.tr("Funkstrecke wurde beendet", "Funkstrecke was closed")) },
        text = {
            androidx.compose.foundation.layout.Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()),
            ) {
                Text(
                    de.funkstrecke.util.tr(
                        "Beim letzten Mal ist die App abgestürzt oder wurde von Android beendet. Bitte teile den Bericht, damit die Ursache gefunden werden kann.",
                        "Last time the app crashed or was closed by Android. Please share the report so the cause can be found.",
                    ),
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
                Text(text.take(4_000), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "Funkstrecke Absturzbericht")
                    putExtra(android.content.Intent.EXTRA_TEXT, text)
                }
                runCatching { context.startActivity(android.content.Intent.createChooser(send, null)) }
                close()
            }) { Text(de.funkstrecke.util.tr("Teilen", "Share")) }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = { close() }) { Text(de.funkstrecke.util.tr("Schließen", "Close")) }
        },
    )
}
