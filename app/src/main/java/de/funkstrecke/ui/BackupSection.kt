package de.funkstrecke.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import de.funkstrecke.data.Backup
import de.funkstrecke.service.ScanService
import de.funkstrecke.util.formatDateTime
import de.funkstrecke.util.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Einstellungen → Sicherung: alle Messdaten in eine Datei sichern und daraus wiederherstellen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var found by remember { mutableStateOf<Backup.Content?>(null) }

    fun run(block: suspend () -> Unit) {
        busy = true
        message = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("Backup", "Sicherung", e)
                message = tr("Fehlgeschlagen: ", "Failed: ") + (e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri != null) run {
            Backup.write(context, uri)
            message = tr("Sicherung gespeichert.", "Backup saved.")
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) run { found = Backup.prepare(context, uri) }
    }

    Text(
        tr(
            "Sichert alle Zellen, Messungen und Stationen in eine Datei, zum Beispiel für ein neues Handy. " +
                "Einstellungen sind nicht enthalten. Die Datei enthält, wo du wann gemessen hast.",
            "Saves all cells, measurements and stations to a file, for example for a new phone. " +
                "Settings are not included. The file contains where and when you measured.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (!Backup.supported) {
        Text(tr("Sichern braucht Android 11 oder neuer.", "Creating a backup needs Android 11 or later."), style = MaterialTheme.typography.bodySmall)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { create.launch(tr("funkstrecke-sicherung", "funkstrecke-backup") + "_${LocalDate.now()}.zip") },
            enabled = !busy && Backup.supported,
        ) { Text(tr("Sichern", "Back up")) }
        OutlinedButton(onClick = { open.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !busy) {
            Text(tr("Wiederherstellen", "Restore"))
        }
    }
    if (busy) Text(tr("Bitte warten …", "Please wait …"), style = MaterialTheme.typography.bodyMedium)
    message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

    found?.let { c ->
        fun cancel() {
            found = null
            Backup.discard(context)
        }
        val last = c.lastMeasurementAt?.let { tr(", letzte vom ", ", latest from ") + formatDateTime(it) }.orEmpty()
        AlertDialog(
            onDismissRequest = { cancel() },
            title = { Text(tr("Sicherung wiederherstellen?", "Restore backup?")) },
            text = {
                Text(
                    tr(
                        "Die Sicherung enthält ${c.cells} Zellen und ${c.measurements} Messungen$last.\n\n" +
                            "Alle jetzigen Messdaten auf diesem Handy werden ersetzt. Das lässt sich nicht rückgängig machen. " +
                            "Sichere sie vorher, wenn du sie behalten willst. Eine laufende Aufzeichnung wird beendet, und die App startet neu.",
                        "The backup contains ${c.cells} cells and ${c.measurements} measurements$last.\n\n" +
                            "All current measurement data on this phone will be replaced. This cannot be undone. " +
                            "Back it up first if you want to keep it. A running recording is stopped and the app restarts.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    found = null
                    run {
                        ScanService.stop(context)
                        Backup.commitAndRestart(context)
                    }
                }) { Text(tr("Ersetzen", "Replace")) }
            },
            dismissButton = { TextButton(onClick = { cancel() }) { Text(tr("Abbrechen", "Cancel")) } },
        )
    }
}
