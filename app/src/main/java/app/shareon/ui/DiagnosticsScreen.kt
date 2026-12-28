package app.shareon.ui

import app.shareon.core.L
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.shareon.BuildConfig
import app.shareon.core.DiagReport
import app.shareon.core.HostKeys

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(vm: AppViewModel) {
    val m by vm.managed.collectAsState()
    val items by vm.connections.collectAsState()
    val diag by vm.diag.collectAsState()
    val p = m.policy

    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
            title = { Text(L.t("Diagnóstico", "Diagnostics")) },
        )
    }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Section(L.t("Origen de la configuración", "Configuration source")) {
                    Text(if (m.isManaged) L.t("Gestionada por MDM (${m.rawMasked.size} claves recibidas)", "Managed by MDM (${m.rawMasked.size} keys received)") else L.t("Sin configuración MDM: solo conexiones del usuario", "No MDM configuration: user connections only"))
                    if (p.configVersion.isNotEmpty()) Text(L.t("Versión de configuración recibida", "Configuration version received"))
                    if (p.supportMessage.isNotEmpty()) Text(L.t("Mensaje de soporte configurado", "Support message configured"))
                    Text("Shareon ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}", style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Section(L.t("Políticas", "Policies")) {
                    fun yn(b: Boolean) = if (b) L.t("sí", "yes") else "no"
                    Text(L.t("Conexiones bloqueadas: ${yn(p.lockConnections)} · Conexiones propias: ${yn(p.allowUserConnections)}", "Locked connections: ${yn(p.lockConnections)} · Own connections: ${yn(p.allowUserConnections)}"))
                    Text(L.t("Subir: ${yn(p.allowUpload)} · Crear carpetas: ${yn(p.allowCreateFolder)} · Renombrar: ${yn(p.allowRename)} · Borrar: ${yn(p.allowDelete)}", "Upload: ${yn(p.allowUpload)} · Create folders: ${yn(p.allowCreateFolder)} · Rename: ${yn(p.allowRename)} · Delete: ${yn(p.allowDelete)}"))
                    Text(L.t("Exportar: ${yn(p.allowExport)} · Bloqueo de app: ${yn(p.requireAppLock)}", "Export: ${yn(p.allowExport)} · App lock: ${yn(p.requireAppLock)}"))
                    Text(L.t("Protocolos: ${p.allowedProtocols.joinToString { it.label }} · Sin cifrar: ${yn(p.allowInsecure)}", "Protocols: ${p.allowedProtocols.joinToString { it.label }} · Unencrypted: ${yn(p.allowInsecure)}"))
                    Text(L.t("Huella SSH explícita obligatoria: ${yn(p.requireSftpHostKey)}", "Explicit SSH fingerprint required: ${yn(p.requireSftpHostKey)}"))
                }
            }
            p.audit?.let { a ->
                item {
                    val st by vm.auditStatus.collectAsState()
                    Section(L.t("Auditoría (SIEM)", "Audit (SIEM)")) {
                        Text("${a.transport} · ${a.format.key}" + if (a.includePaths) "" else L.t(" · rutas como hash", " · paths hashed"), style = MaterialTheme.typography.bodySmall)
                        Text(L.t("Pendientes: ${st.queued}", "Queued: ${st.queued}") + (if (st.dropped > 0) L.t(" · descartados: ${st.dropped}", " · dropped: ${st.dropped}") else "") +
                            (if (st.lastSent > 0) L.t(" · último envío: ", " · last sent: ") + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(st.lastSent)) else ""))
                        if (st.lastError != null) Text(L.t("El último envío falló; revisa la conectividad y configuración del colector.", "The last send failed; review collector connectivity and configuration."), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { vm.sendAuditNow() }) { Text(L.t("Enviar ahora", "Send now")) }
                    }
                }
            }
            if (m.warnings.isNotEmpty()) item {
                Section(L.t("Avisos de la configuración", "Configuration warnings")) {
                    Text(L.t("${m.warnings.size} avisos: revisa la configuración en tu MDM.", "${m.warnings.size} warnings: review configuration in your MDM."))
                    if (m.warnings.any { it.contains("SSH") }) Text(L.t("Alguna conexión SFTP no cumple la política de huella SSH.", "An SFTP connection does not satisfy the SSH fingerprint policy."), color = MaterialTheme.colorScheme.error)
                }
            }
            item {
                val cleanup by vm.cleanupStatus.collectAsState()
                Section(L.t("Retirada de conexiones", "Connection retirement")) {
                    Text(L.t("Limpiezas pendientes: ${cleanup.pending} · con errores: ${cleanup.failed}", "Pending cleanups: ${cleanup.pending} · failed: ${cleanup.failed}"))
                    if (cleanup.failed > 0) Text(L.t("Vuelve a aplicar la retirada desde tu MDM y comprueba el almacenamiento local.", "Reapply retirement from your MDM and check local storage."), color = MaterialTheme.colorScheme.error)
                }
            }
            itemsIndexed(items, key = { _, item -> item.conn.id }) { index, item ->
                val c = item.conn
                Section("${index + 1} · ${c.protocol.label}") {
                    p.rejection(c)?.let { Text(L.t("Bloqueada: $it", "Blocked: $it"), color = MaterialTheme.colorScheme.error) }
                    if (c.protocol == app.shareon.core.Protocol.SFTP) Text(L.t("Huella SSH: ", "SSH fingerprint: ") + when {
                        HostKeys.isValidFingerprint(c.hostKey) -> L.t("configurada (formato válido)", "configured (valid format)")
                        c.hostKey.isBlank() -> L.t("confianza inicial TOFU", "trust on first use")
                        else -> L.t("configurada pero no válida", "configured but invalid")
                    })
                    Text(L.t("Credenciales: ", "Credentials: ") + "${when {
                        c.hasManagedPassword -> L.t("enviada por MDM", "sent by MDM"); vm.hasStoredPassword(c) -> L.t("guardada en el dispositivo", "stored on the device"); c.username.isEmpty() -> L.t("no necesaria", "not needed"); else -> L.t("pendiente", "pending")
                    }}", style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { vm.runDiagnostics(c) }) { Text(L.t("Probar conexión", "Test connection")) }
                    }
                    if (c.id in diag) DiagResult(diag[c.id])
                }
            }
            item {
                Section(L.t("Configuración recibida", "Received configuration")) {
                    Text(L.t("${m.rawMasked.size} claves recibidas; los valores se omiten en diagnóstico.", "${m.rawMasked.size} keys received; values are omitted from diagnostics."))
                }
            }
            if (p.lockConnections.not()) item {
                TextButton(onClick = { vm.restoreHidden() }) { Text(L.t("Restaurar conexiones ocultas", "Restore hidden connections")) }
            }
        }
    }
}

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            content()
        }
    }
}

@Composable
fun DiagResult(r: DiagReport?) {
    if (r == null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Text(L.t("Probando…", "Testing…"))
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        r.steps.forEach { st ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    if (st.ok) Icons.Filled.CheckCircle else Icons.Filled.Error, contentDescription = if (st.ok) L.t("Correcto", "OK") else "Error",
                    tint = if (st.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp),
                )
                Column {
                    Text("${st.name} · ${st.millis} ms", style = MaterialTheme.typography.labelLarge)
                    if (!st.ok && st.name == L.t("Política", "Policy")) Text(st.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (r.ok) Text(L.t("Todo correcto.", "All good."), color = MaterialTheme.colorScheme.primary)
        else r.error?.let { Text(it.userMessage, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold) }
    }
}
