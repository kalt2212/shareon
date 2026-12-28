package app.shareon.ui

import app.shareon.core.L
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineScreen(vm: AppViewModel) {
    val files by vm.offline.collectAsState()
    LaunchedEffect(Unit) { vm.refreshOffline() }
    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
            title = { Text(L.t("Sin conexión", "Offline")) },
        )
    }) { pad ->
        if (files.isEmpty()) Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), contentAlignment = Alignment.Center) {
            Text(L.t("No hay archivos guardados. Mantén pulsado un archivo y elige «Guardar sin conexión».", "No saved files. Long-press a file and choose \"Save offline\"."))
        } else LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            items(files, key = { it.file.path }) { f ->
                ListItem(
                    modifier = Modifier.clickable { vm.openOffline(f) },
                    leadingContent = { Icon(iconFor(f.file.name, false), contentDescription = null) },
                    headlineContent = { Text(f.file.name) },
                    supportingContent = { Text("${f.connName} · /${f.remotePath} · ${Fmt.size(f.file.length())}") },
                    trailingContent = { IconButton(onClick = { vm.deleteOffline(f) }) { Icon(Icons.Outlined.Delete, contentDescription = L.t("Borrar copia local de ${f.file.name}", "Delete local copy of ${f.file.name}")) } },
                )
            }
        }
    }
}
