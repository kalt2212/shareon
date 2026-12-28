package app.shareon.ui

import app.shareon.core.L
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun Root(vm: AppViewModel, onExit: () -> Unit) {
    val stack by vm.stack.collectAsState()
    val prompt by vm.prompt.collectAsState()
    val notice by vm.notice.collectAsState()
    val toast by vm.toast.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    // ADR-58: a folder keeps its screen state (type filter) while a preview is on top; dropped once it leaves the stack.
    val saved = rememberSaveableStateHolder()
    val keys = stack.mapIndexed { i, s -> if (s is Screen.Browser) "$i:${s.connId}:${s.path}" else null }
    val seen = remember { mutableSetOf<String>() }
    LaunchedEffect(keys) { (seen - keys.filterNotNull().toSet()).forEach(saved::removeState); seen.retainAll(keys.toSet()); seen += keys.filterNotNull() }

    BackHandler { if (!vm.back()) onExit() }

    Box(Modifier.fillMaxSize()) {
        when (val s = stack.last()) {
            Screen.Connections -> ConnectionsScreen(vm)
            // ADR-112: key() gives each folder new layout nodes. Alone, SaveableStateProvider reuses them, and Compose UI 1.8
            // then gives them new layers without redrawing this Box, so the previous folder stays on screen.
            is Screen.Browser -> keys.last()!!.let { k -> key(k) { saved.SaveableStateProvider(k) { BrowserScreen(vm, s) } } }
            is Screen.Preview -> PreviewScreen(vm, s)
            is Screen.Editor -> EditorScreen(vm, s)
            Screen.Diagnostics -> DiagnosticsScreen(vm)
            Screen.Offline -> OfflineScreen(vm)
            Screen.Syncs -> SyncsScreen(vm)
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }

    LaunchedEffect(toast) {
        val message = toast ?: return@LaunchedEffect
        val hasSavedCopy = message.savedCopy != null
        try {
            val result = snackbar.showSnackbar(
                message = message.text,
                actionLabel = if (hasSavedCopy) L.t("Abrir copia", "Open saved copy") else null,
                duration = if (hasSavedCopy) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) vm.openSavedCopy(message)
        } finally {
            vm.consumeToast(message)
        }
    }

    prompt?.let { pr -> PasswordDialog(pr, onOk = vm::submitPassword, onCancel = vm::dismissPrompt) }

    notice?.let { n ->
        AlertDialog(
            onDismissRequest = vm::dismissNotice,
            title = { Text(n.title) },
            // The summary of a group of files can be longer than the screen.
            text = { Text(n.message, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                if (n.action != null) TextButton(onClick = { vm.dismissNotice(); n.action.invoke() }) { Text(n.actionLabel ?: L.t("Aceptar", "OK")) }
                else TextButton(onClick = vm::dismissNotice) { Text(L.t("Aceptar", "OK")) }
            },
            dismissButton = when {
                n.action != null -> ({ TextButton(onClick = vm::dismissNotice) { Text(L.t("Cancelar", "Cancel")) } })
                n.showDiagnostics -> ({ TextButton(onClick = { vm.dismissNotice(); vm.push(Screen.Diagnostics) }) { Text(L.t("Diagnóstico", "Diagnostics")) } })
                else -> null
            },
        )
    }
}

/** S04: asked once per managed connection without a password; kept encrypted with the Android Keystore. */
@Composable
fun PasswordDialog(p: PasswordPrompt, onOk: (String) -> Unit, onCancel: () -> Unit) {
    var pw by remember(p) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(L.t("Contraseña para ${p.conn.name}", "Password for ${p.conn.name}")) },
        text = {
            Column {
                Text(L.t("Usuario: ", "User: ") + "${p.conn.domain.ifEmpty { "" }}${if (p.conn.domain.isNotEmpty()) "\\" else ""}${p.conn.username}")
                Text(L.t("Se guardará cifrada en este dispositivo.", "It will be stored encrypted on this device."))
                p.error?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    value = pw, onValueChange = { pw = it }, singleLine = true, label = { Text(L.t("Contraseña", "Password")) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(enabled = pw.isNotEmpty(), onClick = { onOk(pw) }) { Text(L.t("Conectar", "Connect")) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(L.t("Cancelar", "Cancel")) } },
    )
}
