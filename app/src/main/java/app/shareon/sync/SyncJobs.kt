package app.shareon.sync

import app.shareon.core.L
import android.content.Context
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.shareon.ShareonApp
import app.shareon.core.Policy
import app.shareon.core.SmbErrors
import app.shareon.core.SyncEngine
import app.shareon.core.SyncMode
import app.shareon.core.SyncReport
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.ManagedConfigSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** A folder kept in sync between a connection and the device. */
data class SyncJob(
    val id: String,
    val connId: String,
    val remotePath: String,
    val treeUri: String,
    val localName: String,
    val mode: SyncMode,
    val periodic: Boolean,
    val lastRun: Long = 0,
    val lastSummary: String = "",
)

/** Persists sync jobs and the per-job state of the last run (kept apart: it can be large). */
class SyncJobs(private val context: Context) {
    private val prefs = context.getSharedPreferences("sync_jobs", Context.MODE_PRIVATE)
    private val states = context.getSharedPreferences("sync_state", Context.MODE_PRIVATE)
    private val _jobs = MutableStateFlow(load())
    val jobs: StateFlow<List<SyncJob>> = _jobs.asStateFlow()

    @Synchronized fun add(connId: String, remotePath: String, tree: Uri, localName: String, mode: SyncMode, periodic: Boolean): SyncJob {
        (context.applicationContext as? ShareonApp)?.let { app ->
            val connection = app.connectionById(connId) ?: error(L.t("La conexión ya no está disponible", "The connection is no longer available"))
            app.connectionRejection(connection)?.let { error(it) }
        }
        // Keep access to the folder across reboots.
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val job = SyncJob("sync-${UUID.randomUUID()}", connId, remotePath, tree.toString(), localName, mode, periodic)
        save(_jobs.value + job)
        schedule(context, _jobs.value.any { it.periodic })
        return job
    }

    @Synchronized fun remove(id: String) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        save(_jobs.value.filterNot { it.id == id })
        states.edit().remove(id).apply()
        if (_jobs.value.none { it.treeUri == job.treeUri }) runCatching {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(job.treeUri), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        schedule(context, _jobs.value.any { it.periodic })
    }

    fun removeForConnection(connId: String) = _jobs.value.filter { it.connId == connId }.forEach { remove(it.id) }

    /**
     * Runs one job now (call off the main thread). Policies are checked here, where the copy happens:
     * bringing files to shared storage is an export, sending them is an upload.
     */
    fun run(app: ShareonApp, job: SyncJob, progress: (String) -> Boolean = { true }): SyncReport = synchronized(RUN_LOCK) {
        // One sync at a time (manual and background runs on the same folder would race).
        runLocked(app, job, progress)
    }

    private fun runLocked(app: ShareonApp, job: SyncJob, progress: (String) -> Boolean): SyncReport {
        val conn = app.connectionById(job.connId) ?: error(L.t("La conexión ya no existe", "The connection no longer exists"))
        fun blocked(policy: Policy): String? {
            return when {
                app.connectionById(job.connId) != conn -> L.t("La conexión ya no está disponible", "The connection is no longer available")
                job.mode != SyncMode.UPLOAD && !policy.allowExport -> L.t("Tu empresa no permite sacar archivos de la app", "Your organization doesn't allow taking files out of the app")
                job.mode != SyncMode.DOWNLOAD && (!policy.allowUpload || conn.readOnly) -> L.t("Tu empresa no permite subir archivos", "Your organization doesn't allow uploading files")
                else -> app.connectionRejection(conn)
            }
        }
        // The local side is a folder in shared storage: bringing files there is an export, so it is audited.
        fun audit(
            outcome: AuditOutcome, detail: String,
            captured: ManagedConfigSource.AuditSnapshot = app.config.auditSnapshot(),
        ) {
            val modeAndReason = "mode=${job.mode.name.lowercase()}; $detail"
            if (outcome == AuditOutcome.BLOCKED && captured.readFailed) {
                // The policy rejection text is safe to retain. The folder identifiers are not.
                app.auditor.record(AuditAction.SYNC, outcome, detail = modeAndReason, captured = captured)
            } else {
                app.auditor.record(AuditAction.SYNC, outcome, conn, job.remotePath, job.localName,
                    detail = modeAndReason, captured = captured)
            }
        }
        val config = app.config.auditSnapshot()
        blocked(config.state.policy)?.let {
            audit(AuditOutcome.BLOCKED, it, config)
            error(it)
        }
        fun current() = _jobs.value.any { it.id == job.id && it.connId == job.connId } &&
            blocked(app.config.state.value.policy) == null
        check(current()) { L.t("La tarea de sincronización ya no está disponible", "The sync job is no longer available") }
        val tree = SafTree(context, Uri.parse(job.treeUri))
        val report = try {
            app.sessions.use(conn) { session ->
                val engine = SyncEngine(session, tree, job.mode, states.getString(job.id, null)) { current() && progress(it) }
                engine.run(job.remotePath).also { storeStateIfCurrent(job.id, engine.state(), ::current) }
            }
        } catch (e: Exception) {
            app.auditor.record(AuditAction.SYNC, AuditOutcome.FAILURE, conn, job.remotePath, job.localName,
                detail = SmbErrors.map(e).kind.name)
            throw e
        }
        val counts = "downloaded=${report.downloaded}; uploaded=${report.uploaded}; conflicts=${report.conflicts.size}; errors=${report.errors.size}"
        val failure = report.integrityFailure
        if (failure != null) {
            app.auditor.record(AuditAction.SYNC, AuditOutcome.FAILURE, conn, job.remotePath, job.localName,
                detail = "${failure.name}; $counts")
        } else {
            audit(if (report.errors.isEmpty()) AuditOutcome.SUCCESS else AuditOutcome.FAILURE, counts)
        }
        update(job.id) { it.copy(lastRun = System.currentTimeMillis(), lastSummary = report.summary) }
        return report
    }

    fun recordFailure(id: String, message: String) =
        update(id) { it.copy(lastRun = System.currentTimeMillis(), lastSummary = "Error: $message") }

    @Synchronized private fun storeStateIfCurrent(id: String, state: String, current: () -> Boolean) {
        check(current()) { L.t("La tarea o su política han cambiado", "The job or its policy changed") }
        states.edit().putString(id, state).apply()
    }

    @Synchronized private fun update(id: String, f: (SyncJob) -> SyncJob) = save(_jobs.value.map { if (it.id == id) f(it) else it })

    private fun save(list: List<SyncJob>) {
        val arr = JSONArray()
        list.forEach { j ->
            arr.put(JSONObject().apply {
                put("id", j.id); put("conn", j.connId); put("remote", j.remotePath); put("tree", j.treeUri)
                put("local", j.localName); put("mode", j.mode.name); put("periodic", j.periodic)
                put("lastRun", j.lastRun); put("last", j.lastSummary)
            })
        }
        prefs.edit().putString("jobs", arr.toString()).apply()
        _jobs.value = list
    }

    private fun load(): List<SyncJob> = runCatching {
        val arr = JSONArray(prefs.getString("jobs", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SyncJob(
                o.getString("id"), o.getString("conn"), o.optString("remote"), o.getString("tree"), o.optString("local"),
                runCatching { SyncMode.valueOf(o.getString("mode")) }.getOrDefault(SyncMode.DOWNLOAD), o.optBoolean("periodic"),
                o.optLong("lastRun"), o.optString("last"),
            )
        }
    }.getOrDefault(emptyList())

    companion object {
        private const val WORK = "shareon-sync"
        private val RUN_LOCK = Any()

        /** Every 6 hours, on unmetered networks, while the battery is not low. */
        fun schedule(context: Context, on: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!on) { wm.cancelUniqueWork(WORK); return }
            // The job has just run by hand: the first background run waits a full period.
            val req = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as ShareonApp
        app.syncJobs.jobs.value.filter { it.periodic }.forEach { job ->
            if (isStopped) return Result.retry()
            runCatching { app.syncJobs.run(app, job) { !isStopped } }
                .onFailure { app.syncJobs.recordFailure(job.id, messageOf(it)) }
        }
        return Result.success()
    }
}

/** User-facing text for a failed sync: our own checks carry Spanish messages, the rest goes through SmbErrors. */
fun messageOf(t: Throwable): String =
    (t as? IllegalStateException)?.message ?: SmbErrors.map(t).userMessage
