package app.shareon

import android.net.Uri
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.Context
import android.content.RestrictionsManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.provider.OpenableColumns
import android.os.Looper
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.*
import app.shareon.core.audit.AuditLog
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.Auditor
import app.shareon.data.OfflineStore
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import app.shareon.ui.SavedCopy
import app.shareon.ui.Screen
import app.shareon.ui.launchSavedCopy
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowRestrictionsManager
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Implements(RestrictionsManager::class)
class UnreadableRestrictionsShadow : ShadowRestrictionsManager() {
    var unreadable = false
    var onRead: () -> Unit = {}

    @Implementation
    override fun getApplicationRestrictions(): Bundle? {
        onRead()
        if (unreadable) throw SecurityException("synthetic restrictions read failure")
        return super.getApplicationRestrictions()
    }
}

class HeldPreviewApplication : ShareonApp() {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val deleted = AtomicBoolean()

    protected override fun clearStartupPreviews() {
        started.countDown()
        try {
            check(release.await(30, TimeUnit.SECONDS))
            super.clearStartupPreviews()
            deleted.set(!previewDir.exists())
        } finally {
            finished.countDown()
        }
    }
}

/** Real ViewModel/SessionManager, replacing only network sessions with memory fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class TransferRetryTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private var conn = SmbConnection("user-retry", "Synthetic retry", "unused.invalid", "synthetic")
    private var entry = RemoteEntry("payload.bin", "payload.bin", false, 4, 1)
    private val payload = byteArrayOf(1, 2, 3, 4)
    private val previous = byteArrayOf(8, 8, 8, 8)
    private var vm: AppViewModel? = null
    private val foreground = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private inner class MemorySession(private val connection: SmbConnection = conn) : RemoteSession {
        override val conn get() = connection
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        @Volatile var downloads = 0
        @Volatile var uploads = 0
        var onClose: () -> Unit = {}
        var read: (OutputStream, Progress?) -> Long = { out, _ -> out.write(payload); 4 }
        var write: (InputStream, Progress?) -> Long = { input, _ -> input.readBytes().size.toLong() }
        var listing: (String) -> List<RemoteEntry> = { listOf(entry) }
        override fun list(path: String) = listing(path)
        override fun stat(path: String) = entry
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long {
            require(path == entry.path); downloads++; return read(out, progress)
        }
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long {
            require(!overwrite); uploads++; return write(input, progress)
        }
        override fun mkdir(path: String): Unit = error("Unexpected remote mutation")
        override fun rename(from: String, toName: String): String = error("Unexpected remote mutation")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() = onClose()
    }

    private fun createModel(first: MemorySession, second: MemorySession): AppViewModel {
        L.es = true
        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        val poolField = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val pool = poolField.get(manager) as MutableMap<String, RemoteSession>
        first.onClose = { pool[conn.id] = second }
        pool[conn.id] = first
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        return AppViewModel(app).also { vm = it }
    }

    private fun setup(first: MemorySession, second: MemorySession): AppViewModel {
        return createModel(first, second).also {
            it.openConnection(conn)
            waitUntil { it.browser.value.connId == conn.id && !it.browser.value.loading }
        }
    }

    private fun waitUntil(
        timeoutMessage: () -> String = { "ViewModel operation did not complete within 10 seconds" },
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail(timeoutMessage())
    }

    private fun cachedFile() = File(File(app.previewDir, OfflineStore.safe(conn.id)), entry.path)
    private fun seedPreviousCopy(): File {
        runBlocking { app.awaitPreviewCleanup() }
        return cachedFile().apply { parentFile!!.mkdirs(); writeBytes(previous) }
    }
    private fun assertNoPartial() { assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") }) }
    private fun assertNoExportStaging() {
        waitUntil { app.previewDir.walkTopDown().none { it.isFile && it.name.startsWith("export-") } }
    }
    private fun disconnected(): Nothing = throw SmbErrors.of(ErrorKind.DISCONNECTED, "synthetic disconnect")

    /** A synthetic document provider honoring Android's write-and-truncate mode. */
    private class ExportProvider(val file: File) : ContentProvider() {
        val modes = mutableListOf<String>()
        var onOpen: () -> Unit = {}
        var displayName: String? = null
        var unknownSize = false
        var queryFails = false
        var openFails = false
        var deleteCalls = 0
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:deleteDocument") {
                deleteCalls++
                file.delete()
                return Bundle.EMPTY
            }
            return super.call(method, arg, extras)
        }
        var mimeType = "application/octet-stream"
        override fun onCreate() = true
        override fun getType(uri: Uri) = mimeType
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = when {
            queryFails -> throw IllegalStateException("synthetic provider query failure")
            displayName != null -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any?>(displayName, if (unknownSize) null else file.length())) }
            else -> null
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected update")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected delete")
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (openFails) throw FileNotFoundException("synthetic provider write failure")
            modes += mode
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode)).also { onOpen() }
        }
    }

    private fun exportProvider(): Pair<ExportProvider, Uri> {
        val provider = ExportProvider(File(app.cacheDir, "synthetic-document.bin").apply { writeBytes(ByteArray(9) { 8 }) })
        val authority = "app.shareon.synthetic.export"
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        return provider to Uri.parse("content://$authority/document/payload")
    }

    @After fun cleanup() { vm?.viewModelScope?.cancel(); vm?.let { app.sessions.closeAll() } }

    private fun activeJobs(vm: AppViewModel) = vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!.children.toSet()

    @Test fun uploadValidationFailureDoesNotEchoTheSourceUriOrCredentials() {
        val first = MemorySession()
        first.write = { _, _ -> throw IllegalArgumentException("Cannot read content://qa-private-provider/private-document?access_token=qa-private-token") }
        val second = MemorySession()
        val vm = setup(first, second)
        val (provider, uri) = exportProvider()
        vm.upload(listOf(uri))
        waitUntil { vm.transfer.value == null && vm.toast.value != null }
        assertEquals("Cannot read [redacted URI]", vm.toast.value?.text)
        assertNull(vm.notice.value)
        assertEquals(1, first.uploads); assertEquals(0, second.uploads)
        assertEquals(listOf("r"), provider.modes)
        assertTrue(provider.file.exists())
    }

    @Test fun authenticationFailureAfterLeavingTheBrowserDoesNotOpenAPrompt() {
        val session = MemorySession()
        val vm = setup(session, MemorySession())
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        session.listing = { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); throw SmbErrors.of(ErrorKind.AUTH_FAILED, "synthetic late auth failure") }
        val before = activeJobs(vm)
        try {
            vm.load(conn.id, ""); waitUntil { started.count == 0L }
            val request = (activeJobs(vm) - before).single()
            vm.back(); assertTrue(vm.stack.value.last() is Screen.Connections)
            release.countDown(); waitUntil { request.isCompleted }
            assertNull("A departed browser must not ask for credentials", vm.prompt.value)
        } finally { release.countDown() }
    }

    @Test fun retiringAnUnrelatedConnectionDoesNotDiscardTheCurrentRequest() {
        val session = MemorySession()
        val vm = setup(session, MemorySession())
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        session.listing = { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); listOf(entry) }
        val before = activeJobs(vm)
        try {
            vm.load(conn.id, "slow"); waitUntil { started.count == 0L }
            val request = (activeJobs(vm) - before).single()
            val rm = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
            shadowOf(rm).setApplicationRestrictions(android.os.Bundle().apply { putString("connections_json", """[{"id":"unrelated","status":"delete"}]""") })
            app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            release.countDown(); waitUntil { request.isCompleted }
            assertFalse("An unrelated retirement must not leave this folder loading forever", vm.browser.value.loading)
            assertEquals(listOf(entry), vm.browser.value.entries)
        } finally { release.countDown() }
    }

    @Test fun staleFolderSuccessCannotReplaceTheCurrentListing() {
        val session = MemorySession()
        val vm = setup(session, MemorySession())
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        val fresh = entry.copy(name = "fresh.bin", path = "fresh/fresh.bin")
        session.listing = { path ->
            if (path == "slow") { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); listOf(entry) }
            else listOf(fresh)
        }
        val before = activeJobs(vm)
        try {
            vm.load(conn.id, "slow"); waitUntil { started.count == 0L }
            val old = (activeJobs(vm) - before).single()
            vm.load(conn.id, "fresh"); waitUntil { vm.browser.value.entries == listOf(fresh) && !vm.browser.value.loading }
            release.countDown(); waitUntil { old.isCompleted }
            assertEquals("fresh", vm.browser.value.path); assertEquals(listOf(fresh), vm.browser.value.entries)
            assertNull(vm.browser.value.error)
        } finally { release.countDown() }
    }

    @Test fun staleAuthenticationFailureDoesNotPromptOrClearTheCurrentListing() {
        val session = MemorySession()
        val vm = setup(session, MemorySession())
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        session.listing = { path ->
            if (path == "slow") { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); throw SmbErrors.of(ErrorKind.AUTH_FAILED, "synthetic old failure") }
            else listOf(entry)
        }
        val before = activeJobs(vm)
        try {
            vm.load(conn.id, "slow"); waitUntil { started.count == 0L }
            val old = (activeJobs(vm) - before).single()
            vm.load(conn.id, "fresh"); waitUntil { vm.browser.value.path == "fresh" && !vm.browser.value.loading }
            release.countDown(); waitUntil { old.isCompleted }
            assertNull(vm.prompt.value); assertNull(vm.browser.value.error)
            assertEquals(listOf(entry), vm.browser.value.entries)
        } finally { release.countDown() }
    }

    @Test fun staleConnectionSuccessCannotReplaceAnotherConnectionsEntries() {
        val first = MemorySession()
        val vm = setup(first, MemorySession())
        val secondConnection = conn.copy(id = "user-second", name = "Synthetic second")
        val secondEntry = entry.copy(name = "second.bin", path = "second.bin")
        val second = MemorySession(secondConnection).apply { listing = { listOf(secondEntry) } }
        app.local.upsert(secondConnection)
        val poolField = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val pool = poolField.get(app.sessions) as MutableMap<String, RemoteSession>
        pool[secondConnection.id] = second
        waitUntil { vm.connection(secondConnection.id) != null }
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        first.listing = { started.countDown(); check(release.await(5, TimeUnit.SECONDS)); listOf(entry) }
        val before = activeJobs(vm)
        try {
            vm.load(conn.id, "slow"); waitUntil { started.count == 0L }
            val old = (activeJobs(vm) - before).single()
            vm.openConnection(secondConnection); waitUntil { vm.browser.value.connId == secondConnection.id && !vm.browser.value.loading }
            release.countDown(); waitUntil { old.isCompleted }
            assertEquals(secondConnection.id, vm.browser.value.connId)
            assertEquals(listOf(secondEntry), vm.browser.value.entries)
        } finally { release.countDown() }
    }

    private fun enableAudit(): Auditor {
        val auditor = Auditor(app, Executor { it.run() })
        ShareonApp::class.java.getDeclaredField("auditor").apply { isAccessible = true }.set(app, auditor)
        val restrictions = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        shadowOf(restrictions).setApplicationRestrictions(Bundle().apply {
            putString("audit_endpoint", "https://siem.invalid/events")
            putBoolean("audit_include_paths", false)
        })
        app.config.reload()
        return auditor
    }

    @get:org.junit.Rule val case = org.junit.rules.TestName()

    @Test fun ftpUiUpload200000to0() = ftpUi(false, false, 200000)
    @Test fun ftpUiUpload200000to16384() = ftpUi(false, false, 200000, 16384)
    @Test fun ftpUiUpload16384to0() = ftpUi(false, false, 16384)
    @Test fun ftpUiUploadMismatch() = ftpUi(false, false)
    @Test fun ftpUiUploadMissing() = ftpUi(false, true)
    @Test fun ftpUiDownloadMismatch() = ftpUi(true, false)
    @Test fun ftpUiDownloadMissing() = ftpUi(true, true)

    private fun ftpUi(down: Boolean, missing: Boolean, size: Int = 4, limit: Int = 0) {
        val auditor = enableAudit()
        FtpStorageServer(limits = listOf(limit), missingSize = missing).use { server ->
            server.open().use { remote ->
                val data = File(server.root, "NAME_MARK")
                if (down) data.writeBytes(payload)
                conn = remote.conn.copy(managed = false, path = "PATH_MARK")
                val model = setup(MemorySession(), MemorySession())
                val pool = org.robolectric.util.ReflectionHelpers.getField<MutableMap<String, RemoteSession>>(app.sessions, "sessions")
                pool[conn.id] = object : RemoteSession by remote { override val conn = this@TransferRetryTest.conn }
                entry = RemoteEntry(data.name, "PATH_MARK/NAME_MARK", false, 4, 1)
                val copy = seedPreviousCopy()
                val original = copy.digest()
                val action = if (down) AuditAction.OPEN else AuditAction.UPLOAD
                val (provider, uri) = exportProvider()
                provider.displayName = data.name
                provider.file.writeBytes(ByteArray(size) { it.toByte() })
                val source = if (down) data else provider.file
                val sourceHash = source.digest()
                if (down) model.openFile(entry) else model.upload(listOf(uri))
                waitUntil { auditor.log.peek(20).any { it.action == action } && (model.notice.value != null || model.toast.value != null || model.stack.value.last() is Screen.Preview) }
                val code = if (missing) "SIZE_UNAVAILABLE" else "SIZE_MISMATCH"
                val queue = File(app.noBackupFilesDir, "audit/queue.jsonl")
                val event = AuditLog(queue).peek(20).single { it.action == action }
                println("$action ${event.outcome} ${event.detail} notice=${model.notice.value?.message} toast=${model.toast.value?.text}")
                assertEquals(AuditOutcome.FAILURE, event.outcome)
                assertEquals(code, event.detail)
                assertEquals(SmbErrors.message(ErrorKind.valueOf(code)), model.notice.value?.message)
                assertNull(model.toast.value)
                assertEquals(original, copy.digest())
                assertNoPartial()
                if (!down) assertTrue(server.root.listFiles()!!.isEmpty())
                assertEquals(sourceHash, source.digest())
                assertEquals(if (missing && down) emptyList() else listOf(limit.toLong()), server.transfers)
                checkFtpAudit(queue, event, code, case.methodName)
            }
        }
    }

    @Test fun connectAuditsOnlyTheKindAndKeepsTheOriginalBrowserError() {
        val auditor = enableAudit()
        val cause = java.io.IOException("qa-redirect.invalid/qa-path")
        val error = SmbErrors.of(ErrorKind.ACCESS_DENIED, "qa-subject.invalid", cause)
        val model = setup(MemorySession().apply { listing = { throw error } }, MemorySession())
        val event = auditor.log.peek(10).single { it.action == AuditAction.CONNECT }
        assertSame(error, model.browser.value.error)
        assertSame(cause, error.cause)
        assertEquals(conn.host, event.host)
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals("ACCESS_DENIED", event.detail)
    }

    private fun checkOpenFailure(failure: Exception, code: String) {
        val auditor = enableAudit()
        val model = setup(MemorySession().apply { read = { _, _ -> throw failure } }, MemorySession())
        model.openFile(entry)
        waitUntil { auditor.log.peek(10).any { it.action == AuditAction.OPEN } }
        val event = auditor.log.peek(10).single { it.action == AuditAction.OPEN }
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals(code, event.detail)
    }

    @Test fun openOmitsSmbTechnicalPath() =
        checkOpenFailure(SmbErrors.of(ErrorKind.NOT_FOUND, """Create failed for \\fixture\qa-dir\qa-file"""), "NOT_FOUND")

    @Test fun openOmitsArgumentMessage() =
        checkOpenFailure(IllegalArgumentException("qa-dir/qa-file"), "UNKNOWN")

    @Test fun openOmitsStateMessage() =
        checkOpenFailure(IllegalStateException("qa-dir/qa-file"), "UNKNOWN")

    @Test fun syncFailureRethrowsTheOriginalWithoutAuditingItsMessage() {
        try { androidx.work.WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        val auditor = enableAudit()
        val remote = MemorySession()
        setup(remote, MemorySession())
        val failure = IllegalStateException("qa-dir/qa-file")
        remote.listing = { throw failure }
        val job = app.syncJobs.add(conn.id, "", Uri.parse("content://fixture/tree/root"), "fixture", SyncMode.DOWNLOAD, false)
        assertSame(failure, runCatching { app.syncJobs.run(app, job) }.exceptionOrNull())
        val event = auditor.log.peek(10).single { it.action == AuditAction.SYNC }
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals("UNKNOWN", event.detail)
    }

    @Test fun downloadRetryStartsWithFreshOutputAndPublishesOnlyTheCompleteFile() {
        var firstOutput: FileOutputStream? = null
        var firstClosedBeforeRetry = false
        val first = MemorySession().apply { read = { out, _ -> firstOutput = out as FileOutputStream; out.write(byteArrayOf(1, 2)); disconnected() } }
        val second = MemorySession().apply { read = { out, _ -> firstClosedBeforeRetry = !firstOutput!!.channel.isOpen; out.write(payload); 4 } }
        val vm = setup(first, second)
        vm.openFile(entry)
        waitUntil { vm.stack.value.last() is Screen.Preview || vm.notice.value != null }
        assertTrue(vm.stack.value.last() is Screen.Preview)
        assertArrayEquals(payload, cachedFile().readBytes())
        assertTrue("Failed output must close before reconnecting", firstClosedBeforeRetry)
        assertEquals(1, first.downloads); assertEquals(1, second.downloads); assertNoPartial()
    }

    @Test fun downloadRepeatedFailureKeepsThePreviousCopyAndCleansEveryAttempt() {
        var firstOutput: FileOutputStream? = null
        var secondOutput: FileOutputStream? = null
        var firstClosedBeforeRetry = false
        val first = MemorySession().apply { read = { out, _ -> firstOutput = out as FileOutputStream; out.write(1); disconnected() } }
        val second = MemorySession().apply { read = { out, _ -> secondOutput = out as FileOutputStream; firstClosedBeforeRetry = !firstOutput!!.channel.isOpen; out.write(2); disconnected() } }
        val vm = setup(first, second); seedPreviousCopy()
        vm.openFile(entry); waitUntil { vm.notice.value != null }
        assertArrayEquals(previous, cachedFile().readBytes())
        assertFalse(vm.stack.value.last() is Screen.Preview)
        assertTrue(firstClosedBeforeRetry); assertFalse(secondOutput!!.channel.isOpen)
        assertEquals(1, first.downloads); assertEquals(1, second.downloads); assertNoPartial()
    }

    @Test fun downloadCancellationDoesNotRetryOrPublishThePartialFile() {
        var output: FileOutputStream? = null
        val first = MemorySession().apply { read = { out, _ -> output = out as FileOutputStream; out.write(1); throw CancellationException("synthetic cancellation") } }
        val second = MemorySession()
        val vm = setup(first, second); seedPreviousCopy()
        vm.openFile(entry)
        waitUntil { first.downloads == 1 && output?.channel?.isOpen == false && vm.transfer.value == null }
        assertArrayEquals(previous, cachedFile().readBytes())
        assertFalse(vm.stack.value.last() is Screen.Preview)
        assertEquals(0, second.downloads); assertNull(vm.transfer.value); assertNoPartial()
    }

    @Test fun downloadToExportsOnlyAfterTheRemoteRetryCompletes() {
        val (provider, destination) = exportProvider()
        var destinationUnchangedDuringRetry = false
        val first = MemorySession().apply { read = { out, _ -> out.write(byteArrayOf(1, 2)); disconnected() } }
        val second = MemorySession().apply { read = { out, _ -> destinationUnchangedDuringRetry = provider.modes.isEmpty() && provider.file.length() == 9L; out.write(payload); 4 } }
        val vm = setup(first, second)
        vm.downloadTo(entry, destination)
        waitUntil { second.downloads == 1 && vm.transfer.value == null && (vm.toast.value != null || vm.notice.value != null) }
        assertArrayEquals(payload, provider.file.readBytes())
        assertEquals(listOf("wt", "r"), provider.modes)
        assertTrue("No failed network attempt may be exported", destinationUnchangedDuringRetry)
        assertNoExportStaging(); assertNoPartial()
    }

    @Test fun savePickerOnlyOpensAfterStagingAndRevocationPreservesAnExistingDocument() {
        val manager = app.getSystemService(RestrictionsManager::class.java)
        val previousPolicy = manager.applicationRestrictions?.let { Bundle(it) } ?: Bundle()
        try {
            // Establish the allowed phase explicitly before revoking access at the picker.
            shadowOf(manager).setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", true) })
            app.config.reload()
            val (provider, destination) = exportProvider()
            val original = provider.file.readBytes()
            val session = MemorySession().apply { read = { out, _ -> out.write(payload); payload.size.toLong() } }
            val vm = setup(session, MemorySession())
            assertTrue("The initial policy must allow staging", vm.policy.allowExport)
            vm.downloadTo(entry)
            waitUntil(timeoutMessage = {
                "Export staging timed out: downloads=${session.downloads}, allowed=${vm.policy.allowExport}"
            }) { vm.exportDestination.value != null || vm.notice.value != null }
            assertNull("Staging failed before revocation", vm.notice.value)
            assertEquals(entry.name, vm.exportDestination.value)
            assertEquals(1, session.downloads)
            assertTrue(provider.modes.isEmpty())

            shadowOf(manager).setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", false) })
            vm.finishDownloadTo(destination)
            waitUntil { vm.notice.value != null }
            assertTrue(provider.modes.isEmpty())
            assertArrayEquals(original, provider.file.readBytes())
            assertNoExportStaging()
        } finally {
            shadowOf(manager).setApplicationRestrictions(previousPolicy)
            app.config.reload()
        }
    }

    @Test fun saveRejectsSameLengthCorruptionEvenWhenProviderSizeIsUnknown() {
        val (provider, destination) = exportProvider()
        provider.unknownSize = true
        provider.displayName = "document.bin"
        provider.onOpen = {
            if (provider.modes == listOf("wt", "r")) provider.file.writeBytes(ByteArray(payload.size) { 0 })
        }
        val vm = setup(MemorySession().apply { read = { out, _ -> out.write(payload); payload.size.toLong() } }, MemorySession())
        vm.downloadTo(entry, destination)
        waitUntil { vm.notice.value != null }
        assertNull(vm.toast.value)
        assertEquals(listOf("wt", "r", "wt", "r"), provider.modes)
        assertEquals(0L, provider.file.length())
        assertNoExportStaging()
    }

    @Test fun failedBaseRefreshCannotLeaveOldEntriesActionable() {
        val denied = AtomicBoolean(false)
        FtpStorageServer(null, base = "team", unixList = true, directoryListing = { path ->
            if (path == "/team" && !denied.get()) "-rw-r--r-- 1 user group 4 Dec 14 17:00 valid" else null
        }).use { server ->
            server.open().use { remote ->
                conn = remote.conn.copy(managed = false)
                val model = setup(MemorySession(), MemorySession())
                val pool = org.robolectric.util.ReflectionHelpers.getField<MutableMap<String, RemoteSession>>(app.sessions, "sessions")
                pool[conn.id] = object : RemoteSession by remote { override val conn = this@TransferRetryTest.conn }
                model.load(conn.id, "")
                waitUntil { !model.browser.value.loading }
                assertEquals("valid", model.browser.value.entries.single().name)
                denied.set(true)
                model.refresh()
                waitUntil { !model.browser.value.loading }
                assertNotNull(model.browser.value.error)
                assertTrue(model.browser.value.entries.isEmpty())
            }
        }
    }

    @Test fun incompleteFtpListingWarnsInSpanish() = listingWarning(true)
    @Test fun incompleteFtpListingWarnsInEnglish() = listingWarning(false)
    private fun listingWarning(spanish: Boolean) {
        FtpStorageServer(null, unixList = true, extraRows = "unparseable entry").use { server ->
            server.root.resolve("valid").writeText("good")
            server.open().use { remote ->
                conn = remote.conn.copy(managed = false)
                val model = setup(MemorySession(), MemorySession())
                L.es = spanish
                val pool = org.robolectric.util.ReflectionHelpers.getField<MutableMap<String, RemoteSession>>(app.sessions, "sessions")
                pool[conn.id] = object : RemoteSession by remote { override val conn = this@TransferRetryTest.conn }
                model.load(conn.id, "")
                waitUntil { !model.browser.value.loading }
                assertEquals(listOf("valid"), model.browser.value.visible.map { it.name })
                val expected = L.t("Listado incompleto. No se pudieron identificar algunos elementos de esta carpeta.",
                    "Incomplete listing. Some items in this folder couldn’t be identified.")
                assertEquals(expected, model.browser.value.error?.userMessage)
                model.setQuery("not present")
                assertEquals(expected, model.browser.value.error?.userMessage)
                server.extraRows = null
                model.load(conn.id, "")
                waitUntil { !model.browser.value.loading }
                assertNull(model.browser.value.error)
            }
        }
    }

    @Test fun saveRetainedTailCanBeCleared() = retainedTail(clearable = true)
    @Test fun saveRetainedTailCannotBeCleared() = retainedTail(clearable = false)
    @Test fun saveUnknownFinalSizeKeepsProviderCompatibility() = retainedTail(clearable = false, unknown = true)
    private fun retainedTail(clearable: Boolean, unknown: Boolean = false) {
        conn = conn.copy(protocol = Protocol.FTPS)
        val auditor = enableAudit()
        val (provider, target) = exportProvider()
        provider.displayName = "NAME_MARK"
        provider.unknownSize = unknown
        val opened = AtomicInteger()
        shadowOf(app.contentResolver).registerOutputStreamSupplier(target) {
            val first = opened.incrementAndGet() == 1
            if (first || !clearable) {
                val handle = java.io.RandomAccessFile(provider.file, "rw")
                object : OutputStream() {
                    override fun write(b: Int) = handle.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = handle.write(b, off, len)
                    override fun close() = handle.close()
                }
            } else provider.file.outputStream()
        }
        val model = setup(MemorySession(), MemorySession())
        model.downloadTo(entry, target)
        waitUntil { model.transfer.value == null && (model.notice.value != null || model.toast.value != null) }
        assertNoExportStaging()
        val event = auditor.log.peek(20).single { it.action == AuditAction.EXPORT_SAVE }
        println("clearable=$clearable unknown=$unknown written=${payload.size} final=${provider.file.length()} opens=$opened outcome=${event.outcome} detail=${event.detail}")
        assertEquals(0, provider.deleteCalls)
        assertTrue(provider.file.exists())
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals(if (clearable) "EXPORT_CLEARED" else "EXPORT_INCOMPLETE", event.detail)
        assertFalse(event.toString().contains("NAME_MARK"))
        assertNull(model.toast.value)
        assertEquals(2, opened.get())
        assertEquals(if (clearable) 0L else 9L, provider.file.length())
        assertEquals(if (clearable) "El documento quedó vacío. Si tenía contenido, ShareOn no puede recuperarlo."
            else "No se pudo guardar el archivo. El documento puede estar incompleto.", model.notice.value?.message)
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun measureLargeSavePolicyChecks() {
        val restrictions = restrictionsShadow()
        val reads = AtomicInteger()
        val (provider, target) = exportProvider()
        provider.displayName = "large.bin"
        val bytes = ByteArray(4 * 1024 * 1024) { it.toByte() }
        val model = setup(MemorySession().apply {
            read = { out, _ -> out.write(bytes); bytes.size.toLong() }
        }, MemorySession())
        restrictions.onRead = { reads.incrementAndGet() }
        try {
            val start = System.nanoTime()
            model.downloadTo(entry, target)
            waitUntil { model.transfer.value == null && (model.notice.value != null || model.toast.value != null) }
            println("exportBytes=${bytes.size} policyReads=$reads elapsedMs=${(System.nanoTime() - start) / 1000000}")
            assertNotNull(model.toast.value?.savedCopy)
            assertTrue(reads.get() > 0)
            assertArrayEquals(bytes, provider.file.readBytes())
        } finally { restrictions.onRead = {} }
    }

    @Test fun saveGuardEmptyAfterWriteError() = saveGuard(0, true)
    @Test fun saveGuardExistingAfterWriteError() = saveGuard(9, false)
    @Test fun saveGuardUnknownAfterWriteError() = saveGuard(null, true)
    @Test fun saveGuardExistingRevokedDuringWrite() = saveGuard(9, true, revoke = true)
    @Test fun saveGuardNewRevokedDuringWrite() = saveGuard(0, false, revoke = true)
    @Test fun saveGuardCannotTruncate() = saveGuard(0, true, refuse = true)
    @Test fun saveGuardCannotConfirmZero() = saveGuard(null, false, unverifiable = true)
    @Test fun saveGuardRevokedBeforeOpening() = saveGuard(9, true, before = true)

    private fun saveGuard(initial: Int?, spanish: Boolean, revoke: Boolean = false, before: Boolean = false,
                          refuse: Boolean = false, unverifiable: Boolean = false) {
        conn = conn.copy(protocol = Protocol.FTPS)
        val auditor = enableAudit()
        val (provider, target) = exportProvider()
        provider.displayName = "NAME_MARK"
        provider.unknownSize = initial == null
        if (initial == 0) provider.file.writeBytes(byteArrayOf())
        val original = provider.file.digest()
        fun withdraw() {
            shadowOf(app.getSystemService(RestrictionsManager::class.java)).setApplicationRestrictions(Bundle().apply {
                putString("audit_endpoint", "https://siem.invalid/events")
                putBoolean("audit_include_paths", false)
                putBoolean("allow_export", false)
            })
        }
        val model = setup(MemorySession().apply {
            read = { out, _ ->
                out.write(ByteArray(32768) { 5 })
                if (before) withdraw()
                32768L
            }
        }, MemorySession())
        L.es = spanish
        val opens = AtomicInteger()
        val writes = AtomicInteger()
        shadowOf(app.contentResolver).registerOutputStreamSupplier(target) {
            val first = opens.incrementAndGet() == 1
            if (!first) {
                provider.unknownSize = unverifiable
                provider.openFails = unverifiable
            }
            val stream = FileOutputStream(provider.file, !first && refuse)
            object : OutputStream() {
                override fun write(b: Int) = error("Expected buffered copy")
                override fun write(b: ByteArray, off: Int, len: Int) {
                    stream.write(b, off, len)
                    writes.incrementAndGet()
                    if (revoke) withdraw() else throw java.io.IOException("NAME_MARK")
                }
                override fun close() = stream.close()
            }
        }
        model.downloadTo(entry, target)
        waitUntil { model.transfer.value == null && (model.notice.value != null || model.toast.value != null) }
        assertNoExportStaging()
        println("initial=$initial opens=$opens writes=$writes length=${provider.file.length()} message=${model.notice.value?.message}")
        assertEquals(0, provider.deleteCalls)
        assertTrue(provider.file.exists())
        assertNull(model.toast.value)
        if (before) {
            assertEquals(0, opens.get())
            assertEquals(original, provider.file.digest())
            assertEquals(SmbErrors.message(ErrorKind.ACCESS_DENIED), model.notice.value?.message)
        } else {
            assertEquals(1, writes.get())
            assertEquals(2, opens.get())
            if (refuse) assertTrue(provider.file.length() > 0) else assertEquals(0L, provider.file.length())
            val expected = when {
                refuse || unverifiable -> L.t("No se pudo guardar el archivo. El documento puede estar incompleto.",
                    "The file couldn’t be saved. The document may be incomplete.")
                initial == 0 -> L.t("No se ha guardado nada. El documento está vacío.", "Nothing was saved. The document is empty.")
                else -> L.t("El documento quedó vacío. Si tenía contenido, ShareOn no puede recuperarlo.",
                    "The document is now empty. If it had any content, ShareOn can’t recover it.")
            }
            assertEquals(expected, model.notice.value?.message)
        }
        val event = auditor.log.peek(20).single { it.action == AuditAction.EXPORT_SAVE }
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        val code = when {
            before -> "ACCESS_DENIED"
            refuse || unverifiable -> "EXPORT_INCOMPLETE"
            initial == 0 -> "EXPORT_EMPTY"
            else -> "EXPORT_CLEARED"
        }
        assertEquals(code, event.detail)
        assertFalse(event.toString().contains("NAME_MARK"))
    }

    @Test fun ftpSaveAsBeforeWriteCannotDeleteExistingDocument() {
        conn = conn.copy(protocol = Protocol.FTPS)
        val auditor = enableAudit()
        val (provider, target) = exportProvider()
        val hash = provider.file.digest()
        val model = setup(MemorySession().apply {
            read = { _, _ -> throw SmbErrors.of(ErrorKind.SIZE_MISMATCH, "REPLY_MARK") }
        }, MemorySession())
        model.downloadTo(entry, target)
        waitUntil { model.notice.value != null }
        assertNoExportStaging()
        assertTrue(provider.modes.isEmpty())
        assertEquals(0, provider.deleteCalls)
        assertEquals(hash, provider.file.digest())
        val event = auditor.log.peek(20).single { it.action == AuditAction.EXPORT_SAVE }
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals("SIZE_MISMATCH", event.detail)
        assertNull(model.toast.value)
    }

    @Test fun ftpPreviewUsesCurrentSizeInsteadOfStaleList() = currentPreview(77)
    @Test fun ftpPreviewUsesCurrentSizeInsteadOfMissingList() = currentPreview(-1)

    private fun currentPreview(listed: Long) {
        FtpStorageServer(null, unixList = true, listing = "-rw-r--r-- 1 user group 77 Dec 14 17:00 payload.bin").use { server ->
            File(server.root, "payload.bin").writeBytes(payload)
            server.open().use { remote ->
                conn = remote.conn.copy(managed = false)
                entry = entry.copy(size = listed)
                val model = setup(MemorySession(), MemorySession())
                val pool = org.robolectric.util.ReflectionHelpers.getField<MutableMap<String, RemoteSession>>(app.sessions, "sessions")
                pool[conn.id] = object : RemoteSession by remote { override val conn = this@TransferRetryTest.conn }
                model.openFile(entry)
                waitUntil { model.notice.value != null || model.stack.value.last() is Screen.Preview }
                assertTrue(model.stack.value.last() is Screen.Preview)
                assertArrayEquals(payload, cachedFile().readBytes())
                assertTrue("SIZE" in server.commands)
            }
        }
    }

    @Test fun downloadToRepeatedFailureNeverOpensOrExportsIntoTheDocument() {
        val (provider, destination) = exportProvider()
        val first = MemorySession().apply { read = { out, _ -> out.write(1); disconnected() } }
        val second = MemorySession().apply { read = { out, _ -> out.write(2); disconnected() } }
        val vm = setup(first, second)
        vm.downloadTo(entry, destination); waitUntil { vm.notice.value != null }
        assertNull(vm.toast.value)
        assertTrue(provider.modes.isEmpty()); assertEquals(9L, provider.file.length())
        assertEquals(1, first.downloads); assertEquals(1, second.downloads); assertNoExportStaging(); assertNoPartial()
    }

    @Test fun downloadToCancellationNeverOpensOrExportsIntoTheDocument() {
        val (provider, destination) = exportProvider()
        var output: FileOutputStream? = null
        val first = MemorySession().apply { read = { out, _ -> output = out as FileOutputStream; out.write(1); throw CancellationException("synthetic cancellation") } }
        val second = MemorySession()
        val vm = setup(first, second)
        vm.downloadTo(entry, destination)
        waitUntil { first.downloads == 1 && output?.channel?.isOpen == false && vm.transfer.value == null }
        assertTrue(provider.modes.isEmpty()); assertEquals(9L, provider.file.length())
        assertEquals(0, second.downloads); assertNoExportStaging(); assertNoPartial()
    }

    @Test fun exportAndPreviewOfTheSameEntryUseIndependentStagingFiles() {
        val (provider, destination) = exportProvider()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val attempts = AtomicInteger()
        val first = MemorySession().apply { read = { out, _ ->
            if (attempts.incrementAndGet() == 1) {
                out.write(byteArrayOf(1, 2)); firstStarted.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS)) { "Synthetic preview was not released" }
                out.write(byteArrayOf(3, 4))
            } else out.write(payload)
            4
        } }
        val vm = setup(first, MemorySession())
        try {
            vm.openFile(entry)
            waitUntil { firstStarted.count == 0L }
            vm.downloadTo(entry, destination)
            waitUntil { vm.toast.value != null || vm.notice.value != null }
            vm.consumeToast()
            releaseFirst.countDown()
            waitUntil { vm.stack.value.last() is Screen.Preview || vm.notice.value != null || vm.toast.value != null }
            assertTrue("Concurrent export must not damage the preview", vm.stack.value.last() is Screen.Preview)
            assertArrayEquals(payload, cachedFile().readBytes())
            assertArrayEquals(payload, provider.file.readBytes()); assertNoExportStaging(); assertNoPartial()
        } finally { releaseFirst.countDown() }
    }

    @Test fun cancellationWhenTheProviderOpensStopsTheLocalExportCopy() {
        val (provider, destination) = exportProvider()
        val vm = setup(MemorySession(), MemorySession())
        provider.onOpen = { vm.viewModelScope.cancel() }
        vm.downloadTo(entry, destination)
        waitUntil { provider.modes.isNotEmpty() && vm.transfer.value == null }
        // The provider has truncated its new document, but cancellation must prevent copying any bytes.
        waitUntil { vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.isCompleted == true }
        assertEquals(0L, provider.file.length())
        assertNull(vm.toast.value); assertNoExportStaging(); assertNoPartial()
    }

    // ---- ADR-41: the success notice names the file the provider confirms, never the remote one ----

    private data class SavedExport(
        val provider: ExportProvider,
        val vm: AppViewModel,
        val message: AppViewModel.SnackbarMessage,
        val copy: SavedCopy,
    )

    private fun saveAs(displayName: String? = null, queryFails: Boolean = false, spanish: Boolean = true): SavedExport {
        entry = RemoteEntry("informe.pdf", "informe.pdf", false, 4, 1)
        val (provider, destination) = exportProvider()
        provider.displayName = displayName; provider.queryFails = queryFails
        val vm = setup(MemorySession(), MemorySession())
        L.es = spanish
        vm.downloadTo(entry, destination)
        return awaitSavedExport(provider, vm, destination)
    }

    private fun awaitSavedExport(provider: ExportProvider, vm: AppViewModel, destination: Uri): SavedExport {
        fun diagnostic(): String {
            val notice = vm.notice.value?.let { "${it.title}: ${it.message}" }
            val toast = vm.toast.value
            return "notice=$notice, toast=${toast?.text}, savedCopy=${toast?.savedCopy != null}, transfer=${vm.transfer.value}"
        }

        waitUntil(timeoutMessage = { "Save As did not complete within 10 seconds. ${diagnostic()}" }) {
            vm.transfer.value == null && (vm.toast.value != null || vm.notice.value != null)
        }
        val message = vm.toast.value
        val copy = message?.savedCopy
        if (vm.notice.value != null || message == null || copy == null) {
            throw AssertionError("Save As did not produce a SavedCopy. ${diagnostic()}")
        }
        assertEquals("Save As returned a different destination. ${diagnostic()}", destination, copy.uri)
        return SavedExport(provider, vm, message, copy)
    }

    private fun assertDiscloses(toast: String) {
        assertFalse(toast, "informe.pdf" in toast)
        assertFalse(toast, "content://" in toast)
        assertFalse(toast, "app.shareon.synthetic.export" in toast)
    }

    @Test
    @Config(application = HeldPreviewApplication::class)
    fun startupCleanupFinishesBeforeExportStaging() = checkStartupOrder(Operation.EXPORT)

    @Test
    @Config(application = HeldPreviewApplication::class)
    fun startupCleanupFinishesBeforeOpening() = checkStartupOrder(Operation.OPEN)

    @Test
    @Config(application = HeldPreviewApplication::class)
    fun startupCleanupFinishesBeforeSharing() = checkStartupOrder(Operation.SHARE)

    @Test
    @Config(application = HeldPreviewApplication::class)
    fun cancellingWaitingExportLeavesCleanupRunning() = checkStartupOrder(Operation.CANCEL)

    private enum class Operation { EXPORT, OPEN, SHARE, CANCEL }

    private fun checkStartupOrder(operation: Operation) {
        val held = app as HeldPreviewApplication
        val worker = Executors.newSingleThreadExecutor()
        val queue = LinkedBlockingQueue<Runnable>()
        val dispatcher = Executor { queue.add(it) }.asCoroutineDispatcher()
        val main = shadowOf(Looper.getMainLooper())
        fun step() {
            main.idle()
            val task = checkNotNull(queue.poll(10, TimeUnit.SECONDS))
            worker.submit(task).get(10, TimeUnit.SECONDS)
            main.idle()
        }
        try {
            assertTrue(held.started.await(10, TimeUnit.SECONDS))
            val marker = File(held.previewDir, "previous-session")
            marker.parentFile!!.mkdirs()
            marker.writeBytes(previous)
            val (provider, destination) = exportProvider()
            val source = MemorySession()
            val model = createModel(source, MemorySession())
            AppViewModel::class.java.getDeclaredField("io").apply { isAccessible = true }
                .set(model, dispatcher)
            model.openConnection(conn)
            step() // Complete the in-memory listing, leaving only the requested operation to schedule.
            assertFalse(model.browser.value.loading)
            assertNull(model.browser.value.error)
            assertTrue(queue.isEmpty())
            assertTrue(model.policy.allowExport)
            fun exporting() = AppViewModel::class.java.getDeclaredField("exportInProgress")
                .apply { isAccessible = true }.getBoolean(model)
            when (operation) {
                Operation.OPEN -> model.openFile(entry)
                Operation.SHARE -> model.share(entry)
                Operation.EXPORT, Operation.CANCEL -> model.downloadTo(entry, destination)
            }
            step() // Run the first download IO continuation to suspension or return.
            assertEquals(1L, held.finished.count)
            assertTrue(marker.exists())
            assertEquals(0, source.downloads)
            assertTrue(held.previewDir.walkTopDown().none { it.isFile && it != marker })
            assertTrue(provider.modes.isEmpty())
            assertFalse(model.stack.value.last() is Screen.Preview)
            assertNull(model.effect.value)
            assertNull(model.toast.value)
            assertNull(model.notice.value)
            if (operation == Operation.CANCEL) {
                assertTrue(exporting())
                val scope = model.viewModelScope
                scope.cancel()
                step() // Resume the cancelled join.
                step() // NonCancellable export cleanup.
                assertTrue(checkNotNull(scope.coroutineContext[kotlinx.coroutines.Job]).isCompleted)
                assertFalse(exporting())
                assertEquals(1L, held.finished.count)
                assertEquals(0, source.downloads)
                assertTrue(marker.exists())
                assertTrue(held.previewDir.walkTopDown().none { it.isFile && it != marker })
            }
            held.release.countDown()
            assertTrue(held.finished.await(10, TimeUnit.SECONDS))
            assertTrue(held.deleted.get())
            assertFalse(marker.exists())
            when (operation) {
                Operation.CANCEL -> {
                    assertFalse(exporting())
                    assertEquals(0, source.downloads)
                    assertTrue(provider.modes.isEmpty())
                    assertNull(model.toast.value)
                    assertNull(model.effect.value)
                    assertFalse(held.previewDir.exists())
                }
                Operation.EXPORT -> {
                    // Resume staging, hash, write/verify, confirm name, discard temporary.
                    repeat(5) { step() }
                    assertEquals(1, source.downloads)
                    assertFalse(exporting())
                    assertEquals(destination, model.toast.value?.savedCopy?.uri)
                    assertEquals(listOf("wt", "r"), provider.modes)
                    assertArrayEquals(payload, provider.file.readBytes())
                    assertTrue(held.previewDir.walkTopDown().none { it.isFile })
                }
                Operation.OPEN, Operation.SHARE -> {
                    step()
                    assertEquals(1, source.downloads)
                    assertTrue(provider.modes.isEmpty())
                    assertArrayEquals(payload, cachedFile().readBytes())
                    assertNoPartial()
                    if (operation == Operation.OPEN) {
                        assertEquals(Screen.Preview(conn.id, entry.path, cachedFile()), model.stack.value.last())
                        assertNull(model.effect.value)
                    } else {
                        assertEquals(AppViewModel.Effect.Share(cachedFile(), entry.name), model.effect.value)
                        assertFalse(model.stack.value.last() is Screen.Preview)
                    }
                }
            }
            assertNull(model.notice.value)
            assertNull(model.transfer.value)
            assertTrue(queue.isEmpty())
        } finally {
            held.release.countDown()
            worker.shutdownNow()
            assertTrue(held.finished.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun downloadToSuccessShowsTheProviderConfirmedName() {
        val (provider, vm, message, copy) = saveAs(displayName = "viaje.pdf")
        assertEquals("Descargado: viaje.pdf", message.text)
        assertEquals("viaje.pdf", copy.name)
        assertEquals(listOf("wt", "r"), provider.modes)
        assertDiscloses(message.text)
        assertArrayEquals(payload, provider.file.readBytes())
        assertNull(vm.notice.value)
    }

    @Test fun downloadToWithoutConfirmedNameOnlySaysItFinished() {
        val (provider, _, message) = saveAs(displayName = null)
        assertEquals("Descarga completada", message.text)
        assertDiscloses(message.text)
        assertArrayEquals(payload, provider.file.readBytes())
    }

    @Test fun downloadToBlankConfirmedNameOnlySaysItFinished() {
        val (_, vm) = saveAs(displayName = "  ")
        assertEquals("Descarga completada", vm.toast.value?.text)
    }

    @Test fun downloadToNameLookupFailureKeepsTheWrittenDocument() {
        val (provider, vm) = saveAs(queryFails = true)
        assertEquals("Descarga completada", vm.toast.value?.text)
        assertTrue(provider.file.exists())
        assertArrayEquals("The written document must not be deleted", payload, provider.file.readBytes())
        assertNull(vm.notice.value)
    }

    @Test fun downloadToConfirmedNameInEnglish() {
        val (_, vm) = saveAs(displayName = "viaje.pdf", spanish = false)
        assertEquals("Downloaded: viaje.pdf", vm.toast.value?.text)
    }

    @Test fun downloadToWithoutConfirmedNameInEnglish() {
        val (_, vm) = saveAs(displayName = null, spanish = false)
        assertEquals("Download complete", vm.toast.value?.text)
    }

    @Test fun downloadToHostileConfirmedNameNeverShowsAUri() {
        val (_, _, savedMessage) = saveAs(displayName = "content://evil/x.pdf")
        val toast = savedMessage.text
        assertFalse(toast, "content://" in toast)
        assertFalse(toast, "/" in toast.removePrefix("Descargado: "))
    }

    @Test fun downloadToWriteFailureNeverShowsSuccess() {
        val (provider, destination) = exportProvider()
        provider.openFails = true; provider.displayName = "viaje.pdf"
        val vm = setup(MemorySession(), MemorySession())
        vm.downloadTo(entry, destination)
        val failure = assertThrows(AssertionError::class.java) { awaitSavedExport(provider, vm, destination) }

        assertEquals("No se ha podido completar", vm.notice.value?.title)
        assertEquals("No se pudo guardar el archivo. ShareOn no escribió en el documento seleccionado.", vm.notice.value?.message)
        assertNull(vm.toast.value)
        assertNull(vm.savedCopyToOpen.value)
        assertTrue(
            failure.message.orEmpty(),
            failure.message?.contains("did not produce a SavedCopy") == true,
        )
    }

    @Test fun downloadToBlockedByPolicyNeverOpensTheDocument() {
        val (provider, destination) = exportProvider()
        val vm = setup(MemorySession(), MemorySession())
        val rm = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
        shadowOf(rm).setApplicationRestrictions(android.os.Bundle().apply { putBoolean("allow_export", false) })
        app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        waitUntil { !vm.policy.allowExport }
        vm.downloadTo(entry, destination)
        val failure = assertThrows(AssertionError::class.java) { awaitSavedExport(provider, vm, destination) }
        assertEquals("Tu empresa no permite esta acción", vm.toast.value?.text)
        assertNull(vm.toast.value?.savedCopy)
        assertNull(vm.notice.value)
        assertTrue(
            failure.message.orEmpty(),
            failure.message?.contains("did not produce a SavedCopy") == true,
        )
        assertTrue(provider.modes.isEmpty()); assertEquals(9L, provider.file.length())
    }

    @Test fun opensTheExactSavedDocumentWithOnlyAReadGrant() {
        val (provider, destination) = exportProvider()
        provider.displayName = "renamed.pdf"
        provider.mimeType = "application/pdf"
        val remote = MemorySession()
        val vm = setup(remote, MemorySession())
        vm.downloadTo(entry, destination)
        val (_, _, message, exportedCopy) = awaitSavedExport(provider, vm, destination)
        vm.openSavedCopy(message)

        val copy = checkNotNull(vm.savedCopyToOpen.value)
        assertSame(exportedCopy, copy)
        var launched: Intent? = null
        assertNull(runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { launched = it } })
        val intent = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(destination, intent.data)
        assertEquals("application/pdf", intent.type)
        val uriGrantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and uriGrantFlags)
        val newTaskFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        assertEquals(newTaskFlags, intent.flags and newTaskFlags)
        val input = checkNotNull(app.contentResolver.openInputStream(checkNotNull(intent.data)))
        assertArrayEquals(payload, input.use { it.readBytes() })
        assertEquals(1, remote.downloads)
        assertNull(vm.toast.value)

        vm.consumeSavedCopy(copy)
        vm.openSavedCopy(message)
        assertNull("A consumed action cannot open again", vm.savedCopyToOpen.value)
    }

    @Test fun replacingTheNoticeInvalidatesTheOldDownloadAction() {
        val (_, vm, previous) = saveAs(displayName = "viaje.pdf")
        vm.toast("New notice")

        vm.openSavedCopy(previous)

        assertNull(vm.savedCopyToOpen.value)
        assertEquals("New notice", vm.toast.value?.text)
    }

    @Test fun policyWithdrawnBeforeOpeningBlocksTheSavedCopyWithoutABroadcast() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        val restrictions = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
        shadowOf(restrictions).setApplicationRestrictions(android.os.Bundle().apply { putBoolean("allow_export", false) })
        assertTrue("No broadcast has updated the cached policy yet", vm.policy.allowExport)

        val message = runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { fail("Blocked copy reached Android") } }

        assertEquals("Tu empresa no permite abrir archivos en otras apps", message)
        assertEquals(listOf("wt", "r"), provider.modes)
        assertArrayEquals(payload, provider.file.readBytes())
    }

    @Test fun policyWithdrawnWhilePreparingTheIntentStillBlocksLaunch() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        val restrictions = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
        provider.onOpen = {
            shadowOf(restrictions).setApplicationRestrictions(android.os.Bundle().apply { putBoolean("allow_export", false) })
        }

        val message = runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { fail("Blocked copy reached Android") } }

        assertEquals("Tu empresa no permite abrir archivos en otras apps", message)
        assertEquals(listOf("wt", "r", "r"), provider.modes)
    }

    @Test fun missingSavedDocumentDoesNotStartAnActivity() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        assertTrue(provider.file.delete())

        val message = runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { fail("Missing file reached Android") } }

        assertEquals("La copia guardada ya no está disponible", message)
    }

    @Test fun noCompatibleViewerReportsTheProblemAndKeepsTheCopy() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf", spanish = false)

        val message = runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { throw ActivityNotFoundException() } }

        assertEquals("No app can open this file", message)
        assertArrayEquals(payload, provider.file.readBytes())
    }

    @Test fun savedCopyOpeningRecordsTheExistingSiemOutcomesWithoutDocumentIdentifiers() {
        val auditor = Auditor(app, Executor { it.run() })
        ShareonApp::class.java.getDeclaredField("auditor").apply { isAccessible = true }.set(app, auditor)
        val (_, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        val restrictions = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
        val config = android.os.Bundle().apply { putString("audit_endpoint", "https://siem.invalid/events") }
        shadowOf(restrictions).setApplicationRestrictions(config)
        runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {} }
        runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { throw ActivityNotFoundException() } }
        config.putBoolean("allow_export", false)
        shadowOf(restrictions).setApplicationRestrictions(config)
        runBlocking { launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { fail("Blocked copy reached Android") } }

        val events = auditor.log.peek(10).filter { it.action.key == "export_open_with" }
        assertEquals(listOf("success", "failure", "blocked"), events.map { it.outcome.key })
        assertEquals(listOf("", "no_viewer", "allow_export=false"), events.map { it.detail })
        assertTrue(events.all { it.path.isEmpty() && it.target.isEmpty() && it.connectionId.isEmpty() })
    }

    @Test fun finishingAnOlderOpenKeepsTheNewerActivityRequest() {
        val (_, vm, savedMessage) = saveAs(displayName = "viaje.pdf")
        vm.openSavedCopy(savedMessage)
        val old = checkNotNull(vm.savedCopyToOpen.value)
        vm.openPrivacyPolicy()
        val new = checkNotNull(vm.effect.value)

        vm.consumeSavedCopy(old)

        assertSame(new, vm.effect.value)
        vm.consumeEffect(new)
        assertNull(vm.effect.value)
    }

    @Test fun lockingDuringTheProviderReadPreventsAnExternalLaunch() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        app.local.setAppLock(true)
        waitUntil { vm.lockEnabled.value }
        provider.onOpen = { vm.onBackgrounded() }

        val message = runBlocking {
            launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) { fail("A locked app must not launch a viewer") }
        }

        assertNull(message)
        assertTrue(vm.locked.value)
        assertEquals(listOf("wt", "r", "r"), provider.modes)
    }

    @Test fun resumingWhileTheProviderIsStillRespondingDoesNotReplayTheOpen() {
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        provider.onOpen = {
            foreground.lifecycle.currentState = Lifecycle.State.STARTED
            foreground.lifecycle.currentState = Lifecycle.State.RESUMED
        }

        val message = runBlocking {
            launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {
                fail("Returning to foreground must not replay the open")
            }
        }

        assertNull(message)
        assertEquals(listOf("wt", "r", "r"), provider.modes)
    }

    @Test fun aLockCycleSilentlyCancelsTheOpenEvenWhenPolicyWasWithdrawn() {
        val auditor = Auditor(app, Executor { it.run() })
        ShareonApp::class.java.getDeclaredField("auditor").apply { isAccessible = true }.set(app, auditor)
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        app.local.setAppLock(true)
        waitUntil { vm.lockEnabled.value }
        val restrictions = app.getSystemService(android.content.Context.RESTRICTIONS_SERVICE) as android.content.RestrictionsManager
        provider.onOpen = {
            vm.onBackgrounded()
            vm.onUnlocked()
            shadowOf(restrictions).setApplicationRestrictions(android.os.Bundle().apply {
                putString("audit_endpoint", "https://siem.invalid/events")
                putBoolean("allow_export", false)
            })
        }

        val message = runBlocking {
            launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {
                fail("Unlocking must not replay the open")
            }
        }

        assertNull(message)
        assertTrue(auditor.log.peek(10).none { it.action.key == "export_open_with" })
    }

    @Test fun savedCopyDoesNotDisplaceAPendingActivityRequest() {
        val (_, vm, message, copy) = saveAs(displayName = "viaje.pdf")
        vm.openPrivacyPolicy()
        val previous = checkNotNull(vm.effect.value)

        vm.openSavedCopy(message)

        assertSame(previous, vm.effect.value)
        assertSame(copy, vm.savedCopyToOpen.value)
    }

    private fun restrictionsShadow(): UnreadableRestrictionsShadow =
        Shadow.extract(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager)

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun unreadablePolicyBeforeOpeningDoesNotPermitTheSavedCopy() {
        val restrictions = restrictionsShadow()
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        restrictions.unreadable = true
        try {
            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {
                    fail("An unreadable policy must not grant access")
                }
            }

            assertEquals("No se pudo comprobar la política de exportación", message)
            assertEquals(listOf("wt", "r"), provider.modes)
        } finally {
            restrictions.unreadable = false
        }
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun unreadablePolicyAfterPreparingDoesNotPermitTheSavedCopy() {
        val restrictions = restrictionsShadow()
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        provider.onOpen = { restrictions.unreadable = true }
        try {
            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {
                    fail("An unreadable policy must not grant access")
                }
            }

            assertEquals("No se pudo comprobar la política de exportación", message)
            assertEquals(listOf("wt", "r", "r"), provider.modes)
        } finally {
            restrictions.unreadable = false
        }
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun losingFocusWhileCheckingFinalPolicyDoesNotLaunchTheViewer() {
        val restrictions = restrictionsShadow()
        val (provider, _, _, copy) = saveAs(displayName = "viaje.pdf")
        val focused = AtomicBoolean(true)
        provider.onOpen = { restrictions.onRead = { focused.set(false) } }
        try {
            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, canLaunch = focused::get) {
                    fail("Focus was lost before Android received the launch")
                }
            }

            assertNull(message)
            assertFalse(focused.get())
        } finally {
            restrictions.onRead = {}
        }
    }

    @Test fun backgroundingDropsAPendingOpenBeforeTheActivityHandlesIt() {
        val (_, vm, savedMessage) = saveAs(displayName = "viaje.pdf")
        vm.openSavedCopy(savedMessage)
        assertNotNull(vm.savedCopyToOpen.value)

        vm.onBackgrounded()

        assertNull(vm.savedCopyToOpen.value)
    }

    @Test fun backgroundingExpiresAnUndeliveredSavedCopyAction() {
        val (_, vm, oldMessage) = saveAs(displayName = "viaje.pdf")

        vm.onBackgrounded()
        vm.openSavedCopy(oldMessage)

        assertNull(vm.savedCopyToOpen.value)
        assertNull(vm.toast.value)
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun aDenialPublishedAfterTheBackgroundPolicyReadStillBlocksTheViewer() {
        val restrictions = restrictionsShadow()
        val (provider, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        val finalRead = AtomicBoolean(false)
        provider.onOpen = { restrictions.onRead = { finalRead.set(true) } }
        try {
            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, canLaunch = {
                    if (finalRead.getAndSet(false)) {
                        restrictions.onRead = {}
                        restrictions.setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", false) })
                        app.config.reload()
                    }
                    true
                }) {
                    fail("A newer applied denial must prevent the read grant")
                }
            }

            assertEquals("Tu empresa no permite abrir archivos en otras apps", message)
            assertFalse(vm.policy.allowExport)
            assertArrayEquals(payload, provider.file.readBytes())
        } finally {
            restrictions.onRead = {}
            restrictions.setApplicationRestrictions(Bundle.EMPTY)
        }
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun aFailedOrdinaryRefreshAfterTheBackgroundPolicyReadStillBlocksTheViewer() {
        val restrictions = restrictionsShadow()
        val (provider, _, _, copy) = saveAs(displayName = "viaje.pdf")
        val finalRead = AtomicBoolean(false)
        provider.onOpen = { restrictions.onRead = { finalRead.set(true) } }
        try {
            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, canLaunch = {
                    if (finalRead.getAndSet(false)) {
                        restrictions.onRead = {}
                        restrictions.unreadable = true
                        app.config.reload()
                    }
                    true
                }) {
                    fail("A failed ordinary refresh must not authorize the read grant")
                }
            }

            assertEquals("No se pudo comprobar la política de exportación", message)
            assertArrayEquals(payload, provider.file.readBytes())
        } finally {
            restrictions.onRead = {}
            restrictions.unreadable = false
        }
    }

    @Test
    @Config(shadows = [UnreadableRestrictionsShadow::class])
    fun aFailedPolicyReadKeepsTheLastDenialAndDoesNotOpenTheSavedCopy() {
        val restrictions = restrictionsShadow()
        val (_, vm, _, copy) = saveAs(displayName = "viaje.pdf")
        restrictions.setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", false) })
        app.config.reload()
        restrictions.unreadable = true
        try {
            app.config.reload()   // e.g. onResume while the binder read fails
            assertFalse("A failed read must keep the last applied policy", app.config.state.value.policy.allowExport)
            assertNull(app.config.appliedExportPolicy())

            val message = runBlocking {
                launchSavedCopy(app, copy, foreground.lifecycle, vm.savedCopyUnlockCheck()) {
                    fail("An unreadable policy must not grant access")
                }
            }

            assertEquals("No se pudo comprobar la política de exportación", message)
            assertFalse(app.config.state.value.policy.allowExport)
        } finally {
            restrictions.unreadable = false
            restrictions.setApplicationRestrictions(Bundle.EMPTY)
        }
    }

    @Test fun uploadRetryReopensANonResettableSourceAtByteZero() {
        val source = File(app.cacheDir, "synthetic-upload.bin").apply { writeBytes(payload) }
        var firstInput: FileInputStream? = null
        var received = byteArrayOf()
        var firstClosedBeforeRetry = false
        var secondInput: FileInputStream? = null
        val first = MemorySession().apply { write = { input, _ -> assertFalse(input.markSupported()); firstInput = input as FileInputStream; input.read(); input.read(); disconnected() } }
        val second = MemorySession().apply { write = { input, _ -> secondInput = input as FileInputStream; firstClosedBeforeRetry = !firstInput!!.channel.isOpen; received = input.readBytes(); received.size.toLong() } }
        val vm = setup(first, second)
        vm.upload(listOf(Uri.fromFile(source)))
        waitUntil { second.uploads == 1 && vm.transfer.value == null && vm.toast.value != null }
        assertArrayEquals(payload, received)
        assertTrue(firstClosedBeforeRetry); assertNotSame(firstInput, secondInput)
        assertFalse(secondInput!!.channel.isOpen)
        assertEquals(1, first.uploads); assertEquals(1, second.uploads)
    }

    @Test fun uploadRepeatedFailureClosesTheSourceForEachAttempt() {
        val source = File(app.cacheDir, "synthetic-upload-fail.bin").apply { writeBytes(payload) }
        var firstInput: FileInputStream? = null
        var secondInput: FileInputStream? = null
        var firstClosedBeforeRetry = false
        val first = MemorySession().apply { write = { input, _ -> firstInput = input as FileInputStream; input.read(); disconnected() } }
        val second = MemorySession().apply { write = { input, _ -> secondInput = input as FileInputStream; firstClosedBeforeRetry = !firstInput!!.channel.isOpen; input.read(); disconnected() } }
        val vm = setup(first, second)
        vm.upload(listOf(Uri.fromFile(source))); waitUntil { vm.notice.value != null }
        assertTrue(firstClosedBeforeRetry); assertNotSame(firstInput, secondInput)
        assertFalse(secondInput!!.channel.isOpen); assertNull(vm.transfer.value)
        assertEquals(1, first.uploads); assertEquals(1, second.uploads)
    }

    @Test fun uploadCancellationClosesTheSourceWithoutRetryOrStuckProgress() {
        val source = File(app.cacheDir, "synthetic-upload-cancel.bin").apply { writeBytes(payload) }
        var inputStream: FileInputStream? = null
        val first = MemorySession().apply { write = { input, progress -> inputStream = input as FileInputStream; input.read(); progress?.invoke(1, 4); throw CancellationException("synthetic cancellation") } }
        val second = MemorySession()
        val vm = setup(first, second)
        vm.upload(listOf(Uri.fromFile(source)))
        waitUntil { first.uploads == 1 && inputStream?.channel?.isOpen == false && vm.transfer.value == null }
        assertEquals(0, second.uploads); assertNull(vm.transfer.value)
    }
}
