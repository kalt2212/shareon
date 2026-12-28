package app.shareon

import android.content.pm.ProviderInfo
import android.content.ContentResolver
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Bundle
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.*
import app.shareon.sync.SafTree
import app.shareon.data.SessionManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException

/** Real DocumentsContract + DocumentFile + SafTree; only the document service and remote are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class SyncSafTest {
    private lateinit var provider: ProjectDocuments
    private lateinit var tree: SafTree
    private val old = "PREVIOUS"
    private val replacement = "NEW"
    private lateinit var downloadBaseline: String
    private val remote = object : RemoteSession {
        override val conn = SmbConnection("synthetic", "fixture", "unused.invalid", "")
        override val protocolInfo = "memory"; override val isEncrypted = true; override val isConnected = true
        var interrupt = false; var cancel = false
        var contents = old
        var afterFirstByte: () -> Unit = {}
        var afterFirstUploadByte: () -> Unit = {}
        val uploaded = java.io.ByteArrayOutputStream()
        override fun list(path: String) = listOf(stat("a.txt"))
        override fun stat(path: String) = RemoteEntry("a.txt", "a.txt", false, contents.length.toLong(), 1)
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long {
            val bytes = contents.toByteArray()
            out.write(bytes, 0, 1)
            afterFirstByte()
            if (cancel) throw CancellationException("synthetic cancellation")
            if (interrupt) throw SmbErrors.of(ErrorKind.DISCONNECTED, "synthetic interruption")
            out.write(bytes, 1, bytes.size - 1); return bytes.size.toLong()
        }
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long {
            uploaded.write(input.read())
            afterFirstUploadByte()
            if (progress?.invoke(1, size) == false) throw CancellationException("synthetic upload cancellation")
            input.copyTo(uploaded); return uploaded.size().toLong()
        }
        override fun mkdir(path: String): Unit = error("Unexpected mkdir")
        override fun rename(from: String, toName: String): String = error("Unexpected rename")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected delete")
        override fun close() { }
    }

    @Before fun setup() {
        L.es = true
        val app = ApplicationProvider.getApplicationContext<ShareonApp>()
        provider = ProjectDocuments(File(app.cacheDir, "documents-${UUID.randomUUID()}").apply { mkdirs() })
        val info = ProviderInfo().apply {
            authority = AUTH; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission
        }
        provider.attachInfo(app, info)
        val bridge = LegacyQueryBridge(provider).apply { attachInfo(app, info) }
        ShadowContentResolver.registerProviderInternal(AUTH, bridge)
        provider.put("a.txt", old)
        tree = SafTree(app, DocumentsContract.buildTreeDocumentUri(AUTH, "root"))
        assertEquals("Synthetic provider must expose the original before testing replacement", old, tree.open("a.txt").bufferedReader().use { it.readText() })
        val initial = SyncEngine(remote, tree, SyncMode.DOWNLOAD, null)
        assertTrue(initial.run("").conflicts.isEmpty())
        downloadBaseline = initial.state()
        remote.contents = replacement
    }

    private fun engine() = SyncEngine(remote, tree, SyncMode.DOWNLOAD, downloadBaseline)
    private fun assertOnlyOriginal() { assertEquals(listOf("a.txt"), provider.names()); assertEquals(old, provider.text("a.txt")) }
    private fun assertNoAdoptedFiles(engine: SyncEngine) {
        assertEquals(downloadBaseline, engine.state())
    }

    @Test fun remoteInterruptionDoesNotTruncateExistingSafDocument() {
        remote.interrupt = true
        repeat(2) {
            val engine = engine(); assertEquals(1, engine.run("").errors.size)
            assertOnlyOriginal(); assertNoAdoptedFiles(engine)
        }
    }

    @Test fun remoteCancellationDoesNotTruncateExistingSafDocument() {
        remote.cancel = true
        val engine = engine()
        try { engine.run(""); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertOnlyOriginal(); assertNoAdoptedFiles(engine)
    }

    @Test fun successfulReplacementUsesTheChangedDocumentUriAndRemovesBackup() {
        val before = provider.idOf("a.txt")
        val engine = engine(); assertEquals(1, engine.run("").downloaded)
        assertEquals(listOf("a.txt"), provider.names()); assertEquals(replacement, provider.text("a.txt"))
        assertNotEquals(before, provider.idOf("a.txt"))
        assertEquals(replacement, tree.open("a.txt").bufferedReader().use { it.readText() })
        assertEquals(3L, tree.stat("a.txt")!!.size)
        assertTrue(engine.state().contains("a.txt"))
    }

    @Test fun unsupportedRenameFailsWithoutTouchingThePreviousBytes() {
        provider.denyBackupRename = true
        val engine = engine(); assertEquals(1, engine.run("").errors.size)
        assertOnlyOriginal(); assertNoAdoptedFiles(engine)
    }

    @Test fun failedCommitRestoresTheOriginalNameAndChangedUri() {
        provider.failCommit = true
        val engine = engine(); assertEquals(1, engine.run("").errors.size)
        assertOnlyOriginal(); assertNoAdoptedFiles(engine)
        assertEquals(old, tree.open("a.txt").bufferedReader().use { it.readText() })
    }

    @Test fun failedRollbackRetainsARecoverableOriginalInsteadOfDeletingIt() {
        provider.failCommit = true; provider.failRollback = true
        val engine = engine(); val errors = engine.run("").errors
        assertEquals(1, errors.size); assertNoAdoptedFiles(engine)
        val backup = provider.names().single()
        assertTrue(backup.startsWith(".shareon-sync-backup-"))
        assertEquals(old, provider.text(backup))
        assertTrue("Recovery name must be shown", errors.single().contains(backup))
        assertTrue("Recovery files must never be uploaded by a later sync", tree.list("").isEmpty())
    }

    @Test fun failedBackupCleanupRetainsBothCopiesAndReportsRecovery() {
        provider.failBackupDelete = true
        val engine = engine(); assertEquals(1, engine.run("").errors.size)
        assertEquals(replacement, provider.text("a.txt"))
        assertEquals(old, provider.text(provider.names().single { it.startsWith(".shareon-sync-backup-") }))
        assertNoAdoptedFiles(engine)
    }

    @Test fun unavailableStageOutputLeavesTheOriginalUntouched() {
        provider.denyNewOutput = true
        assertEquals(1, engine().run("").errors.size); assertOnlyOriginal()
    }

    @Test fun aJobRemovedDuringDownloadCannotPublishOrRecreateItsState() {
        val app = ApplicationProvider.getApplicationContext<ShareonApp>()
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        app.local.upsert(remote.conn)
        val poolField = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val pool = poolField.get(app.sessions) as MutableMap<String, RemoteSession>
        pool[remote.conn.id] = remote
        val job = app.syncJobs.add(remote.conn.id, "", DocumentsContract.buildTreeDocumentUri(AUTH, "root"), "synthetic project", SyncMode.DOWNLOAD, false)
        val states = app.getSharedPreferences("sync_state", android.content.Context.MODE_PRIVATE)
        states.edit().putString(job.id, downloadBaseline).commit()
        remote.afterFirstByte = { app.syncJobs.remove(job.id) }
        val failure = runCatching { app.syncJobs.run(app, job) }.exceptionOrNull()
        assertTrue("Removed job must cancel before publishing", failure is CancellationException)
        assertOnlyOriginal(); assertFalse(states.contains(job.id)); assertTrue(app.syncJobs.jobs.value.isEmpty())
    }

    private fun uploadJob(mode: SyncMode = SyncMode.UPLOAD, establishBaseline: Boolean = true): Pair<ShareonApp, app.shareon.sync.SyncJob> {
        val app = ApplicationProvider.getApplicationContext<ShareonApp>()
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        app.local.upsert(remote.conn)
        val field = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val pool = field.get(app.sessions) as MutableMap<String, RemoteSession>
        pool[remote.conn.id] = remote
        val job = app.syncJobs.add(remote.conn.id, "", DocumentsContract.buildTreeDocumentUri(AUTH, "root"), "fixture", mode, false)
        if (establishBaseline) {
            provider.file("a.txt").writeText(replacement)
            val initial = SyncEngine(remote, tree, mode, null)
            assertTrue(initial.run("").conflicts.isEmpty())
            app.getSharedPreferences("sync_state", android.content.Context.MODE_PRIVATE)
                .edit().putString(job.id, initial.state()).commit()
            provider.file("a.txt").writeText(old)
        }
        return app to job
    }

    @Test fun removingASyncJobDuringUploadStopsAtTheNextProgressBoundary() {
        val (app, job) = uploadJob()
        remote.afterFirstUploadByte = { app.syncJobs.remove(job.id) }
        val failure = runCatching { app.syncJobs.run(app, job) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, remote.uploaded.size()); assertOnlyOriginal()
        assertFalse(app.getSharedPreferences("sync_state", android.content.Context.MODE_PRIVATE).contains(job.id))
    }

    @Test fun disablingUploadsDuringSyncStopsAtTheNextProgressBoundary() {
        val (app, job) = uploadJob()
        val states = app.getSharedPreferences("sync_state", android.content.Context.MODE_PRIVATE)
        val previous = states.getString(job.id, null)
        remote.afterFirstUploadByte = {
            val rm = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
            org.robolectric.Shadows.shadowOf(rm).setApplicationRestrictions(Bundle().apply { putBoolean("allow_upload", false) })
            app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        val failure = runCatching { app.syncJobs.run(app, job) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, remote.uploaded.size()); assertOnlyOriginal()
        assertEquals(previous, states.getString(job.id, null))
    }

    @Test fun legacySafConflictSurvivesPersistedJobRunsInEveryMode() {
        for (mode in SyncMode.entries) {
            val (app, job) = uploadJob(mode, establishBaseline = false)
            val states = app.getSharedPreferences("sync_state", android.content.Context.MODE_PRIVATE)
            states.edit().putString(job.id, """{"a.txt":[3,1,8,1000]}""").commit()
            repeat(2) {
                val report = app.syncJobs.run(app, job)
                assertEquals(listOf("a.txt"), report.conflicts)
                assertEquals(0, report.downloaded + report.uploaded)
                assertOnlyOriginal(); assertEquals(0, remote.uploaded.size())
                assertTrue(org.json.JSONObject(states.getString(job.id, null)!!).getBoolean("revalidateUnknown"))
            }
            app.syncJobs.remove(job.id)
        }
    }

    internal class ProjectDocuments(private val disk: File) : DocumentsProvider() {
        data class Doc(val id: String, var name: String, val file: File)
        private val docs = linkedMapOf<String, Doc>()
        var truncateStage = false
        var denyBackupRename = false; var failCommit = false; var failRollback = false
        var failBackupDelete = false; var denyNewOutput = false
        var onOpen: (mode: String) -> Unit = {}
        override fun onCreate() = true
        override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == "root" && documentId in docs
        fun names() = docs.values.map { it.name }.sorted()
        fun idOf(name: String) = docs.values.single { it.name == name }.id
        fun text(name: String) = docs.getValue(idOf(name)).file.readText()
        fun file(name: String) = docs.getValue(idOf(name)).file
        fun put(name: String, text: String) { val id = UUID.randomUUID().toString(); docs[id] = Doc(id, name, File(disk, id).apply { writeText(text) }) }
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID)).apply { addRow(arrayOf("root", "root")) }
        private fun cursor(projection: Array<out String>?) = MatrixCursor(projection ?: arrayOf("document_id", "_display_name", "mime_type", "flags", "_size", "last_modified"))
        private fun MatrixCursor.row(id: String) {
            val d = docs[id]
            if (id != "root" && d == null) throw FileNotFoundException("Synthetic document missing")
            if (truncateStage && d?.name?.startsWith(".shareon-sync-part-") == true && d.file.length() > 0) {
                d.file.writeBytes(byteArrayOf())
            }
            val values = mapOf<String, Any?>("document_id" to id, "_display_name" to (d?.name ?: "project"),
                "mime_type" to if (d == null) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream",
                "flags" to (DocumentsContract.Document.FLAG_SUPPORTS_WRITE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE),
                "_size" to (d?.file?.length() ?: 0), "last_modified" to 1_000)
            addRow(columnNames.map { values[it] }.toTypedArray())
        }
        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = cursor(projection).apply { row(documentId) }
        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor = cursor(projection).apply { docs.keys.forEach { row(it) } }
        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            require(parentDocumentId == "root"); put(displayName, ""); return idOf(displayName)
        }
        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val doc = docs.getValue(documentId)
            if (denyNewOutput && doc.name != "a.txt") throw FileNotFoundException("Synthetic output denied")
            onOpen(mode)
            return ParcelFileDescriptor.open(doc.file, ParcelFileDescriptor.parseMode(mode))
        }
        override fun renameDocument(documentId: String, displayName: String): String {
            val doc = docs.getValue(documentId)
            if (denyBackupRename && displayName.startsWith(".shareon-sync-backup-")) throw FileNotFoundException("Synthetic backup rename denied")
            if (failCommit && doc.name.startsWith(".shareon-sync-part-") && displayName == "a.txt") throw FileNotFoundException("Synthetic commit denied")
            if (failRollback && doc.name.startsWith(".shareon-sync-backup-") && displayName == "a.txt") throw FileNotFoundException("Synthetic rollback denied")
            if (docs.values.any { it.id != documentId && it.name == displayName }) throw FileNotFoundException("Synthetic name exists")
            docs.remove(documentId)
            val newId = UUID.randomUUID().toString(); docs[newId] = doc.copy(id = newId, name = displayName)
            return newId
        }
        override fun deleteDocument(documentId: String) {
            val doc = docs.getValue(documentId)
            if (failBackupDelete && doc.name.startsWith(".shareon-sync-backup-")) throw FileNotFoundException("Synthetic cleanup denied")
            docs.remove(documentId); check(doc.file.delete())
        }
    }

    /** Robolectric calls the final legacy query overload, unsupported by API 34 DocumentsProvider. */
    internal class LegacyQueryBridge(private val documents: ProjectDocuments) : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
            documents.query(uri, projection, Bundle().apply { putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder) }, null)
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = documents.call(method, arg, extras)
        override fun getType(uri: Uri): String? = documents.getType(uri)
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = documents.openFile(uri, mode)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected update")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected delete")
    }

    companion object { private const val AUTH = "app.shareon.synthetic.projects" }
}
