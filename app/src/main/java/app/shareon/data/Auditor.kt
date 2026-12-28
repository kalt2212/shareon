package app.shareon.data

import android.content.Context
import android.util.Log
import androidx.enterprise.feedback.KeyedAppState
import androidx.enterprise.feedback.KeyedAppStatesReporter
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.shareon.ShareonApp
import app.shareon.core.ManagedState
import app.shareon.core.SmbConnection
import app.shareon.core.SmbErrors
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditCodec
import app.shareon.core.audit.AuditEvent
import app.shareon.core.audit.AuditLog
import app.shareon.core.audit.AuditLog.DiscardCause
import app.shareon.core.audit.AuditOutcome
import app.shareon.core.audit.AuditSettings
import app.shareon.core.audit.AuditShipper
import app.shareon.core.audit.AuditSender
import app.shareon.core.audit.FlushResult
import app.shareon.core.audit.managedSenderFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** AndroidX binds to the DPC on its executor, after setStates has returned. */
internal fun mdmFeedbackExecutor(delegate: Executor): Executor = Executor { command ->
    delegate.execute {
        try {
            command.run()
        } catch (_: RuntimeException) {
            Log.w("ShareOnMdmFeedback", "Managed app-state feedback failed")
        }
    }
}

/**
 * Audit trail for the company's SIEM. Records only while the MDM sets audit_endpoint; events wait in a
 * persistent queue and a WorkManager job delivers them when there is network, retrying with backoff.
 * Also reports the app's state to the MDM console (Android Enterprise keyed app states).
 */
class Auditor internal constructor(
    private val app: ShareonApp,
    /** Must execute tasks serially; the default keeps disk writes off the caller's thread. */
    private val writer: Executor = Executors.newSingleThreadExecutor(),
    private val createSender: (AuditSettings) -> AuditSender = ::managedSenderFor,
    private val enqueueWork: (String, OneTimeWorkRequest) -> Unit = { name, request ->
        WorkManager.getInstance(app).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
    },
) {
    private val auditDirectory = File(app.noBackupFilesDir, "audit")
    val log = AuditLog(File(auditDirectory, "queue.jsonl"))
    private val provenance = AuditQueueProvenance(auditDirectory)
    private val prefs = app.getSharedPreferences("audit", Context.MODE_PRIVATE)
    private val auditStateLock = app.config
    private val deliveryLock = Any()
    private val pendingWrites = linkedMapOf<String, PendingWrite>()
    private val transitions = mutableListOf<AuditQueueProvenance.Transition>()
    private var transitionsLoaded = false
    private var ordinaryQueueChecked = false
    private var startupHoldUnwritten: Boolean
    private var checkRecovery = true
    private var verifiedRecoverySettings: AuditSettings? = null

    init {
        val initialConfig = app.config.auditSnapshot()
        startupHoldUnwritten = !initialConfig.hasReadPolicy && runCatching { provenance.holdRecovery() }.isFailure
    }
    private val reporter = runCatching {
        KeyedAppStatesReporter.create(app, mdmFeedbackExecutor(Executors.newSingleThreadExecutor()))
    }.getOrNull()

    data class Status(
        val queued: Int,
        val dropped: Long,
        val lastSent: Long,
        val lastError: String?,
        val lastErrorAt: Long,
        val discards: Map<DiscardCause, Long> = emptyMap(),
    )
    private val _status = MutableStateFlow(Status(0, 0, 0, null, 0))
    val status: StateFlow<Status> = _status.asStateFlow()

    init {
        app.config.observeAuditChanges(::onAuditChange)
    }

    private data class PendingWrite(
        val captured: ManagedConfigSource.AuditSnapshot,
        val configuration: AuditEvent?,
        val event: AuditEvent,
        var ready: Boolean = false,
    )

    private val settings: AuditSettings? get() = app.config.state.value.policy.audit

    internal fun record(
        action: AuditAction, outcome: AuditOutcome, conn: SmbConnection? = null,
        path: String = "", target: String = "", size: Long = -1, detail: String = "",
        captured: ManagedConfigSource.AuditSnapshot = app.config.auditSnapshot(),
    ) {
        val s = captured.state.policy.audit ?: return
        // Capture configuration first so its timestamp cannot follow the activity it explains.
        val configEvent = configEvent(captured.state)
        val event = if (captured.readFailed && outcome == AuditOutcome.BLOCKED && action in exportActions) {
            event(s, action, outcome, detail = "export_policy_unavailable")
        } else {
            event(s, action, outcome, conn, path, target, size, detail)
        }
        synchronized(auditStateLock) {
            val current = app.config.auditSnapshot()
            if (captured.generation != current.generation) {
                val cause = if (captured.generation < current.disabledGeneration) {
                    DiscardCause.AUDIT_DISABLED
                } else {
                    DiscardCause.RECIPIENT_CHANGED
                }
                enqueueTransition(cause, unwritten = 1, queue = false)
                if (synchronizeQueue() != null) refresh()
                return
            }
            pendingWrites[event.id] = PendingWrite(captured, configEvent, event)
            writer.execute {
                synchronized(auditStateLock) {
                    pendingWrites[event.id]?.ready = true
                    synchronizeQueue()?.let(::writeReadyEvents)
                }
            }
        }
    }

    /** Only consume writes that have reached the serial writer. A failed reconciliation leaves them ready for retry. */
    private fun writeReadyEvents(current: ManagedConfigSource.AuditSnapshot) {
        val currentSettings = current.state.policy.audit ?: return
        while (true) {
            val next = pendingWrites.entries.firstOrNull() ?: return
            val pending = next.value
            if (!pending.ready) return
            pendingWrites.remove(next.key)
            val captured = pending.captured
            val originalSettings = checkNotNull(captured.state.policy.audit)
            val restrict = originalSettings.includePaths &&
                (!currentSettings.includePaths || current.restrictedRevision > captured.revision)
            applyConfig(captured.state, pending.configuration)
            if (restrict) {
                append(restrictAuditPaths(pending.event), originalSettings.copy(includePaths = false))
            } else {
                append(pending.event, originalSettings)
            }
        }
    }

    private fun event(
        s: AuditSettings, action: AuditAction, outcome: AuditOutcome, conn: SmbConnection? = null,
        path: String = "", target: String = "", size: Long = -1, detail: String = "",
    ): AuditEvent {
        fun p(v: String) = if (s.includePaths) v else AuditSettings.hashPath(v)
        return AuditEvent(
            id = UUID.randomUUID().toString(), time = System.currentTimeMillis(), action = action, outcome = outcome, identity = s.identity,
            connectionId = conn?.id.orEmpty(), connectionName = conn?.name.orEmpty(), protocol = conn?.protocol?.key.orEmpty(),
            host = conn?.host.orEmpty(), share = conn?.share.orEmpty(), path = p(path), target = p(target), size = size,
            detail = SmbErrors.scrub(detail).take(500),
        ).withSafeDetail()
    }

    private fun configEvent(m: ManagedState, discardedPending: Int = 0) = m.policy.audit?.let { s ->
        val discarded = if (discardedPending > 0) "; discarded_pending=$discardedPending" else ""
        event(s, AuditAction.CONFIG_APPLIED, AuditOutcome.SUCCESS,
            detail = "config_version=${m.policy.configVersion}; connections=${m.connections.size}; warnings=${m.warnings.size}$discarded")
    }

    private fun append(e: AuditEvent, settings: AuditSettings, requireProof: Boolean = false): Boolean {
        val proof = provenance.proof(settings, e)
        if (proof == null || verifiedRecoverySettings != settings) verifiedRecoverySettings = null
        if (proof == null && requireProof) {
            queueError("Could not sign audit recovery report")
            return false
        }
        try {
            log.append(e, proof)
        } catch (_: IOException) {
            runCatching { log.dropped++ }
            queueError("Could not write audit event")
            return false
        }
        if (proof == null) queueError("Could not sign audit event") else refresh()
        schedule()
        return true
    }

    private fun clearActivity(preserveOperationalDrops: Boolean = false): Boolean {
        if (!log.clear(preserveDropped = preserveOperationalDrops)) {
            queueError(QUEUE_CLEAR_ERROR)
            scheduleRetry(settings)
            return false
        }
        prefs.edit().remove("last_error").remove("last_config").apply()
        return true
    }

    private fun onAuditChange(before: ManagedConfigSource.AuditSnapshot, after: ManagedConfigSource.AuditSnapshot) {
        val cause = when {
            after.generation != before.generation -> {
                if (after.state.policy.audit == null) DiscardCause.AUDIT_DISABLED else DiscardCause.RECIPIENT_CHANGED
            }
            before.state.policy.audit?.includePaths == true && after.state.policy.audit?.includePaths == false ->
                DiscardCause.UNVERIFIED
            else -> return
        }
        val superseded = pendingWrites.filterValues { it.captured.generation != after.generation }
        pendingWrites.keys.removeAll(superseded.keys)
        enqueueTransition(cause, superseded.size)
        // Process before publishing the new policy so a rapid return cannot reuse the old queue.
        try {
            applyTransitions(after.state.policy.audit)
            refreshStatus(after.state)
        } catch (_: IOException) {
            queueError("Could not apply audit policy transition")
            scheduleRetry(after.state.policy.audit)
        }
    }

    private fun enqueueTransition(cause: DiscardCause, unwritten: Int, queue: Boolean = true) {
        transitions += AuditQueueProvenance.Transition(UUID.randomUUID().toString(), cause, unwritten, queue)
    }

    private fun applyTransitions(settings: AuditSettings?) {
        if (!transitionsLoaded) {
            transitions.addAll(0, provenance.readTransitions())
            transitionsLoaded = true
        }
        if (transitions.isEmpty()) return
        provenance.storeTransitions(transitions)
        while (transitions.isNotEmpty()) {
            val transition = transitions.first()
            val purging = transition.queue && transition.cause != DiscardCause.UNVERIFIED
            val replacing = purging && transition.cause == DiscardCause.RECIPIENT_CHANGED
            val restricting = transition.queue && transition.cause == DiscardCause.UNVERIFIED && settings != null
            if (restricting) storeStartupHold()
            // A queued privacy transition can purge held rows once audit is disabled.
            val held = if (transition.queue) provenance.readRecovery() else null
            val pending = if (transition.queue) log.recoverySize() else 0
            val restrictedSettings = settings?.copy(includePaths = false)
            // Check the whole held queue before per-row review can turn a mixed queue into a verified one.
            val discardHeld = held?.count == 0 && pending > 0 &&
                (replacing || (restricting && !provenance.matches(checkNotNull(restrictedSettings), log)))
            val heldDiscard = if (discardHeld) {
                AuditQueueProvenance.Recovery(pending, transition.id).also(provenance::storeRecovery)
            } else {
                held
            }
            val pendingPurge = restricting && heldDiscard != null && heldDiscard.count > 0
            val reportWritten = pendingPurge && log.containsEvent(checkNotNull(heldDiscard).reportId)
            val review: (AuditLog.Entry) -> AuditLog.Entry? = when {
                !transition.queue || reportWritten -> { entry -> entry }
                pendingPurge -> { _ -> null }
                restricting && pending > 0 -> provenance.review(checkNotNull(restrictedSettings))
                else -> { _ -> null }
            }
            log.reconcile(transition.cause, transition.unwritten, transition.id,
                recoveryId = if (reportWritten) null else recoveryIdForPendingPurge(heldDiscard), review = review)
            if (purging) {
                prefs.edit().remove("last_error").remove("last_config").apply()
                if (replacing && heldDiscard?.count?.let { it > 0 } == true) {
                    checkRecovery = true
                    verifiedRecoverySettings = null
                } else {
                    finishRecovery()
                }
            }
            provenance.storeTransitions(transitions.drop(1))
            transitions.removeAt(0)
        }
    }

    /** Called only while holding auditStateLock, also at the start of a flush. */
    private fun synchronizeQueue(verifyDelivery: Boolean = false): ManagedConfigSource.AuditSnapshot? {
        val current = app.config.auditSnapshot()
        try {
            if (!current.hasReadPolicy) {
                recoverQueue(current, verifyDelivery)
                return current
            }
            val settings = current.state.policy.audit
            applyTransitions(settings)
            if (!recoverQueue(current, verifyDelivery)) {
                scheduleRetry(settings)
                return null
            }
            if ((!ordinaryQueueChecked || verifyDelivery) && log.recoverySize() > 0) {
                val cause = if (settings == null) DiscardCause.AUDIT_DISABLED else DiscardCause.UNVERIFIED
                val review = settings?.let(provenance::review) ?: { _: AuditLog.Entry -> null }
                log.reconcile(cause, review = review)
                ordinaryQueueChecked = true
            }
        } catch (_: IOException) {
            queueError("Could not verify or update audit queue")
            scheduleRetry(current.state.policy.audit)
            return null
        }
        return current
    }

    /** The report ID makes a discard retryable across crashes without repeating its count. */
    private fun recoverQueue(current: ManagedConfigSource.AuditSnapshot, verifyDelivery: Boolean): Boolean {
        if (!checkRecovery) return true
        storeStartupHold()
        val saved = provenance.readRecovery()
        if (saved == null) {
            checkRecovery = false
            return true
        }
        if (!current.hasReadPolicy) return true
        val settings = current.state.policy.audit
        if (settings == null) {
            log.reconcile(DiscardCause.AUDIT_DISABLED, recoveryId = recoveryIdForPendingPurge(saved)) { null }
            if (!clearActivity()) return false
        } else {
            val pending = log.recoverySize()
            val matches = pending > 0 &&
                ((!verifyDelivery && verifiedRecoverySettings == settings) || provenance.matches(settings, log))
            if (saved.count == 0 && matches) {
                // Verification alone does not release the hold. A policy change can still precede delivery.
                verifiedRecoverySettings = settings
                return true
            }
            if (saved.count > 0 || (pending > 0 && !matches)) {
                val discard = if (saved.count > 0) saved else AuditQueueProvenance.Recovery(pending, UUID.randomUUID().toString()).also {
                    provenance.storeRecovery(it)
                }
                if (!matches || !log.containsEvent(discard.reportId)) {
                    if (!clearActivity(preserveOperationalDrops = true)) return false
                    log.countRecoveryDiscards(discard.reportId, discard.count)
                    val report = checkNotNull(configEvent(current.state, discardedPending = discard.count)).copy(id = discard.reportId)
                    if (!append(report, settings, requireProof = true)) return false
                    prefs.edit().putString("last_config", configFingerprint(current.state)).apply()
                } else {
                    log.countRecoveryDiscards(discard.reportId, discard.count)
                }
            }
        }
        finishRecovery()
        return true
    }

    private fun storeStartupHold() {
        if (startupHoldUnwritten) {
            provenance.holdRecovery()
            startupHoldUnwritten = false
        }
    }

    /** Commit the recovery ID with the purge when these rows still carry its pending count. */
    private fun recoveryIdForPendingPurge(saved: AuditQueueProvenance.Recovery?): String? =
        saved?.takeIf { it.count > 0 && log.recoverySize() > 0 }?.reportId

    private fun finishRecovery() {
        // A later disable can finish recovery after its purge but before its original count was saved.
        provenance.readRecovery()?.takeIf { it.count > 0 }?.let {
            log.countRecoveryDiscards(it.reportId, it.count)
        }
        provenance.finishRecovery()
        startupHoldUnwritten = false
        checkRecovery = false
        verifiedRecoverySettings = null
    }

    private fun configFingerprint(m: ManagedState) = m.rawMasked.toString().hashCode().toString()

    /** Runs inline on the writer: never re-enqueue CONFIG_APPLIED behind an already queued activity. */
    private fun applyConfig(m: ManagedState, configEvent: AuditEvent?) {
        val settings = m.policy.audit
        if (settings == null) {
            clearActivity()
        } else {
            val fingerprint = configFingerprint(m)
            if (prefs.getString("last_config", null) != fingerprint) {
                if (append(checkNotNull(configEvent), settings)) {
                    prefs.edit().putString("last_config", fingerprint).apply()
                }
            }
            if (log.size() > 0) schedule()
        }
        refresh()
    }

    /** A delayed callback cannot roll back the configuration already captured by a newer activity. */
    fun onConfig(m: ManagedState) {
        val configEvent = configEvent(m)
        writer.execute {
            synchronized(auditStateLock) {
                val current = synchronizeQueue() ?: return@synchronized
                writeReadyEvents(current)
                if (m == current.state) {
                    if (current.hasReadPolicy) applyConfig(m, configEvent)
                    else refresh()
                }
            }
        }
    }

    /** Asks for a delivery soon (when there is network). Cheap: one pending job at most. */
    fun schedule(delaySeconds: Long = 5) {
        if (settings == null) return
        runCatching {
            val req = OneTimeWorkRequestBuilder<AuditWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            enqueueWork(WORK, req)
        }
    }

    private fun scheduleRetry(settings: AuditSettings?) {
        if (settings != null) {
            schedule()
        } else {
            // Local cleanup must run even when delivery has no endpoint or network.
            runCatching {
                val request = OneTimeWorkRequestBuilder<AuditReconciliationWorker>()
                    .setInitialDelay(5, TimeUnit.SECONDS)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
                enqueueWork(RECONCILIATION_WORK, request)
            }
        }
    }

    internal fun reconcileNow(): Boolean = synchronized(auditStateLock) {
        val current = synchronizeQueue(verifyDelivery = true) ?: return@synchronized false
        if (!current.hasReadPolicy) return@synchronized false
        if (current.state.policy.audit == null && !clearActivity()) return@synchronized false
        refresh()
        if (current.state.policy.audit != null) schedule()
        true
    }

    /** Delivers now, on the calling (background) thread. */
    fun flushNow(): FlushResult = synchronized(deliveryLock) { flushQueue() }

    private fun flushQueue(): FlushResult {
        val (captured, verifyBatch) = synchronized(auditStateLock) {
            val current = synchronizeQueue(verifyDelivery = true)
                ?: return FlushResult(0, status.value.queued, status.value.lastError ?: QUEUE_CLEAR_ERROR)
            val settings = current.state.policy.audit
            if (settings == null) {
                if (current.hasReadPolicy && !clearActivity()) return FlushResult(0, log.size(), QUEUE_CLEAR_ERROR)
                return FlushResult(0, 0, if (refreshStatus(current.state)) null else status.value.lastError)
            }
            writeReadyEvents(current)
            if (log.size() == 0) {
                return FlushResult(0, 0, if (refreshStatus(current.state)) null else status.value.lastError)
            }
            val verify = try {
                provenance.verifier(settings)
            } catch (_: IOException) {
                queueError("Could not verify audit batch provenance")
                return FlushResult(0, status.value.queued, status.value.lastError)
            }
            current to verify
        }
        val s = captured.state.policy.audit ?: return FlushResult(0, 0, null)
        val sender = createSender(s)
        val guardedSender = AuditSender { events ->
            val current = app.config.auditSnapshot()
            if (current.revision != captured.revision) {
                throw IOException("Audit configuration changed; retry")
            }
            sender.send(events)
        }
        // Check before each batch; an old flush must not consume new-generation events through its old sender.
        val r = AuditShipper.flush(log, guardedSender, verify = verifyBatch)
        return synchronized(auditStateLock) {
            val current = synchronizeQueue()
                ?: return@synchronized r.copy(remaining = status.value.queued, error = status.value.lastError ?: QUEUE_CLEAR_ERROR)
            if (current.revision == captured.revision) {
                prefs.edit().apply {
                    if (r.sent > 0) putLong("last_sent", System.currentTimeMillis())
                    if (r.error != null) putString("last_error", r.error).putLong("last_error_at", System.currentTimeMillis()) else remove("last_error")
                }.apply()
            }
            val refreshed = refreshStatus(current.state)
            r.copy(remaining = status.value.queued, error = if (refreshed) r.error else status.value.lastError)
        }
    }

    fun refresh() {
        refreshStatus(app.config.state.value)
    }

    private fun refreshStatus(state: ManagedState, queueFailure: String? = null): Boolean {
        val st = try {
            val discards = log.discardCounts()
            val queued = log.size()
            val dropped = log.dropped + discards.values.sum()
            Status(queued, dropped, prefs.getLong("last_sent", 0), prefs.getString("last_error", null),
                prefs.getLong("last_error_at", 0), discards)
        } catch (_: IOException) {
            val message = queueFailure ?: QUEUE_STATUS_ERROR
            val time = System.currentTimeMillis()
            _status.value = _status.value.copy(lastError = message, lastErrorAt = time)
            if (state.policy.audit != null) {
                reportToMdm(state) {
                    listOf(keyedState("audit_delivery", true, "No se puede leer la cola de auditoría", "queue_status=unavailable"))
                }
            }
            return false
        }
        _status.value = st
        reportToMdm(state) { mdmStates(state, st) }
        return true
    }

    private fun queueError(message: String) {
        prefs.edit().putString("last_error", message).putLong("last_error_at", System.currentTimeMillis()).apply()
        refreshStatus(app.config.state.value, message)
    }

    /** Keyed app states: shown by Android Enterprise EMMs (Intune, Workspace ONE, Applivery...) per device. */
    private fun reportToMdm(m: ManagedState, states: () -> List<KeyedAppState>) {
        val r = reporter ?: return
        if (!m.isManaged) return
        runCatching { r.setStates(states(), null) }
    }

    private fun keyedState(key: String, error: Boolean, message: String, data: String) = KeyedAppState.builder().setKey(key)
        .setSeverity(if (error) KeyedAppState.SEVERITY_ERROR else KeyedAppState.SEVERITY_INFO)
        .setMessage(message.take(KeyedAppState.getMaxMessageLength())).setData(data.take(KeyedAppState.getMaxDataLength())).build()

    /** What [reportToMdm] sends; separate so the severities can be tested without an EMM on the other side. */
    internal fun mdmStates(m: ManagedState, st: Status): List<KeyedAppState> {
        return buildList {
            add(keyedState("config", false, "Configuración aplicada: ${m.connections.size} conexiones gestionadas", m.policy.configVersion))
            add(keyedState("config_warnings", m.warnings.isNotEmpty(), m.warnings.joinToString(" | ").ifEmpty { "Sin avisos" }, m.warnings.size.toString()))
            m.policy.audit?.let { a ->
                val failing = st.lastError != null
                val otherDrops = st.dropped - st.discards.values.sum()
                val discards = DiscardCause.entries.joinToString("") { ";${it.key}=${st.discards[it] ?: 0}" }
                add(keyedState("audit_delivery", failing || otherDrops > 0,
                    when {
                        failing -> "No se pueden entregar los eventos a ${a.host}: ${st.lastError}"
                        st.dropped > 0 -> "Se han descartado ${st.dropped} eventos de auditoría"
                        else -> "Auditoría hacia ${a.host} al día"
                    },
                    "queued=${st.queued};dropped=${st.dropped};operational_dropped=$otherDrops;last_sent=${if (st.lastSent > 0) AuditCodec.isoTime(st.lastSent) else ""}$discards"))
            }
        }
    }

    companion object {
        private const val WORK = "shareon-audit"
        private const val RECONCILIATION_WORK = "shareon-audit-reconcile"
        private const val QUEUE_STATUS_ERROR = "Could not read audit queue status"
        private const val QUEUE_CLEAR_ERROR = "Could not clear previous audit queue"
        private val exportActions = setOf(
            AuditAction.EXPORT_OPEN_WITH, AuditAction.EXPORT_SHARE, AuditAction.EXPORT_SAVE,
        )
    }
}

class AuditWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as ShareonApp
        val r = withContext(Dispatchers.IO) { app.auditor.flushNow() }
        return if (r.error == null) Result.success() else Result.retry()
    }
}

class AuditReconciliationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as ShareonApp
        val reconciled = withContext(Dispatchers.IO) { app.auditor.reconcileNow() }
        return if (reconciled) Result.success() else Result.retry()
    }
}
