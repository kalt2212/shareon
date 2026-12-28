package app.shareon.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MedicalServices
import androidx.compose.material.icons.outlined.OfflinePin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.shareon.core.L
import app.shareon.core.ManagedState
import app.shareon.core.Paths
import app.shareon.core.SmbConnection

@Composable
fun ConnectionsScreen(vm: AppViewModel) {
    val colors = MaterialTheme.colorScheme
    val home = if (isSystemInDarkTheme()) colors.copy(surface = colors.surfaceContainer) else colors.copy(
        background = Color(0xFFF4F6FA), surface = Color.White, primary = Color(0xFF3730A3),
        onSurfaceVariant = Color(0xFF46576A), outlineVariant = Color(0xFFD5DDE7), onSurface = Color(0xFF172336), onBackground = Color(0xFF172336),
    )
    MaterialTheme(colorScheme = home) {
        CompositionLocalProvider(LocalContentColor provides home.onBackground) { ConnectionsHome(vm) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionsHome(vm: AppViewModel) {
    val items by vm.connections.collectAsState()
    val managed by vm.managed.collectAsState()
    val p = managed.policy
    var confirmDelete by remember { mutableStateOf<ConnectionItem?>(null) }
    var moreMenu by remember { mutableStateOf(false) }
    val userLock by vm.userAppLock.collectAsState()
    val ctx = LocalContext.current

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()
            .semantics { isTraversalGroup = true },
    ) {
        // Keep all three actions together when the title needs its own line.
        FlowRow(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val compactTitle = LocalConfiguration.current.screenWidthDp < 360 && LocalDensity.current.fontScale > 1.5f
            Text(
                L.t("Conexiones", "Connections"), color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.headlineSmall.copy(fontSize = if (compactTitle) 24.sp else 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold),
                modifier = Modifier.align(Alignment.CenterVertically).semantics { heading(); traversalIndex = -1f },
            )
            Row(Modifier.semantics { isTraversalGroup = true; traversalIndex = -0.5f }) {
                IconButton(onClick = { vm.refreshOffline(); vm.push(Screen.Offline) }) {
                    Icon(Icons.Outlined.OfflinePin, contentDescription = L.t("Archivos sin conexión", "Offline files"))
                }
                IconButton(onClick = { vm.push(Screen.Diagnostics) }) {
                    Icon(Icons.Outlined.MedicalServices, contentDescription = L.t("Diagnóstico", "Diagnostics"))
                }
                Box {
                    IconButton(onClick = { moreMenu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = L.t("Más opciones", "More options")) }
                    DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                        DropdownMenuItem(text = { Text(L.t("Sincronizaciones", "Syncs")) }, onClick = { moreMenu = false; vm.push(Screen.Syncs) })
                        DropdownMenuItem(
                            text = { Text(L.t("Política de privacidad", "Privacy policy")) },
                            onClick = { moreMenu = false; vm.openPrivacyPolicy() },
                        )
                        val forced = p.requireAppLock
                        DropdownMenuItem(
                            text = { Text(if (forced) L.t("Bloqueo con huella o PIN (exigido)", "Lock with fingerprint or PIN (required)") else L.t("Bloquear con huella o PIN", "Lock with fingerprint or PIN")) },
                            leadingIcon = { Checkbox(checked = forced || userLock, onCheckedChange = null) },
                            enabled = !forced,
                            onClick = {
                                moreMenu = false
                                val canLock = BiometricManager.from(ctx).canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) ==
                                    BiometricManager.BIOMETRIC_SUCCESS
                                if (!userLock && !canLock) vm.toast(L.t("Configura antes un bloqueo de pantalla (PIN, patrón o huella) en Ajustes", "First set up a screen lock (PIN, pattern or fingerprint) in Settings"))
                                else vm.setAppLock(!userLock)
                            },
                        )
                    }
                }
            }
        }
        ConnectionsContent(items, managed, onOpen = vm::openConnection, onAdd = { vm.push(Screen.Editor(null)) }) { item, expanded, dismiss ->
            ConnectionMenu(vm, item, expanded, dismiss, onDelete = { confirmDelete = item })
        }
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(L.t("¿Eliminar «${item.conn.name}»?", "Delete \"${item.conn.name}\"?")) },
            text = { Text(if (item.conn.managed) L.t("La conexión se ocultará en este dispositivo. Se borrarán la contraseña guardada y las copias sin conexión.", "The connection will be hidden on this device. The saved password and offline copies will be deleted.") else L.t("Se borrarán la contraseña guardada y las copias sin conexión.", "The saved password and offline copies will be deleted.")) },
            confirmButton = { TextButton(onClick = { vm.deleteConnection(item); confirmDelete = null }) { Text(L.t("Eliminar", "Delete")) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(L.t("Cancelar", "Cancel")) } },
        )
    }
}

@Composable
internal fun ConnectionsContent(
    items: List<ConnectionItem>,
    managed: ManagedState,
    onOpen: (SmbConnection) -> Unit,
    onAdd: () -> Unit,
    menuContent: @Composable (ConnectionItem, Boolean, () -> Unit) -> Unit,
) {
    val allowUser = managed.policy.allowUserConnections
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val panel = Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.outlineVariant, shape)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (items.isEmpty()) {
            EmptyConnections(Modifier.weight(1f, fill = false).then(panel), managed.isManaged, allowUser, managed.warnings)
        } else {
            if (managed.isManaged) {
                Text(
                    L.t("Configurado por tu empresa", "Set up by your organization"),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.primary,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            LazyColumn(Modifier.weight(1f, fill = false).then(panel)) {
                items(items, key = { it.conn.id }) { item ->
                    if (item.conn.id != items.first().conn.id) HorizontalDivider()
                    ConnectionRow(item, onOpen, menuContent)
                }
            }
        }
        if (allowUser) {
            val modifier = Modifier.padding(vertical = 12.dp)
                .fillMaxWidth().heightIn(min = 48.dp).semantics { traversalIndex = 2f }
            if (items.isEmpty()) {
                Button(onClick = onAdd, modifier = modifier) { AddLabel() }
            } else {
                OutlinedButton(onClick = onAdd, modifier = modifier) { AddLabel() }
            }
        }
    }
}

@Composable
private fun AddLabel() {
    Icon(Icons.Filled.Add, contentDescription = null)
    Text(
        L.t("Añadir conexión", "Add connection"), modifier = Modifier.padding(start = 8.dp),
        fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
    )
}

@Composable
private fun ConnectionRow(
    item: ConnectionItem,
    onOpen: (SmbConnection) -> Unit,
    menuContent: @Composable (ConnectionItem, Boolean, () -> Unit) -> Unit,
) {
    val c = item.conn
    var menu by remember { mutableStateOf(false) }
    val menuFocus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    val status = buildList {
        if (c.managed) add("MDM")
        add(c.protocol.label.substringBefore(' '))
        add(if (c.isSecure) L.t("Cifrado", "Encrypted") else L.t("Sin cifrar", "Not encrypted"))
        if (c.readOnly) add(L.t("Solo lectura", "Read-only"))
    }.joinToString(" · ")
    val lock = if (item.locked) L.t("Bloqueada por tu empresa", "Locked by your organization") else null
    val folder = effectiveFolder(c)
    val compact = LocalDensity.current.fontScale > 1.3f || LocalConfiguration.current.screenWidthDp < 360
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).semantics { isTraversalGroup = true },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp)
                .clickable(role = Role.Button) { onOpen(c) }
                .semantics {
                    contentDescription = L.t("Abrir ${c.name}", "Open ${c.name}")
                    stateDescription = listOfNotNull(folder, c.url, status, lock).joinToString(", ")
                }
                .padding(start = 14.dp, end = 10.dp, top = 14.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!compact) Icon(Icons.Outlined.Folder, contentDescription = null, tint = colors.onSurface)
            // Expose the original address once on the parent, never the display-only break hints.
            Column(Modifier.weight(1f).clearAndSetSemantics {}) {
                if (compact) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Icon(Icons.Outlined.Folder, contentDescription = null, tint = colors.onSurface)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.onSurface)
                    }
                }
                Text(c.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                val metadata = MaterialTheme.typography.bodyMedium
                if (folder != null) {
                    Text(folder, style = metadata, fontWeight = FontWeight.Medium, color = colors.primary)
                }
                Text(
                    remember(c.url) { addressWithBreaks(c.url) },
                    style = metadata.copy(lineBreak = LineBreak.Paragraph),
                    color = colors.onSurfaceVariant,
                )
                Text(status, style = metadata, color = colors.onSurfaceVariant)
                if (lock != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        Text(lock, style = metadata, color = colors.onSurfaceVariant)
                    }
                }
            }
            if (!compact) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.onSurface)
        }
        VerticalDivider()
        Box(Modifier.width(48.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(48.dp).focusRequester(menuFocus)) {
                Icon(Icons.Filled.MoreVert, contentDescription = L.t("Más opciones de ${c.name}", "More options for ${c.name}"), tint = colors.primary)
            }
            menuContent(item, menu) {
                menu = false
                menuFocus.requestFocus()
            }
        }
    }
}

internal fun effectiveFolder(c: SmbConnection): String? =
    Paths.name(Paths.join(c.share, c.path)).takeIf { it.isNotBlank() }

internal fun addressWithBreaks(address: String): String = buildString {
    address.forEachIndexed { index, char ->
        append(char)
        if (index < address.lastIndex && char in "/.:-" && address[index + 1] != '/') append('​')
    }
}

@Composable
private fun ConnectionMenu(vm: AppViewModel, item: ConnectionItem, expanded: Boolean, dismiss: () -> Unit, onDelete: () -> Unit) {
    val c = item.conn
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
        DropdownMenuItem(text = { Text(L.t("Probar conexión", "Test connection")) }, onClick = { dismiss(); vm.runDiagnostics(c); vm.push(Screen.Diagnostics) })
        if (c.protocol.isCloud) {
            if (vm.isSignedIn(c.id)) DropdownMenuItem(text = { Text(L.t("Cerrar sesión", "Sign out")) }, onClick = { dismiss(); vm.signOut(c) })
            else DropdownMenuItem(text = { Text(L.t("Iniciar sesión", "Sign in")) }, onClick = { dismiss(); vm.signIn(c) })
        }
        if (c.protocol.usesPassword && !c.hasManagedPassword && c.username.isNotEmpty()) {
            DropdownMenuItem(text = { Text(L.t("Olvidar contraseña", "Forget password")) }, onClick = { dismiss(); vm.forgetPassword(c) })
        }
        if (c.protocol == app.shareon.core.Protocol.SFTP && c.hostKey.isBlank()) {
            DropdownMenuItem(text = { Text(L.t("Olvidar huella del servidor", "Forget server fingerprint")) }, onClick = { dismiss(); vm.forgetHostKey(c) })
        }
        if (item.editable) DropdownMenuItem(text = { Text(L.t("Editar", "Edit")) }, onClick = { dismiss(); vm.push(Screen.Editor(c.id)) })
        if (item.deletable) DropdownMenuItem(text = { Text(L.t("Eliminar", "Delete")) }, onClick = { dismiss(); onDelete() })
    }
}

@Composable
private fun EmptyConnections(modifier: Modifier, isManaged: Boolean, allowUser: Boolean, warnings: List<String>) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            when {
                isManaged && warnings.isNotEmpty() -> L.t("Tu empresa ha enviado una configuración, pero tiene errores. Revisa Diagnóstico.", "Your organization sent a configuration, but it has errors. Check Diagnostics.")
                isManaged -> L.t("Tu empresa todavía no ha asignado ninguna carpeta.", "Your organization hasn't assigned any folders yet.")
                allowUser -> L.t("Aún no hay conexiones.\nPulsa «Añadir conexión» para conectar tu NAS, un PC, un servidor SFTP/FTP, Nextcloud (WebDAV) o un bucket S3.", "No connections yet.\nTap \"Add connection\" to connect your NAS, a PC, an SFTP/FTP server, Nextcloud (WebDAV) or an S3 bucket.")
                else -> L.t("Esperando la configuración de tu empresa.", "Waiting for your organization's configuration.")
            },
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth(),
        )
    }
}
