package app.shareon.ui

import app.shareon.core.L
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.shareon.core.SyncMode

/** Set up a sync between the folder being browsed and a folder on the device. */
@Composable
fun SyncSetupDialog(vm: AppViewModel, folder: String, allowDown: Boolean, allowUp: Boolean, onDismiss: () -> Unit) {
    val modes = SyncMode.entries.filter { (it == SyncMode.UPLOAD || allowDown) && (it == SyncMode.DOWNLOAD || allowUp) }
    var mode by remember { mutableStateOf(modes.firstOrNull()) }
    var periodic by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val m = mode
        if (uri != null && m != null) { onDismiss(); vm.addSync(uri, m, periodic) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L.t("Sincronizar «$folder»", "Sync \"$folder\"")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (modes.isEmpty()) Text(L.t("Tu empresa no permite sincronizar esta carpeta.", "Your organization doesn't allow syncing this folder."))
                modes.forEach { m ->
                    Row(Modifier.fillMaxWidth().clickable { mode = m }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = mode == m, onClick = { mode = m }); Text(m.label)
                    }
                }
                Row(Modifier.fillMaxWidth().clickable { periodic = !periodic }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(periodic, { periodic = it })
                    Text(L.t("Repetir cada 6 horas si la red no tiene límite de datos y la batería no está baja", "Repeat every 6 hours if the network is unmetered and the battery is not low"))
                }
                Text(
                    L.t("Se copian archivos nuevos o cambiados y nunca se borra nada. Si las dos copias han cambiado o difieren sin una referencia previa, se conservan ambas y se indica el conflicto.",
                        "New or changed files are copied and nothing is deleted. If both copies changed or they differ without a previous baseline, both are kept and the conflict is reported."),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(enabled = mode != null, onClick = { pick.launch(null) }) { Text(L.t("Elegir carpeta del dispositivo", "Choose device folder")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.t("Cancelar", "Cancel")) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncsScreen(vm: AppViewModel) {
    val jobs by vm.syncJobs.collectAsState()
    val conns by vm.connections.collectAsState()
    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
            title = { Text(L.t("Sincronizaciones", "Syncs")) },
        )
    }) { pad ->
        if (jobs.isEmpty()) Text(
            L.t("No hay carpetas sincronizadas. Abre una carpeta del servidor y pulsa el botón de sincronizar.", "No synced folders. Open a server folder and tap the sync button."),
            Modifier.fillMaxSize().padding(pad).padding(32.dp), textAlign = TextAlign.Center,
        )
        else LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            items(jobs, key = { it.id }) { j ->
                val conn = conns.firstOrNull { it.conn.id == j.connId }?.conn
                ListItem(
                    headlineContent = { Text("${conn?.name ?: "?"}: /${j.remotePath} ⇄ ${j.localName}") },
                    supportingContent = {
                        Text(listOfNotNull(
                            j.mode.label, if (j.periodic) L.t("cada 6 h", "every 6 h") else null,
                            if (j.lastRun > 0) L.t("última: ${Fmt.date(j.lastRun)} · ${j.lastSummary}", "last: ${Fmt.date(j.lastRun)} · ${j.lastSummary}") else L.t("sin ejecutar", "never run"),
                        ).joinToString(" · "))
                    },
                    trailingContent = {
                        Row {
                            IconButton(onClick = { vm.runSync(j) }, enabled = conn != null) { Icon(Icons.Outlined.Sync, contentDescription = L.t("Sincronizar ahora", "Sync now")) }
                            IconButton(onClick = { vm.deleteSync(j.id) }) { Icon(Icons.Outlined.Delete, contentDescription = L.t("Eliminar", "Delete")) }
                        }
                    },
                )
            }
        }
    }
}
