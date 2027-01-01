package app.shareon.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.shareon.ShareonApp
import app.shareon.core.L
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SavedCopy(val uri: Uri, val name: String?)

/** Opens a document selected in Save as and returns a user-facing message on failure. */
internal suspend fun launchSavedCopy(
    app: ShareonApp,
    copy: SavedCopy,
    lifecycle: Lifecycle,
    canLaunch: () -> Boolean,
    startActivity: (Intent) -> Unit,
): String? {
    fun audit(outcome: AuditOutcome, detail: String = "") {
        // The document belongs to another app. Keep its URI, name and path out of SIEM.
        app.auditor.record(AuditAction.EXPORT_OPEN_WITH, outcome, detail = detail)
    }

    fun exportBlock(allowed: Boolean?): String? = when (allowed) {
        true -> null
        false -> {
            audit(AuditOutcome.BLOCKED, "allow_export=false")
            L.t("Tu empresa no permite abrir archivos en otras apps", "Your organization doesn't allow opening files in other apps")
        }
        null -> {
            audit(AuditOutcome.BLOCKED, "export_policy_unavailable")
            L.t("No se pudo comprobar la política de exportación", "Couldn't check the export policy")
        }
    }

    fun unavailable(): String {
        audit(AuditOutcome.FAILURE, "saved_copy_unavailable")
        return L.t("La copia guardada ya no está disponible", "The saved copy is no longer available")
    }

    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !canLaunch()) return null
    exportBlock(app.config.reloadExportPolicy())?.let { return it }

    val uri = copy.uri
    var interrupted = false
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) interrupted = true
    }
    lifecycle.addObserver(observer)
    val (intent, currentPolicy) = try {
        val candidate = withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            try {
                if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext null
                // Some document providers return a MIME type even after the underlying file is gone.
                resolver.openAssetFileDescriptor(uri, "r")?.use { } ?: return@withContext null
                val mime = resolver.getType(uri)?.takeUnless { it.isBlank() || it == "application/octet-stream" }
                    ?: mimeOf(copy.name.orEmpty())
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    // Android may place a blocked in-task launch on top of ShareOn until the next resume.
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        if (interrupted || !canLaunch()) return null
        candidate to withContext(Dispatchers.IO) { app.config.reloadExportPolicy() }
    } finally {
        lifecycle.removeObserver(observer)
    }

    // Check focus again after reading restrictions, so Android lifecycle changes can be handled first.
    if (interrupted || !canLaunch()) return null
    // A newer refresh can withdraw permission or leave the active policy unreadable.
    val policyAtLaunch = if (currentPolicy == true) app.config.appliedExportPolicy() else currentPolicy
    exportBlock(policyAtLaunch)?.let { return it }
    if (intent == null) return unavailable()
    return try {
        startActivity(intent)
        audit(AuditOutcome.SUCCESS)
        null
    } catch (_: ActivityNotFoundException) {
        audit(AuditOutcome.FAILURE, "no_viewer")
        L.t("No hay ninguna app para abrir este archivo", "No app can open this file")
    } catch (_: SecurityException) {
        unavailable()
    }
}
