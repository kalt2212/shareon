package app.shareon.ui

import app.shareon.core.L
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.OfflinePin
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.shareon.core.ErrorKind
import app.shareon.core.SmbErrors
import app.shareon.core.Paths
import app.shareon.core.RemoteEntry
import app.shareon.core.SortOrder

private sealed interface BrowserDialog {
    data object NewFolder : BrowserDialog
    data class Rename(val e: RemoteEntry) : BrowserDialog
    data class Delete(val e: RemoteEntry) : BrowserDialog
    data class DeleteAll(val entries: List<RemoteEntry>) : BrowserDialog
    data class Info(val e: RemoteEntry) : BrowserDialog
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BrowserScreen(vm: AppViewModel, screen: Screen.Browser) {
    val st by vm.browser.collectAsState()
    val managed by vm.managed.collectAsState()
    val favs by vm.favorites.collectAsState()
    val transfer by vm.transfer.collectAsState()
    val conn = vm.connection(screen.connId) ?: return
    val p = managed.policy
    val canWrite = !conn.readOnly

    var searching by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var favMenu by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<RemoteEntry?>(null) }
    var dialog by remember { mutableStateOf<BrowserDialog?>(null) }
    var syncSetup by remember { mutableStateOf(false) }
    // ADR-58: null means «All». Keyed on the screen, so opening another folder resets it.
    var typeFilter by rememberSaveable(screen.connId, screen.path) { mutableStateOf<FileType?>(null) }
    val shown = st.visible.filter { typeFilter == null || it.isDirectory || fileTypeOf(it.name) == typeFilter }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) vm.upload(uris) }
    val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris -> if (uris.isNotEmpty()) vm.upload(uris) }

    val folderName = Paths.name(st.path).ifEmpty { conn.name }
    val selection = st.selection
    val selecting = selection.isNotEmpty()
    val showFab = canWrite && (p.allowUpload || p.allowCreateFolder) && !selecting

    // ADR-113: in landscape the three-button bar takes one side of the screen. TopAppBar already avoids it; Scaffold
    // (Material 3 1.3) does not do it for the floating button or for the rest of the header.
    val clearOfSideBars = Modifier.windowInsetsPadding(ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal))

    Scaffold(
        topBar = {
            Column {
                if (selecting) SelectionBar(
                    selection, canDownload = p.allowExport, canDelete = canWrite && p.allowDelete,
                    onClose = vm::clearSelection, onSelectAll = { vm.select(shown.filter { it.typeProblem == null }) },
                    onDownload = { vm.downloadAll(selection) }, onDelete = { dialog = BrowserDialog.DeleteAll(selection) },
                ) else TopAppBar(
                    navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
                    title = {
                        if (searching) {
                            OutlinedTextField(
                                value = st.query, onValueChange = vm::setQuery, singleLine = true,
                                placeholder = { Text(L.t("Buscar en esta carpeta", "Search this folder")) }, modifier = Modifier.fillMaxWidth(),
                            )
                        } else Column {
                            Text(folderName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOf(conn.share, st.path).filter { it.isNotEmpty() }.joinToString("/", prefix = "/"), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                        }
                    },
                    actions = {
                        IconButton(onClick = { searching = !searching; if (!searching) vm.setQuery("") }) {
                            Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, contentDescription = if (searching) L.t("Cerrar búsqueda", "Close search") else L.t("Buscar", "Search"))
                        }
                        Box {
                            IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = L.t("Ordenar", "Sort")) }
                            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                                listOf(SortOrder.NAME to L.t("Nombre", "Name"), SortOrder.DATE to L.t("Fecha", "Date"), SortOrder.SIZE to L.t("Tamaño", "Size")).forEach { (o, l) ->
                                    val mark = if (st.sort == o) (if (st.descending) " ↓" else " ↑") else ""
                                    DropdownMenuItem(text = { Text(l + mark) }, onClick = { vm.setSort(o); sortMenu = false })
                                }
                                HorizontalDivider()
                                Text(L.t("Tipo", "Type"), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                (listOf<FileType?>(null) + FileType.entries).forEach { t ->
                                    DropdownMenuItem(text = { Text(t.label() + if (typeFilter == t) " ✓" else "") }, onClick = { typeFilter = t; sortMenu = false })
                                }
                            }
                        }
                        Box {
                            // Two icons plus this menu keep the folder name readable on small phones.
                            IconButton(onClick = { favMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = L.t("Más opciones", "More options")) }
                            DropdownMenu(expanded = favMenu, onDismissRequest = { favMenu = false }) {
                                DropdownMenuItem(
                                    leadingIcon = { Icon(Icons.Outlined.Sync, null) },
                                    text = { Text(L.t("Sincronizar esta carpeta", "Sync this folder")) },
                                    onClick = { favMenu = false; syncSetup = true },
                                )
                                HorizontalDivider()
                                Text(L.t("Favoritos", "Favorites"), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                val list = vm.favoritesOf(favs, conn.id)
                                if (list.isEmpty()) DropdownMenuItem(text = { Text(L.t("Sin favoritos", "No favorites")) }, onClick = { favMenu = false }, enabled = false)
                                DropdownMenuItem(text = { Text(L.t("Inicio: /${conn.path}", "Home: /${conn.path}")) }, onClick = { favMenu = false; vm.goToPath(conn.path) })
                                list.forEach { path ->
                                    DropdownMenuItem(text = { Text("/$path") }, onClick = {
                                        favMenu = false
                                        // Favourite folders open; favourite files open their folder.
                                        val isDir = st.entries.firstOrNull { it.path == path }?.isDirectory ?: true
                                        vm.goToPath(if (isDir) path else Paths.parent(path))
                                    })
                                }
                            }
                        }
                    },
                )
                typeFilter?.let { t ->
                    InputChip(
                        selected = true, onClick = { typeFilter = null },
                        label = { Text(L.t("Tipo: ", "Type: ") + t.label()) },
                        trailingIcon = { Icon(Icons.Filled.Close, contentDescription = L.t("Quitar filtro", "Clear filter")) },
                        modifier = clearOfSideBars.padding(horizontal = 16.dp),
                    )
                }
                st.error?.takeIf { it.kind == ErrorKind.FTP_LIST_INCOMPLETE }?.let { warning ->
                    Text(warning.userMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                        modifier = clearOfSideBars.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                transfer?.let { t ->
                    Column(clearOfSideBars.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(t.label + (if (t.done > 0 || t.total > 0) " · ${Fmt.size(t.done)}" else "") +
                            (if (t.total > 0) L.t(" de ${Fmt.size(t.total)}", " of ${Fmt.size(t.total)}") else ""), style = MaterialTheme.typography.bodySmall)
                        t.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        t.cancel?.let { cancel -> TextButton(onClick = cancel) { Text(t.cancelLabel ?: L.t("Cancelar", "Cancel")) } }
                        if (t.total > 0) LinearProgressIndicator(progress = { (t.done.toFloat() / t.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        },
        floatingActionButton = {
            if (showFab) Box(clearOfSideBars) {
                FloatingActionButton(onClick = { addMenu = true }) { Icon(Icons.Filled.Add, contentDescription = L.t("Añadir", "Add")) }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    if (p.allowUpload) {
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Outlined.UploadFile, null) }, text = { Text(L.t("Subir archivo", "Upload file")) },
                            onClick = { addMenu = false; pickFiles.launch(arrayOf("*/*")) })
                        DropdownMenuItem(leadingIcon = { Icon(Icons.Outlined.Photo, null) }, text = { Text(L.t("Subir foto o vídeo", "Upload photo or video")) },
                            onClick = { addMenu = false; pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) })
                    }
                    if (p.allowCreateFolder) DropdownMenuItem(leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) }, text = { Text(L.t("Nueva carpeta", "New folder")) },
                        onClick = { addMenu = false; dialog = BrowserDialog.NewFolder })
                }
            }
        },
    ) { pad ->
        val direction = LocalLayoutDirection.current
        // The bottom inset goes inside the list, so rows still scroll behind a bar at the bottom.
        val listArea = Modifier.fillMaxSize().padding(start = pad.calculateStartPadding(direction), top = pad.calculateTopPadding(), end = pad.calculateEndPadding(direction))
        PullToRefreshBox(isRefreshing = st.loading, onRefresh = { vm.refresh() }, modifier = listArea) {
            val err = st.error
            when {
                err?.kind == ErrorKind.FTP_LIST_INCOMPLETE && st.entries.isEmpty() -> Unit
                err != null && st.entries.isEmpty() -> ErrorState(err.withSupport(p.supportMessage), onRetry = vm::refresh, onDiag = { vm.runDiagnostics(conn); vm.push(Screen.Diagnostics) })
                !st.loading && shown.isEmpty() -> EmptyFolder(st.query.isNotBlank(), typeFilter, onClear = { typeFilter = null })
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp + pad.calculateBottomPadding())) {
                    items(shown, key = { it.path }) { e ->
                        if (e.typeProblem != null) {
                            ListItem(
                                headlineContent = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(SmbErrors.message(requireNotNull(e.typeProblem))) },
                            )
                            return@items
                        }
                        val fav = vm.isFavorite(favs, conn.id, e.path)
                        val marked = selecting && e.path in st.selected
                        ListItem(
                            // In selection mode the row is a checkbox for TalkBack, which then says whether it is marked.
                            modifier = Modifier.combinedClickable(
                                role = if (selecting) Role.Checkbox else null,
                                onClick = { if (selecting) vm.toggleSelected(e) else if (e.isDirectory) vm.openFolder(e) else vm.openFile(e) },
                                onLongClick = { vm.toggleSelected(e) },
                                onLongClickLabel = L.t("Seleccionar", "Select"),
                            ).semantics { if (selecting) toggleableState = ToggleableState(marked) },
                            colors = if (marked) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else ListItemDefaults.colors(),
                            leadingContent = { Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (selecting) Checkbox(checked = marked, onCheckedChange = null)
                                Icon(iconFor(e.name, e.isDirectory), contentDescription = if (e.isDirectory) L.t("Carpeta", "Folder") else L.t("Archivo", "File"), tint = if (e.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            } },
                            headlineContent = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(listOfNotNull(if (e.isDirectory) null else Fmt.size(e.size), Fmt.date(e.modifiedMillis).ifEmpty { null }).joinToString(" · ")) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (!e.isDirectory && vm.isOffline(conn.id, e.path)) Icon(Icons.Outlined.OfflinePin, contentDescription = L.t("Disponible sin conexión", "Available offline"), modifier = Modifier.size(18.dp))
                                    if (fav) Icon(Icons.Filled.Star, contentDescription = L.t("Favorito", "Favorite"), tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(18.dp))
                                    IconButton(onClick = { sheet = e }) {
                                        Icon(Icons.Filled.MoreVert, contentDescription = L.t("Acciones de «${e.name}»", "Actions for \"${e.name}\""))
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    sheet?.let { e ->
        // Fully open: on small phones a half-open sheet hides Download/Rename/Delete.
        ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Text(e.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            HorizontalDivider()
            val close = { sheet = null }
            if (!e.isDirectory) SheetAction(Icons.Outlined.Visibility, L.t("Ver", "View")) { close(); vm.openFile(e) }
            SheetAction(Icons.Outlined.Info, L.t("Información", "Info")) { close(); dialog = BrowserDialog.Info(e) }
            val fav = vm.isFavorite(favs, conn.id, e.path)
            SheetAction(if (fav) Icons.Filled.Star else Icons.Outlined.StarBorder, if (fav) L.t("Quitar de favoritos", "Remove from favorites") else L.t("Añadir a favoritos", "Add to favorites")) { close(); vm.toggleFavorite(conn.id, e.path) }
            if (!e.isDirectory) SheetAction(Icons.Outlined.OfflinePin, L.t("Guardar sin conexión", "Save offline")) { close(); vm.saveOffline(e) }
            if (!e.isDirectory && p.allowExport) SheetAction(Icons.Outlined.Download, L.t("Descargar en el dispositivo", "Download to device")) { close(); vm.downloadTo(e) }
            if (!e.isDirectory && p.allowExport) SheetAction(Icons.Outlined.Share, L.t("Compartir / abrir en otra app", "Share / open in another app")) { close(); vm.share(e) }
            if (canWrite && p.allowRename) SheetAction(Icons.Outlined.DriveFileRenameOutline, L.t("Renombrar", "Rename")) { close(); dialog = BrowserDialog.Rename(e) }
            if (canWrite && p.allowDelete) SheetAction(Icons.Outlined.Delete, L.t("Eliminar", "Delete")) { close(); dialog = BrowserDialog.Delete(e) }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (syncSetup) SyncSetupDialog(vm, folderName, allowDown = p.allowExport, allowUp = canWrite && p.allowUpload) { syncSetup = false }

    when (val d = dialog) {
        BrowserDialog.NewFolder -> NameDialog(L.t("Nueva carpeta", "New folder"), "", L.t("Crear", "Create"), onDismiss = { dialog = null }) { vm.mkdir(it); dialog = null }
        is BrowserDialog.Rename -> NameDialog(L.t("Renombrar", "Rename"), d.e.name, L.t("Renombrar", "Rename"), onDismiss = { dialog = null }) { vm.rename(d.e, it); dialog = null }
        is BrowserDialog.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(L.t("¿Eliminar «${d.e.name}»?", "Delete \"${d.e.name}\"?")) },
            text = { Text(if (d.e.isDirectory) L.t("Se eliminará la carpeta y todo su contenido del servidor. No se puede deshacer.", "The folder and all its contents will be deleted from the server. This can't be undone.") else L.t("Se eliminará del servidor. No se puede deshacer.", "It will be deleted from the server. This can't be undone.")) },
            confirmButton = { TextButton(onClick = { vm.delete(d.e); dialog = null }) { Text(L.t("Eliminar", "Delete"), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(L.t("Cancelar", "Cancel")) } },
        )
        is BrowserDialog.DeleteAll -> {
            val count = d.entries.size
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(if (count == 1) L.t("¿Eliminar 1 elemento?", "Delete 1 item?") else L.t("¿Eliminar $count elementos?", "Delete $count items?")) },
                text = { Text(deletionWarning(files = d.entries.count { !it.isDirectory }, folders = d.entries.count { it.isDirectory })) },
                confirmButton = { TextButton(onClick = { vm.deleteAll(d.entries); dialog = null }) { Text(L.t("Eliminar", "Delete"), color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text(L.t("Cancelar", "Cancel")) } },
            )
        }
        is BrowserDialog.Info -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(d.e.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(L.t("Tipo: ", "Type: ") + if (d.e.isDirectory) L.t("Carpeta", "Folder") else mimeOf(d.e.name))
                    if (!d.e.isDirectory) Text(L.t("Tamaño: ${Fmt.size(d.e.size)} (${d.e.size} bytes)", "Size: ${Fmt.size(d.e.size)} (${d.e.size} bytes)"))
                    Text(L.t("Modificado: ${Fmt.date(d.e.modifiedMillis)}", "Modified: ${Fmt.date(d.e.modifiedMillis)}"))
                    Text(L.t("Ruta: ${conn.copy(path = d.e.path).url}", "Path: ${conn.copy(path = d.e.path).url}"))
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(L.t("Cerrar", "Close")) } },
        )
        null -> {}
    }
}

/** What a group deletion is about to remove. «Select all» marks folders too, so they are counted apart. */
private fun deletionWarning(files: Int, folders: Int): String {
    val counts = listOfNotNull(
        when (files) { 0 -> null; 1 -> L.t("1 archivo", "1 file"); else -> L.t("$files archivos", "$files files") },
        when (folders) { 0 -> null; 1 -> L.t("1 carpeta", "1 folder"); else -> L.t("$folders carpetas", "$folders folders") },
    ).joinToString(L.t(" y ", " and "))
    val removal = if (files + folders == 1) L.t("Se eliminará del servidor.", "It will be deleted from the server.")
        else L.t("Se eliminarán del servidor.", "They will be deleted from the server.")
    val contents = when (folders) {
        0 -> ""
        1 -> L.t(" La carpeta se borra con todo su contenido.", " The folder is deleted with everything inside it.")
        else -> L.t(" Las carpetas se borran con todo su contenido.", " Folders are deleted with everything inside them.")
    }
    return "$counts. $removal$contents " + L.t("No se puede deshacer.", "This can't be undone.")
}

/** Replaces the folder's bar while something is marked. It is a TopAppBar too, so it stays clear of the system bars. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(
    selection: List<RemoteEntry>, canDownload: Boolean, canDelete: Boolean,
    onClose: () -> Unit, onSelectAll: () -> Unit, onDownload: () -> Unit, onDelete: () -> Unit,
) {
    val count = selection.size
    TopAppBar(
        navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = L.t("Salir de la selección", "Exit selection")) } },
        // Smaller than a folder name: on a narrow phone it shares the bar with four buttons.
        title = {
            Text(if (count == 1) L.t("1 seleccionado", "1 selected") else L.t("$count seleccionados", "$count selected"),
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        actions = {
            IconButton(onClick = onSelectAll) { Icon(Icons.Filled.SelectAll, contentDescription = L.t("Seleccionar todo", "Select all")) }
            if (canDownload) IconButton(onClick = onDownload, enabled = selection.none { it.isDirectory }) {
                Icon(Icons.Outlined.Download, contentDescription = L.t("Descargar", "Download"))
            }
            if (canDelete) IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, contentDescription = L.t("Borrar", "Delete")) }
        },
    )
}

@Composable
private fun SheetAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { Icon(icon, contentDescription = null) },
        headlineContent = { Text(label) },
    )
}

@Composable
fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    // Rename starts with the name selected up to the extension, ready to type over.
    val baseEnd = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
    var text by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, baseEnd))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // An invalid name is flagged here, keeping what was typed, instead of failing on the server. An empty field
    // only disables the button, with no message.
    val trimmed = text.text.trim()
    val error = if (trimmed.isEmpty()) null else runCatching { Paths.requireValidName(text.text) }.exceptionOrNull()?.message
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, label = { Text(L.t("Nombre", "Name")) },
                isError = error != null, supportingText = error?.let { { Text(it) } },
                modifier = Modifier.focusRequester(focus).semantics { if (error != null) error(error) })
        },
        confirmButton = { TextButton(enabled = trimmed.isNotEmpty() && error == null, onClick = { if (trimmed.isNotEmpty() && error == null) onOk(text.text) }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.t("Cancelar", "Cancel")) } },
    )
}

@Composable
private fun EmptyFolder(searching: Boolean, filter: FileType?, onClear: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(when {
            searching -> L.t("Nada coincide con la búsqueda.", "Nothing matches your search.")
            filter != null -> L.t("Ningún archivo de ${filter.noun()} en esta carpeta", "No ${filter.noun()} files in this folder")
            else -> L.t("Esta carpeta está vacía.", "This folder is empty.")
        }, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        if (filter != null && !searching) TextButton(onClick = onClear) { Text(L.t("Quitar filtro", "Clear filter")) }
    }
}

/** Menu and chip label; null is «All». */
private fun FileType?.label(): String = when (this) {
    null -> L.t("Todos", "All")
    FileType.PDF -> "PDF"
    FileType.IMAGE -> L.t("Imágenes", "Images")
    FileType.DOCUMENT -> L.t("Documentos", "Documents")
    FileType.SPREADSHEET -> L.t("Hojas de cálculo", "Spreadsheets")
    FileType.VIDEO -> L.t("Vídeo", "Video")
    FileType.AUDIO -> L.t("Audio", "Audio")
}

/** Used in «Ningún archivo de … en esta carpeta». */
private fun FileType.noun(): String = when (this) {
    FileType.PDF -> "PDF"
    FileType.IMAGE -> L.t("imagen", "image")
    FileType.DOCUMENT -> L.t("documento", "document")
    FileType.SPREADSHEET -> L.t("hoja de cálculo", "spreadsheet")
    FileType.VIDEO -> L.t("vídeo", "video")
    FileType.AUDIO -> L.t("audio", "audio")
}

@Composable
fun ErrorState(message: String, onRetry: () -> Unit, onDiag: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.CloudOff, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(12.dp))
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onRetry) { Text(L.t("Reintentar", "Retry")) }
            OutlinedButton(onClick = onDiag) { Icon(Icons.Outlined.OpenInNew, null, Modifier.size(16.dp)); Spacer(Modifier.size(6.dp)); Text(L.t("Diagnóstico", "Diagnostics")) }
        }
    }
}
