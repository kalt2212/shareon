package app.shareon.ui

import app.shareon.core.L
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.shareon.core.ConfigParser
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import app.shareon.data.FoundServer

/** Field labels and hints that change with the protocol. */
private data class Form(
    val hostHint: String,
    val shareLabel: String?,          // null = field hidden
    val shareHint: String? = null,
    val shareRequired: Boolean = false,
    val domainLabel: String? = null,
    val domainHint: String? = null,
    val userLabel: String = L.t("Usuario", "User name"),
    val passwordLabel: String = L.t("Contraseña", "Password"),
    val encryptLabel: String? = null,
)

private fun formFor(p: Protocol) = when (p) {
    Protocol.SMB -> Form(L.t("cuenta.file.core.windows.net, IP o smb://servidor/share/ruta", "account.file.core.windows.net, IP or smb://server/share/path"), L.t("Carpeta compartida (share)", "Shared folder (share)"), shareRequired = true,
        domainLabel = L.t("Dominio", "Domain"), domainHint = L.t("AZURE para Azure Files con clave de cuenta", "AZURE for Azure Files with an account key"), encryptLabel = L.t("Exigir cifrado SMB3 (obligatorio en Azure Files)", "Require SMB3 encryption (mandatory for Azure Files)"))
    Protocol.SFTP -> Form(L.t("servidor.com, IP o sftp://servidor/ruta", "server.com, IP or sftp://server/path"), L.t("Carpeta raíz (opcional)", "Root folder (optional)"), L.t("Vacío = tu carpeta de inicio en el servidor", "Empty = your home folder on the server"),
        passwordLabel = L.t("Contraseña o frase de la clave", "Password or key passphrase"))
    Protocol.FTP, Protocol.FTPS -> Form(L.t("ftp.servidor.com o IP", "ftp.server.com or IP"), L.t("Carpeta raíz (opcional)", "Root folder (optional)"), L.t("Vacío = la carpeta en la que entras al iniciar sesión", "Empty = the folder you land in when you sign in"))
    Protocol.WEBDAV, Protocol.WEBDAVS -> Form(L.t("nube.ejemplo.com o la URL completa (https://...)", "cloud.example.com or the full URL (https://...)"), L.t("Ruta base (opcional)", "Base path (optional)"), L.t("Nextcloud/ownCloud: remote.php/dav/files/USUARIO", "Nextcloud/ownCloud: remote.php/dav/files/USERNAME"))
    Protocol.S3 -> Form("s3.amazonaws.com, s3.eu-west-1.amazonaws.com, MinIO, Wasabi, R2...", L.t("Bucket (opcional)", "Bucket (optional)"), L.t("Vacío = ver todos los buckets de la cuenta", "Empty = show all buckets in the account"),
        domainLabel = L.t("Región", "Region"), domainHint = L.t("Vacío = se deduce del servidor (us-east-1 si no)", "Empty = inferred from the server (us-east-1 otherwise)"), userLabel = "Access key ID",
        passwordLabel = "Secret access key", encryptLabel = L.t("Usar HTTPS", "Use HTTPS"))
    // Accounts: no server, user or password; the sign-in happens in the browser.
    else -> Form("", L.t("Carpeta raíz (opcional)", "Root folder (optional)"), L.t("Vacío = toda tu cuenta", "Empty = your whole account"))
}

/** Reads a small text file chosen by the user (an SSH private key). */
private fun readKey(ctx: android.content.Context, uri: Uri): String? = runCatching {
    ctx.contentResolver.openInputStream(uri)?.use { s ->
        val limit = 64 * 1024
        val b = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (b.size() <= limit) { val n = s.read(buf); if (n < 0) break; b.write(buf, 0, n) }
        if (b.size() > limit) null else b.toString("UTF-8").takeIf { "PRIVATE KEY" in it }
    }
}.getOrNull()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(vm: AppViewModel, s: Screen.Editor) {
    val existing = s.existingId?.let { vm.connection(it) }
    val ctx = LocalContext.current
    // A new connection gets its final id now: a cloud sign-in stores the account tokens under it before saving.
    val draftId = rememberSaveable { s.existingId ?: s.draftId ?: "user-${java.util.UUID.randomUUID()}" }
    val accounts by vm.accounts.collectAsState()
    val managed by vm.managed.collectAsState()
    val requireSftpHostKey = managed.policy.requireSftpHostKey
    val allowed = vm.policy.allowedProtocols
    var protocol by rememberSaveable { mutableStateOf(existing?.protocol ?: allowed.firstOrNull() ?: Protocol.SMB) }
    var protocolMenu by remember { mutableStateOf(false) }
    var hostKey by rememberSaveable { mutableStateOf(existing?.hostKey ?: "") }
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var host by rememberSaveable { mutableStateOf(existing?.host ?: "") }
    var share by rememberSaveable { mutableStateOf(existing?.share ?: "") }
    var path by rememberSaveable { mutableStateOf(existing?.path ?: "") }
    var domain by rememberSaveable { mutableStateOf(existing?.domain ?: "") }
    var user by rememberSaveable { mutableStateOf(existing?.username ?: "") }
    var password by remember { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf((existing?.port ?: protocol.defaultPort).toString()) }
    var encrypt by rememberSaveable { mutableStateOf(existing?.encrypt ?: true) }
    var readOnly by rememberSaveable { mutableStateOf(existing?.readOnly ?: false) }
    // null = unchanged, "" = remove, else the new key text. Never saved in the UI state bundle.
    var newKey by remember { mutableStateOf<String?>(null) }
    val hasKey = newKey?.isNotBlank() ?: (existing != null && vm.hasStoredKey(existing))
    val diag by vm.diag.collectAsState()
    var scanning by rememberSaveable { mutableStateOf(false) }
    val form = formFor(protocol)

    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val k = readKey(ctx, uri)
            if (k == null) vm.toast(L.t("Ese archivo no parece una clave privada SSH", "That file doesn't look like an SSH private key")) else { newKey = k; vm.toast(L.t("Clave cargada", "Key loaded")) }
        }
    }

    fun switchTo(p: Protocol) {
        if (port == protocol.defaultPort.toString() || port.isBlank()) port = p.defaultPort.toString()
        if (p == Protocol.S3 && host.isBlank()) host = "s3.amazonaws.com"
        protocol = p
    }

    val signedInAs = accounts[draftId]
    val signedIn = signedInAs != null || vm.isSignedIn(draftId)

    fun build(): SmbConnection? {
        if (protocol.isCloud) {
            if (!signedIn) return null
            return SmbConnection(
                id = draftId, name = name.ifBlank { protocol.label }, host = "", share = ConfigParser.locate(protocol, ConfigParser.HostParts("", null, "", ""), share, path).first,
                path = app.shareon.core.Paths.normalize(path), username = signedInAs?.takeIf { '@' in it || it != protocol.label } ?: existing?.username.orEmpty(),
                readOnly = readOnly, managed = existing?.managed ?: false, protocol = protocol, port = protocol.defaultPort,
            )
        }
        val parts = ConfigParser.splitHost(host)
        // A pasted URL (sftp://..., https://...) decides the protocol.
        val proto = parts.protocol ?: protocol
        val (sh, p) = ConfigParser.locate(proto, parts, share.ifBlank { null }, path.ifBlank { null })
        if (parts.host.isBlank() || (formFor(proto).shareRequired && sh.isBlank())) return null
        // Only SHA256 pins are supported; an MD5 or malformed pin would be blocked by the policy anyway.
        if (proto == Protocol.SFTP && hostKey.isNotBlank() && !app.shareon.core.HostKeys.isValidFingerprint(hostKey)) return null
        return SmbConnection(
            id = draftId, name = name.ifBlank { if (proto == Protocol.S3 && sh.isNotEmpty()) sh else parts.host }, host = parts.host,
            share = sh, path = p,
            domain = if (formFor(proto).domainLabel != null) domain.trim() else "", username = user.trim(),
            // host:port typed in the address wins; a pasted URL of another protocol ignores the old port field.
            port = parts.port ?: port.toIntOrNull()?.takeIf { parts.protocol == null || parts.protocol == protocol } ?: proto.defaultPort,
            encrypt = encrypt, readOnly = readOnly, managed = existing?.managed ?: false,
            protocol = proto, hostKey = if (proto == Protocol.SFTP) hostKey.trim() else "",
        )
    }
    val valid = build() != null

    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
            title = { Text(if (existing == null) L.t("Nueva conexión", "New connection") else L.t("Editar conexión", "Edit connection")) },
        )
    }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box {
                OutlinedButton(onClick = { protocolMenu = true }, enabled = existing?.managed != true, modifier = Modifier.fillMaxWidth()) {
                    Text(L.t("Protocolo: ${protocol.label}", "Protocol: ${protocol.label}"), Modifier.weight(1f))
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                }
                DropdownMenu(expanded = protocolMenu, onDismissRequest = { protocolMenu = false }) {
                    Protocol.entries.filter { it in allowed && vm.cloudAvailable(it) }.forEach { pr ->
                        DropdownMenuItem(
                            text = { Text(pr.label + if (pr.secure || pr == Protocol.SMB || pr == Protocol.S3) "" else L.t(" · sin cifrar", " · not encrypted")) },
                            onClick = { protocolMenu = false; switchTo(pr) },
                        )
                    }
                }
            }
            val insecure = when (protocol) {
                Protocol.FTP -> L.t("SFTP o FTPS", "SFTP or FTPS")
                Protocol.WEBDAV -> "WebDAV (HTTPS)"
                else -> null
            }
            if (insecure != null) Text(
                L.t("${protocol.label} no cifra: la contraseña y los archivos viajan en claro. Usa $insecure si el servidor lo permite.", "${protocol.label} isn't encrypted: the password and files travel in clear text. Use $insecure if the server supports it."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            )
            if (existing?.managed != true && protocol == Protocol.SMB) OutlinedButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(L.t("Buscar servidores en mi red", "Find servers on my network"))
            }
            OutlinedTextField(name, { name = it }, label = { Text(L.t("Nombre visible", "Display name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (protocol.isCloud) {
                val conn = SmbConnection(draftId, name.ifBlank { protocol.label }, "", "", protocol = protocol, username = existing?.username.orEmpty())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.signIn(conn) }) {
                        Text(if (signedIn) L.t("Cambiar de cuenta", "Switch account") else L.t("Iniciar sesión con ${protocol.label}", "Sign in with ${protocol.label}"))
                    }
                    if (signedIn) TextButton(onClick = { vm.signOut(conn) }) { Text(L.t("Cerrar sesión", "Sign out")) }
                }
                Text(
                    when {
                        signedInAs != null -> L.t("Conectado: $signedInAs", "Connected: $signedInAs")
                        signedIn -> L.t("Sesión iniciada${existing?.username?.takeIf { it.isNotEmpty() }?.let { " como $it" } ?: ""}", "Signed in${existing?.username?.takeIf { it.isNotEmpty() }?.let { " as $it" } ?: ""}")
                        else -> L.t("Se abrirá el navegador para que autorices a ShareOn. La contraseña nunca pasa por la app.",
                            "Your browser will open so you can authorise ShareOn. Your password never goes through the app.")
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!protocol.isCloud) OutlinedTextField(host, { v ->
                host = v
                // Typing or pasting a URL (sftp://, https://...) switches the form to that protocol.
                ConfigParser.splitHost(v).protocol?.takeIf { it != protocol && it in allowed }?.let(::switchTo)
            }, label = { Text(L.t("Servidor", "Server")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text(form.hostHint) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            form.shareLabel?.let { l ->
                OutlinedTextField(share, { share = it }, label = { Text(l) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    supportingText = form.shareHint?.let { h -> @Composable { Text(h) } })
            }
            OutlinedTextField(path, { path = it }, label = { Text(L.t("Subcarpeta inicial (opcional)", "Start subfolder (optional)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (!protocol.isCloud) form.domainLabel?.let { l ->
                OutlinedTextField(domain, { domain = it }, label = { Text(l) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    supportingText = form.domainHint?.let { h -> @Composable { Text(h) } })
            }
            if (!protocol.isCloud) OutlinedTextField(user, { user = it }, label = { Text(form.userLabel) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (!protocol.isCloud) OutlinedTextField(password, { password = it },
                label = { Text(if (existing != null && vm.hasStoredPassword(existing)) L.t("${form.passwordLabel} (guardada; escribe para cambiarla)", "${form.passwordLabel} (saved; type to change it)") else form.passwordLabel) },
                singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (protocol == Protocol.SFTP) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickKey.launch(arrayOf("*/*")) }) {
                    Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(if (hasKey) L.t("Cambiar clave privada", "Change private key") else L.t("Usar clave privada SSH", "Use SSH private key"))
                }
                if (hasKey) TextButton(onClick = { newKey = "" }) { Text(L.t("Quitar clave", "Remove key")) }
            }
            if (protocol == Protocol.SFTP && hasKey) Text(L.t("Se entrará con la clave. Si está cifrada, escribe su frase arriba.", "The key will be used to sign in. If it's encrypted, enter its passphrase above."), style = MaterialTheme.typography.bodySmall)
            if (!protocol.isCloud) OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(L.t("Puerto", "Port")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            if (protocol == Protocol.SFTP) OutlinedTextField(hostKey, { hostKey = it }, label = { Text(if (requireSftpHostKey) L.t("Huella del servidor (obligatoria)", "Server fingerprint (required)") else L.t("Huella del servidor (opcional)", "Server fingerprint (optional)")) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                isError = hostKey.isNotBlank() && !app.shareon.core.HostKeys.isValidFingerprint(hostKey),
                supportingText = { Text(app.shareon.core.HostKeys.pinProblem(hostKey).takeIf { hostKey.isNotBlank() } ?: if (requireSftpHostKey) L.t("Usa una huella SSH verificada por tu administrador (SHA256:…). No puede estar vacía; TOFU no basta.", "Use an SSH fingerprint verified by your administrator (SHA256:…). It cannot be empty; TOFU is not sufficient.") else L.t("SHA256:… de ssh-keygen -l. Vacío = se confía en la primera y se avisa si cambia", "SHA256:… from ssh-keygen -l. Empty = trust the first one and warn if it changes")) })
            form.encryptLabel?.let { l -> SwitchRow(l, encrypt) { encrypt = it } }
            if (form.encryptLabel != null && !encrypt) Text(
                if (protocol == Protocol.S3) L.t("Sin HTTPS, las claves firman las peticiones pero los archivos viajan sin cifrar. Úsalo solo con un servidor local de confianza.", "Without HTTPS, the keys sign the requests but files travel unencrypted. Only use it with a trusted local server.")
                else L.t("Sin cifrado, los archivos viajan sin proteger por la red. Úsalo solo en redes de confianza (también permite SMB 2 para servidores antiguos).", "Without encryption, files travel unprotected over the network. Only use it on trusted networks (it also allows SMB 2 for older servers)."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            )
            SwitchRow(L.t("Solo lectura", "Read-only"), readOnly) { readOnly = it }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(enabled = valid, onClick = {
                    build()?.let { vm.runDiagnostics(it, password.ifEmpty { null }, newKey?.ifBlank { null }) }
                }) { Text(L.t("Probar conexión", "Test connection")) }
                Button(enabled = valid, onClick = { build()?.let { vm.saveConnection(s.existingId, it, password, newKey, s.credentialEpoch) } }) { Text(L.t("Guardar", "Save")) }
            }
            if (draftId in diag) DiagResult(diag[draftId])
        }
    }

    if (scanning) DiscoveryDialog(vm, onDismiss = { scanning = false }) { found ->
        scanning = false
        host = found.host
        if (found.port != 445) port = found.port.toString()
        if (name.isBlank()) name = found.name
    }
}

/** Lists SMB servers announced on the local network (mDNS); picking one fills in the address. */
@Composable
private fun DiscoveryDialog(vm: AppViewModel, onDismiss: () -> Unit, onPick: (FoundServer) -> Unit) {
    val servers by vm.discovered.collectAsState()
    val searching by vm.discovering.collectAsState()
    DisposableEffect(Unit) { vm.startDiscovery(); onDispose { vm.stopDiscovery() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L.t("Servidores en tu red", "Servers on your network")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (searching) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(10.dp))
                    Text(L.t("Buscando…", "Searching…"))
                }
                servers.forEach { s ->
                    ListItem(
                        modifier = Modifier.clickable { onPick(s) },
                        leadingContent = { Icon(Icons.Outlined.Dns, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                        headlineContent = { Text(s.name, maxLines = 1) },
                        supportingContent = { Text(if (s.port == 445) s.host else "${s.host}:${s.port}") },
                    )
                }
                if (!searching && servers.isEmpty()) Text(
                    L.t("No se ha encontrado ningún servidor. Comprueba que estás en la misma WiFi. ", "No servers found. Make sure you're on the same Wi-Fi network. ") +
                        L.t("Los PC con Windows no se anuncian: escribe su nombre o IP a mano.", "Windows PCs don't announce themselves: type their name or IP manually."),
                )
            }
        },
        confirmButton = {
            if (!searching) TextButton(onClick = { vm.startDiscovery() }) { Text(L.t("Buscar otra vez", "Search again")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.t("Cerrar", "Close")) } },
    )
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row toggles (and is announced as one switch), not just the small control.
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.padding(4.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}
