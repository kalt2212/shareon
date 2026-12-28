package app.shareon

import android.content.Context
import android.content.RestrictionsManager
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.*
import app.shareon.core.audit.*
import app.shareon.data.Auditor
import app.shareon.sync.SafTree
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class FtpSyncTest {
    @get:org.junit.Rule val case = org.junit.rules.TestName()
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val previous = "contenido previo del servidor\n"
    private val previousHash = "aaf5c0e4cdfaf1503fdbdb50891cc0c96bb4c990104c11278e9da4d00e7a652a"
    private val limits = listOf(8077312, 7864320, 7880704, 7962624, 8060928)

    @Test fun partialUploadKeepsFourSuccessesAndOneError() =
        batch(SyncMode.UPLOAD, size = 1024, cuts = listOf(1024, 1024, 7, 1024, 1024), partial = true)
    @Test fun partialDownloadKeepsFourSuccessesAndOneError() =
        batch(SyncMode.DOWNLOAD, down = true, size = 1024, cuts = listOf(1024, 1024, 7, 1024, 1024), partial = true)
    @Test fun refusedStorDoesNotPoisonNextSyncFile() =
        batch(SyncMode.UPLOAD, size = 1024, cuts = listOf(1024, 1024), refused = true)
    @Test fun staleListDoesNotBecomeAFalseBaseline() =
        batch(SyncMode.DOWNLOAD, down = true, size = 1024, cuts = listOf(1024), stale = true)

    @Test fun ajenaUpload() = batch(SyncMode.UPLOAD)
    @Test fun ajenaBothUpload() = batch(SyncMode.BOTH)
    @Test fun ajenaDownload() = batch(SyncMode.DOWNLOAD, down = true)
    @Test fun ajenaBothDownload() = batch(SyncMode.BOTH, down = true)
    @Test fun ftpUpload() = batch(SyncMode.UPLOAD, tls = false)
    @Test fun ftpDownload() = batch(SyncMode.DOWNLOAD, down = true, tls = false)
    @Test fun ftpBothUpload() = batch(SyncMode.BOTH, tls = false)
    @Test fun ftpBothDownload() = batch(SyncMode.BOTH, down = true, tls = false)
    @Test fun missingUpload() = batch(SyncMode.UPLOAD, missing = true)
    @Test fun missingDownload() = batch(SyncMode.DOWNLOAD, down = true, missing = true)
    @Test fun short200000to0() = batch(SyncMode.UPLOAD, size = 200000, cuts = listOf(0))
    @Test fun short200000to16384() = batch(SyncMode.UPLOAD, size = 200000, cuts = listOf(16384))
    @Test fun short16384to0() = batch(SyncMode.UPLOAD, size = 16384, cuts = listOf(0))
    @Test fun emptyFileIsAValidUpload() = batch(SyncMode.UPLOAD, size = 0, cuts = listOf(0))
    @Test fun shortSafStage() = batch(SyncMode.DOWNLOAD, down = true, size = 1024, cuts = listOf(1024), truncateStage = true)
    @Test fun ftpMissingUpload() = batch(SyncMode.UPLOAD, tls = false, missing = true, size = 1024, cuts = listOf(1024))
    @Test fun ftpMissingDownload() = batch(SyncMode.DOWNLOAD, down = true, tls = false, missing = true, size = 1024, cuts = listOf(1024))
    @Test fun unequalUpload() = batch(SyncMode.UPLOAD, damaged = true)
    @Test fun unequalDownload() = batch(SyncMode.DOWNLOAD, damaged = true)
    @Test fun unequalBoth() = batch(SyncMode.BOTH, damaged = true)

    private fun batch(mode: SyncMode, down: Boolean = false, tls: Boolean = true, missing: Boolean = false,
                      size: Int = 8388608, cuts: List<Int> = limits, damaged: Boolean = false, truncateStage: Boolean = false,
                      partial: Boolean = false, refused: Boolean = false, stale: Boolean = false) {
        L.es = false
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        val auditor = Auditor(app, Executor { it.run() }, enqueueWork = { _, _ -> })
        ReflectionHelpers.setField(app, "auditor", auditor)
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(Bundle().apply {
            putString("audit_endpoint", "https://siem.invalid/events")
            putBoolean("audit_include_paths", false)
        })
        app.config.reload()
        val provider = SyncSafTest.ProjectDocuments(File(app.cacheDir, "docs").apply { mkdirs() })
        provider.truncateStage = truncateStage
        val info = ProviderInfo().apply {
            authority = "app.shareon.synthetic.ftp"; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission
        }
        provider.attachInfo(app, info)
        val bridge = SyncSafTest.LegacyQueryBridge(provider).apply { attachInfo(app, info) }
        ShadowContentResolver.registerProviderInternal(info.authority, bridge)
        val uri = DocumentsContract.buildTreeDocumentUri(info.authority, "root")
        val tree = SafTree(app, uri)
        val listing = if (stale) "-rw-r--r-- 1 user group 30 Dec 14 17:00 NAME_MARK" else null
        FtpStorageServer(if (tls) "TLSv1.3" else null, cuts, missing, slow = tls && size == 8388608,
            rejectFirstStore = refused, listing = listing, unixList = stale).use { server ->
            server.open().use { remote ->
                val conn = remote.conn.copy(managed = false)
                app.local.upsert(conn)
                val pool = ReflectionHelpers.getField<MutableMap<String, RemoteSession>>(app.sessions, "sessions")
                pool[conn.id] = object : RemoteSession by remote { override val conn = conn }
                val job = app.syncJobs.add(conn.id, "PATH_MARK", uri, "NAME_MARK", mode, false)
                val states = app.getSharedPreferences("sync_state", Context.MODE_PRIVATE)
                val empty = object : RemoteSession by remote {
                    override fun list(path: String) = emptyList<RemoteEntry>()
                }
                val seed = SyncEngine(empty, tree, mode, null)
                seed.run(job.remotePath)
                // For stale LIST seed a real baseline with unchanged timestamps and an old length.
                val state = JSONObject(seed.state())
                val names = cuts.indices.map { if (cuts.size == 1) "NAME_MARK" else "sync-${it+1}.bin" }
                val existing = names[minOf(2, names.lastIndex)]
                for ((i, name) in names.withIndex()) {
                    val file = File(server.root, name)
                    if (down || damaged || name == existing) file.writeText(previous)
                    if (!down || damaged || name == existing) provider.put(name, previous)
                    val source = if (down) file else provider.file(name)
                    source.outputStream().use { out ->
                        val block = ByteArray(16384) { (it + i).toByte() }
                        var left = size
                        while (left > 0) { out.write(block, 0, minOf(left, block.size)); left -= block.size }
                    }
                    if (damaged) {
                        java.io.RandomAccessFile(file, "rw").use { it.setLength(cuts[i].toLong()) }
                        state.getJSONObject("files").put(name, org.json.JSONArray("[${cuts[i]},${remote.stat(name).modifiedMillis},$size,1000]"))
                    } else if (name == existing) {
                        val time = remote.stat(name).modifiedMillis
                        state.getJSONObject("files").put(name, org.json.JSONArray("[30,$time,30,1000]"))
                    }
                }
                states.edit().putString(job.id, state.toString()).commit()
                fun snapshot() = provider.names().associateWith { provider.file(it).digest() } to
                    server.root.listFiles()!!.associate { it.name to it.digest() }
                val before = snapshot()
                println("case=${case.methodName} before=$before")
                if (!damaged) assertEquals(previousHash, (if (down) before.first else before.second)[existing])
                val queue = File(app.noBackupFilesDir, "audit/queue.jsonl")
                if (stale) {
                    val report = app.syncJobs.run(app, job)
                    assertEquals(1, report.downloaded)
                    assertEquals(File(server.root, existing).digest(), provider.file(existing).digest())
                    val saved = JSONObject(states.getString(job.id, null)!!).getJSONObject("files").getJSONArray(existing)
                    assertEquals(1024L, saved.getLong(0))
                    assertEquals(1024L, saved.getLong(2))
                    assertEquals(0, app.syncJobs.run(app, job).downloaded)
                    return
                }
                if (refused) {
                    val report = app.syncJobs.run(app, job)
                    assertEquals(1, report.errors.size)
                    assertEquals(1, report.uploaded)
                    assertFalse(File(server.root, names.first()).exists())
                    assertEquals(provider.file(existing).digest(), File(server.root, existing).digest())
                    val saved = JSONObject(states.getString(job.id, null)!!).getJSONObject("files")
                    assertFalse(saved.has(names.first()))
                    assertEquals(1024L, saved.getJSONArray(existing).getLong(0))
                    return
                }
                if (partial) {
                    val report = app.syncJobs.run(app, job)
                    assertEquals(1, report.errors.size)
                    assertEquals(if (down) 4 else 0, report.downloaded)
                    assertEquals(if (down) 0 else 4, report.uploaded)
                    val saved = JSONObject(states.getString(job.id, null)!!).getJSONObject("files")
                    for (name in names) {
                        val target = if (down) provider.file(name) else File(server.root, name)
                        if (name == existing) {
                            assertEquals(previousHash, target.digest())
                            assertEquals(state.getJSONObject("files").getJSONArray(name).toString(), saved.getJSONArray(name).toString())
                        } else {
                            assertEquals(provider.file(name).digest(), File(server.root, name).digest())
                            assertEquals(1024L, saved.getJSONArray(name).getLong(0))
                            assertEquals(1024L, saved.getJSONArray(name).getLong(2))
                        }
                    }
                    val event = AuditLog(queue).peek(20).single { it.action == AuditAction.SYNC }
                    val detail = if (down) "SIZE_MISMATCH; downloaded=4; uploaded=0; conflicts=0; errors=1"
                        else "SIZE_MISMATCH; downloaded=0; uploaded=4; conflicts=0; errors=1"
                    assertEquals(AuditOutcome.FAILURE, event.outcome)
                    assertEquals(detail, event.detail)
                    checkFtpAudit(queue, event, detail, case.methodName, names = names)
                    return
                }
                if (size == 0) {
                    val report = app.syncJobs.run(app, job)
                    assertEquals(1, report.uploaded)
                    assertTrue(report.errors.isEmpty())
                    assertEquals(listOf(0L), server.transfers)
                    assertEquals(provider.file(existing).digest(), File(server.root, existing).digest())
                    val saved = JSONObject(states.getString(job.id, null)!!).getJSONObject("files").getJSONArray(existing)
                    assertEquals(0L, saved.getLong(0))
                    assertEquals(0L, saved.getLong(2))
                    assertEquals(AuditOutcome.SUCCESS, AuditLog(queue).peek(20).single { it.action == AuditAction.SYNC }.outcome)
                    return
                }
                val runs = List(2) {
                    val report = app.syncJobs.run(app, job)
                    val saved = states.getString(job.id, null)
                    println("audit=" + auditor.log.peek(20).filter { it.action == AuditAction.SYNC }.map { it.outcome to it.detail })
                    println("case=${case.methodName} mode=$mode down=$down run=$it ${report.summary} saved=$saved hashes=${snapshot()}")
                    Triple(report, saved, snapshot())
                }
                for ((report, saved, after) in runs) {
                    assertEquals(0, report.uploaded)
                    assertEquals(0, report.downloaded)
                    if (damaged) assertEquals(names, report.conflicts)
                    else {
                        assertEquals(names.size, report.errors.size)
                        val kind = ErrorKind.valueOf(if (missing) "SIZE_UNAVAILABLE" else "SIZE_MISMATCH")
                        assertTrue(report.errors.all { it.endsWith(SmbErrors.message(kind)) })
                    }
                    assertTrue(report.summary, report.summary.startsWith("0 downloaded · 0 uploaded"))
                    assertEquals(report.summary, app.syncJobs.jobs.value.single { it.id == job.id }.lastSummary)
                    assertEquals(state.getJSONObject("files").toString(), JSONObject(saved!!).getJSONObject("files").toString())
                    assertEquals(before, after)
                }
                val count = when {
                    damaged || missing && down -> 0
                    missing -> 2 * (cuts.size - 1)
                    else -> 2 * cuts.size
                }
                val expected = List(count) { cuts[it % cuts.size].toLong() }
                assertEquals(expected, server.transfers)
                val events = AuditLog(queue).peek(20).filter { it.action == AuditAction.SYNC }
                assertEquals(2, events.size)
                val code = when {
                    damaged -> "SYNC_CONFLICT"
                    missing -> "SIZE_UNAVAILABLE"
                    else -> "SIZE_MISMATCH"
                }
                for ((index, event) in events.withIndex()) {
                    assertEquals(AuditOutcome.FAILURE, event.outcome)
                    val detail = "$code; downloaded=0; uploaded=0; conflicts=${if (damaged) names.size else 0}; errors=${if (damaged) 0 else names.size}"
                    assertEquals(detail, event.detail)
                    checkFtpAudit(queue, event, detail, case.methodName, index, names)
                }
            }
        }
    }
}

internal fun checkFtpAudit(queue: File, event: AuditEvent, code: String, case: String, run: Int = 0, names: List<String> = emptyList()) {
    val outputs = mutableMapOf("queue" to queue.readText())
    for (format in AuditFormat.entries) {
        outputs["HTTP_$format"] = AuditCodec.httpBody(listOf(event), format).first
        if (format != AuditFormat.SPLUNK_HEC) outputs["syslog_$format"] = AuditCodec.syslogFrame(event, format)
    }
    for ((format, output) in outputs) {
        if (format.endsWith("CEF")) {
            val escaped = code.replace("=", "\\=")
            assertTrue(output, output.endsWith(" msg=$escaped") && " outcome=failure " in output)
        } else {
            assertTrue(output, "\"detail\":\"$code\"" in output && "\"outcome\":\"failure\"" in output)
        }
        for (marker in names + listOf("PATH_MARK", "NAME_MARK", "REPLY_MARK")) assertFalse(output, marker in output)
        assertTrue(output, event.path in output && event.path.isNotBlank())
        println("AUDIT $case $run $format FAILURE $code markers=0")
    }
}
