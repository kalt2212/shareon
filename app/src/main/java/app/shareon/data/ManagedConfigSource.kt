package app.shareon.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import androidx.core.content.ContextCompat
import app.shareon.core.ConfigParser
import app.shareon.core.ManagedState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reads the managed configuration (Android Enterprise "app restrictions") pushed by the MDM
 * and re-reads it live when ACTION_APPLICATION_RESTRICTIONS_CHANGED arrives.
 */
class ManagedConfigSource(private val context: Context) {

    private var hasReadPolicy = false
    private var lastReadFailed = false
    private val _state = MutableStateFlow(read()?.also { hasReadPolicy = true } ?: run {
        lastReadFailed = true
        // Until the first successful read, protect exports and screenshots.
        val defaults = ConfigParser.parse(emptyMap(), deviceName(), app.shareon.BuildConfig.VERSION_NAME)
        defaults.copy(policy = defaults.policy.copy(allowExport = false))
    })
    val state: StateFlow<ManagedState> = _state.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { reload() }
    }

    fun start() {
        // System broadcast: delivered to non-exported receivers too.
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // StateFlow can conflate transitions. The audit writer observes each validated policy under this lock.
    private var auditGeneration = 0L
    private var auditRevision = 0L
    private var restrictedRevision = 0L
    private var disabledGeneration = 0L
    private var onAuditChange: ((AuditSnapshot, AuditSnapshot) -> Unit)? = null

    @Synchronized internal fun observeAuditChanges(listener: (AuditSnapshot, AuditSnapshot) -> Unit) {
        onAuditChange = listener
    }

    internal class AuditSnapshot(
        val state: ManagedState,
        val generation: Long,
        val revision: Long,
        val restrictedRevision: Long,
        val disabledGeneration: Long,
        val readFailed: Boolean,
        val hasReadPolicy: Boolean,
    )

    @Synchronized internal fun auditSnapshot() = snapshot(_state.value)

    private fun snapshot(state: ManagedState) = AuditSnapshot(
        state, auditGeneration, auditRevision, restrictedRevision, disabledGeneration, lastReadFailed, hasReadPolicy,
    )

    @Synchronized fun reload() {
        val before = auditSnapshot()
        val next = read()
        lastReadFailed = next == null
        if (next == null) return
        val previous = before.state.policy.audit
        val audit = next.policy.audit
        val disabled = (!hasReadPolicy || previous != null) && audit == null
        val replaced = previous != null && audit != null && !previous.sameRecipient(audit)
        if (disabled || replaced) auditGeneration++
        if (disabled) disabledGeneration = auditGeneration
        if (previous != audit || !hasReadPolicy) auditRevision++
        if (audit?.includePaths == false && previous?.includePaths != false) restrictedRevision = auditRevision
        hasReadPolicy = true
        if (before.revision != auditRevision) onAuditChange?.invoke(before, snapshot(next))
        _state.value = next
    }

    /** Null means the policy could not be read, distinct from an app with no restrictions. */
    @Synchronized internal fun reloadExportPolicy(): Boolean? {
        reload()
        return appliedExportPolicy()
    }

    /** Null while the last read failed or no policy has been read yet: callers must fail closed. */
    @Synchronized internal fun appliedExportPolicy(): Boolean? =
        if (lastReadFailed || !hasReadPolicy) null else _state.value.policy.allowExport

    private fun read(): ManagedState? {
        val raw = try {
            val manager = context.getSystemService(RestrictionsManager::class.java) ?: return null
            // Android can return null on a successful read when there are no restrictions.
            bundleToMap(manager.applicationRestrictions ?: Bundle.EMPTY)
        } catch (_: RuntimeException) {
            // Binder failures and unreadable parcel data must keep the last applied state.
            return null
        }
        return ConfigParser.parse(raw, deviceName(), app.shareon.BuildConfig.VERSION_NAME)
    }

    private fun deviceName(): String =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    companion object {
        @Suppress("DEPRECATION")
        fun bundleToMap(b: Bundle): Map<String, Any?> = b.keySet().associateWith { k -> convert(b.get(k)) }

        private fun convert(v: Any?): Any? = when (v) {
            is Bundle -> bundleToMap(v)
            is Array<*> -> v.map { if (it is Parcelable) convert(it) else it }
            else -> v
        }
    }
}
