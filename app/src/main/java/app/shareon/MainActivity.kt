package app.shareon

import app.shareon.core.L
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.shareon.ui.AppViewModel
import app.shareon.ui.LockScreen
import app.shareon.ui.Root
import app.shareon.ui.ShareonTheme
import app.shareon.ui.launchSavedCopy
import app.shareon.ui.mimeOf
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : FragmentActivity() {
    private val vm: AppViewModel by viewModels()
    private val lockMessage = mutableStateOf<String?>(null)
    private var prompting = false

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) { vm.onBackgrounded() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        googleConsentAttempt = savedInstanceState?.getString("oauth_google_attempt")
        ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
        lifecycleScope.launch {
            vm.managed.collect { managed ->
                // Protect screenshots, recordings and Recents as soon as the policy is available.
                val secure = !managed.policy.allowExport || managed.policy.requireAppLock
                if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        setContent {
            ShareonTheme {
                val locked by vm.locked.collectAsState()
                val effect by vm.effect.collectAsState()
                val exportDestination by vm.exportDestination.collectAsState()
                val savedCopy by vm.savedCopyToOpen.collectAsState()
                LaunchedEffect(effect) {
                    val pending = effect ?: return@LaunchedEffect
                    try {
                        handle(pending)
                    } finally {
                        vm.consumeEffect(pending)
                    }
                }
                LaunchedEffect(exportDestination) {
                    val name = exportDestination ?: return@LaunchedEffect
                    if (vm.claimExportDestination(name)) pickExportDestination(name)
                }
                LaunchedEffect(savedCopy) {
                    val pending = savedCopy ?: return@LaunchedEffect
                    val stillUnlocked = vm.savedCopyUnlockCheck()
                    try {
                        launchSavedCopy(
                            application as ShareonApp, pending,
                            lifecycle = lifecycle,
                            canLaunch = { hasWindowFocus() && stillUnlocked() },
                            startActivity = ::startActivity,
                        )?.let(vm::toast)
                    } finally {
                        vm.consumeSavedCopy(pending)
                    }
                }
                if (locked) LockScreen(lockMessage.value, ::authenticate) else Root(vm, onExit = ::finish)
            }
        }
    }

    override fun onPause() {
        vm.cancelSavedCopyOpen()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        (application as ShareonApp).config.reload()   // pick up changes made while we were stopped
        (application as ShareonApp).auditor.let { if (it.status.value.queued > 0) it.schedule() }   // events left from offline time
        // The lock screen may have been composed while we were in the background: ask now that we can.
        if (vm.locked.value) authenticate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        googleConsentAttempt?.let { outState.putString("oauth_google_attempt", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
        super.onDestroy()
    }

    /** S07: biometrics with device PIN/pattern fallback. */
    private fun authenticate() {
        // BiometricPrompt silently refuses to start after onSaveInstanceState (app in the background); a refused
        // start would leave [prompting] stuck and the Unlock button dead. onResume asks again.
        if (prompting || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val authenticators = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        when (BiometricManager.from(this).canAuthenticate(authenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {}
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                lockMessage.value = L.t("Configura un bloqueo de pantalla (PIN, patrón o huella) para usar la app.", "Set up a screen lock (PIN, pattern or fingerprint) to use the app."); return
            }
            else -> { lockMessage.value = L.t("Este dispositivo no permite el bloqueo de la app.", "This device doesn't support app lock."); return }
        }
        prompting = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false; lockMessage.value = null; vm.onUnlocked()
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                prompting = false
                // Cancelled by the system because we went to the background: ask again once we are back in front.
                if (code == BiometricPrompt.ERROR_CANCELED) {
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) authenticate()
                    return
                }
                lockMessage.value = msg.toString()
            }
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(L.t("Desbloquear Shareon", "Unlock Shareon"))
                .setSubtitle(L.t("Identifícate para ver tus carpetas", "Verify your identity to see your folders"))
                .setAllowedAuthenticators(authenticators)
                .build()
        )
    }

    /** Google's consent screen, when Play services needs the user. */
    private var googleConsentAttempt: String? = null
    private val saveDocument = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        vm.finishDownloadTo(uri)
    }

    /** Registered here and not in the browser screen, which is gone while the app lock is showing. */
    private val downloadFolder = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        vm.finishDownloadAll(uri)
    }

    private fun pickExportDestination(name: String) {
        val config = (application as ShareonApp).config.auditSnapshot()
        if (!config.state.policy.allowExport || vm.locked.value) {
            vm.finishDownloadTo(null)
            vm.toast(L.t("No se puede guardar el documento", "Can't save the document"))
            return
        }
        runCatching { saveDocument.launch(name) }.onFailure {
            vm.finishDownloadTo(null)
            vm.toast(L.t("No se puede abrir el selector de archivos", "Can't open the file picker"))
        }
    }
    private val googleConsent = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val id = googleConsentAttempt ?: return@registerForActivityResult
        googleConsentAttempt = null
        val r = runCatching { com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(res.data) }
        vm.onGoogleAuthorized(id, r.getOrNull()?.accessToken, r.exceptionOrNull())
    }

    private fun handle(e: AppViewModel.Effect) {
        when (e) {
            is AppViewModel.Effect.OpenUrl -> {
                if (e.oauthAttempt != null && !vm.isBrowserAttemptCurrent(e.oauthAttempt)) return
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(e.url))) }
                catch (_: ActivityNotFoundException) { vm.toast(L.t("No hay ningún navegador instalado", "No browser installed")) }
                return
            }
            // The policy is checked before asking and again for each file (see finishDownloadAll).
            AppViewModel.Effect.PickDownloadFolder -> {
                runCatching { downloadFolder.launch(null) }.onFailure {
                    vm.finishDownloadAll(null)
                    vm.toast(L.t("No se puede abrir el selector de archivos", "Can't open the file picker"))
                }
                return
            }
            is AppViewModel.Effect.GoogleAuthorize -> {
                if (!vm.isGoogleAttemptCurrent(e.attemptId)) return
                com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(app.shareon.data.GoogleTokens.request(e.email))
                    .addOnSuccessListener { r ->
                        if (!vm.isGoogleAttemptCurrent(e.attemptId)) return@addOnSuccessListener
                        val pi = r.pendingIntent
                        if (r.hasResolution() && pi != null) {
                            // The shared ActivityResult launcher may have only one OS result outstanding.
                            if (googleConsentAttempt != null) {
                                vm.onGoogleAuthorized(e.attemptId, null, IllegalStateException("Authorization already pending"))
                            } else {
                                googleConsentAttempt = e.attemptId
                                runCatching { googleConsent.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build()) }
                                    .onFailure { googleConsentAttempt = null; vm.onGoogleAuthorized(e.attemptId, null, it) }
                            }
                        } else vm.onGoogleAuthorized(e.attemptId, r.accessToken, null)
                    }
                    .addOnFailureListener { vm.onGoogleAuthorized(e.attemptId, null, it) }
                return
            }
            else -> {}
        }
        val app = application as ShareonApp
        val config = app.config.auditSnapshot()
        if (!config.state.policy.allowExport) {
            // Policy may have changed since the ViewModel queued the effect.
            if (config.readFailed) {
                val action = when (e) {
                    is AppViewModel.Effect.OpenExternal -> AuditAction.EXPORT_OPEN_WITH
                    is AppViewModel.Effect.Share -> AuditAction.EXPORT_SHARE
                    else -> return
                }
                app.auditor.record(action, AuditOutcome.BLOCKED, captured = config)
            }
            return
        }
        when (e) {
            is AppViewModel.Effect.OpenExternal -> launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri(e.file), mimeOf(e.name)), L.t("Abrir con", "Open with"))
            is AppViewModel.Effect.Share -> launch(
                Intent(Intent.ACTION_SEND).setType(mimeOf(e.name)).putExtra(Intent.EXTRA_STREAM, uri(e.file)), L.t("Compartir", "Share"),
            )
            else -> {}
        }
    }

    private fun uri(f: File) = FileProvider.getUriForFile(this, "$packageName.files", f)

    private fun launch(i: Intent, title: String) {
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, title)) }
        catch (_: ActivityNotFoundException) { vm.toast(L.t("No hay ninguna app para abrir este archivo", "No app can open this file")) }
    }
}
