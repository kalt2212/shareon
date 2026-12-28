package app.shareon

import android.os.Looper
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.robolectric.shadows.ShadowContentResolver
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.ErrorKind
import app.shareon.core.L
import app.shareon.core.SmbError
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import app.shareon.ui.Screen
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.EOFException
import java.io.ByteArrayInputStream
import java.net.ConnectException
import java.net.ProtocolException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Real ViewModel -> SessionManager -> WebDAV/OkHttp, with only the remote server replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class WebDavTransferRecoveryTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val expectedSha = "001aab1aa1a7209be94a74a42b911a1254823ba782a49bb714e3949924d3db59"
    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").run {
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) { val n = input.read(buffer); if (n < 0) break; update(buffer, 0, n) }
        }
        digest().joinToString("") { "%02x".format(it) }
    }

    private fun await(server: DavServer, description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            server.checkFailure()
            if (condition()) return
            if (System.nanoTime() >= deadline) fail("Timed out waiting for $description")
            // Back off condition polling; fault ordering is controlled by explicit latches, not delays.
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
    }

    private fun scenario(name: String, test: (DavServer, AppViewModel) -> Unit) {
        val application = app
        val server = DavServer()
        // Only lifecycle wiring is replaced: the manager, credentials, policy and protocol client are real.
        val originalManager = application.sessions
        val closerThread = AtomicReference<Thread?>()
        val closer = Executors.newSingleThreadExecutor { task ->
            Thread(task, "synthetic-webdav-session-closer").apply { isDaemon = true; closerThread.set(this) }
        }
        val manager = SessionManager(application::credentialsFor, application.knownHosts, closer,
            rejection = { application.connectionRejection(it) })
        val sessionField = ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        var model: AppViewModel? = null
        var primaryFailure: Throwable? = null
        try {
            sessionField.set(application, manager)
            val conn = SmbConnection("user-loopback-dav", "Synthetic WebDAV", "127.0.0.1", "",
                protocol = Protocol.WEBDAV, port = server.port, encrypt = false)
            application.local.upsert(conn)
            val vm = AppViewModel(application).also { model = it }
            await(server, "connection visible") { vm.connection(conn.id) != null }
            vm.openConnection(conn)
            await(server, "real WebDAV listing") { !vm.browser.value.loading && vm.browser.value.entries.size == 1 }
            test(server, vm)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                }
            }
            cleanup { model?.viewModelScope?.cancel() }
            cleanup { server.close() } // Unblocks owned IO even if the assertion failed before releasing a gate.
            cleanup { model?.let { vm -> await(server, "cancelled ViewModel scope") {
                vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!.isCompleted
            } } }
            cleanup { manager.closeAll() }
            cleanup { closer.shutdown() }
            cleanup {
                assertTrue("Owned session closer must terminate", closer.awaitTermination(5, TimeUnit.SECONDS))
                closerThread.get()?.join(1000)
                assertFalse("Owned session closer thread must stop", closerThread.get()?.isAlive == true)
            }
            cleanup { sessionField.set(application, originalManager) }
            cleanup {
                System.getProperty("shareon.transfer.artifacts")?.let(::File)?.let { dir ->
                    dir.mkdirs()
                    File(dir, "$name.txt").writeText("port=${server.port};gets=${server.gets.get()};puts=${server.puts.get()};firstPutBytes=${server.firstPutBytes.get()};storedBytes=${server.uploaded.get()?.size};putConditions=${server.putConditions};uploadProbes=${server.uploadProbes};preconditionFailures=${server.preconditionFailures.get()};requests=${server.requests};closed=${server.closedVerified};closerTerminated=${closer.isTerminated}\n")
                }
            }
            cleanupFailure?.let { if (primaryFailure == null) throw it else primaryFailure!!.addSuppressed(it) }
        }
    }

    @Test fun tcpResetDownloadRetriesFromByteZeroAndPublishesExactSha256() = scenario("retry-sha256") { server, vm ->
        val interrupted = server.enqueue(Mode.RESET)
        server.enqueue(Mode.COMPLETE)
        vm.openFile(vm.browser.value.entries.single())
        await(server, "first partial bytes delivered to the real client") {
            interrupted.prefixSent.count == 0L && (vm.transfer.value?.done ?: 0) >= server.prefixSize
        }
        assertFalse("An incomplete attempt must not open Preview", vm.stack.value.last() is Screen.Preview)
        interrupted.release.countDown()
        await(server, "complete retry preview") { vm.stack.value.last() is Screen.Preview || vm.notice.value != null }
        val preview = vm.stack.value.last() as? Screen.Preview
        assertNotNull("A reset after partial bytes must reconnect and complete: ${vm.notice.value}", preview)
        assertEquals(server.payload.size.toLong(), preview!!.file.length())
        assertEquals(expectedSha, sha(preview.file))
        assertEquals("Exactly the original GET and one full retry", 2, server.gets.get())
        assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") })
        assertNull(vm.transfer.value)
    }

    private fun previousPreview(server: DavServer, vm: AppViewModel): Screen.Preview {
        server.enqueue(Mode.COMPLETE, ByteArray(server.payload.size) { 0x55 })
        vm.openFile(vm.browser.value.entries.single())
        await(server, "previous complete copy") { vm.stack.value.last() is Screen.Preview || vm.notice.value != null }
        val previous = vm.stack.value.last() as? Screen.Preview
        assertNotNull("Baseline download must succeed before injecting a fault", previous)
        assertEquals("9f5de643e95d7ca0c24f79e77480a996ea65024ab5af229d175704527f4d5275", sha(previous!!.file))
        vm.back()
        assertFalse(vm.stack.value.last() is Screen.Preview)
        // Going back reloads the folder off the main thread: let that listing finish, or it can reach the server
        // after the fault under test and be counted as a request the cancelled transfer made.
        await(server, "folder reload after closing the preview") { !vm.browser.value.loading && vm.browser.value.entries.size == 1 }
        return previous
    }

    @Test fun twoTcpResetsKeepThePreviousPreviewAndRemoveAttemptFiles() = scenario("two-resets") { server, vm ->
        val previous = previousPreview(server, vm)
        val first = server.enqueue(Mode.RESET)
        val second = server.enqueue(Mode.RESET)
        vm.openFile(vm.browser.value.entries.single())
        await(server, "first partial reset attempt") { first.prefixSent.count == 0L && (vm.transfer.value?.done ?: 0) >= server.prefixSize }
        assertEquals("9f5de643e95d7ca0c24f79e77480a996ea65024ab5af229d175704527f4d5275", sha(previous.file))
        first.release.countDown()
        await(server, "second reset response") { second.prefixSent.count == 0L }
        second.release.countDown()
        await(server, "bounded retry failure") { vm.notice.value != null && vm.transfer.value == null }
        assertFalse("Neither incomplete response may open Preview", vm.stack.value.last() is Screen.Preview)
        assertEquals("9f5de643e95d7ca0c24f79e77480a996ea65024ab5af229d175704527f4d5275", sha(previous.file))
        assertTrue("Failed attempts must leave no staging file", app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") })
        assertEquals("One baseline GET plus exactly two failed attempts", 3, server.gets.get())
    }

    @Test fun cancellationAfterPartialWebDavReadDoesNotRetryOrReplaceThePreviousPreview() = scenario("cancel-partial") { server, vm ->
        val previous = previousPreview(server, vm)
        val paused = server.enqueue(Mode.PAUSE_COMPLETE)
        vm.openFile(vm.browser.value.entries.single())
        await(server, "partial bytes before cancellation") { paused.prefixSent.count == 0L && (vm.transfer.value?.done ?: 0) >= server.prefixSize }
        vm.viewModelScope.cancel()
        paused.release.countDown()
        await(server, "cancelled transfer cleanup") { vm.transfer.value == null }
        assertFalse("Cancellation cannot open a new Preview", vm.stack.value.last() is Screen.Preview)
        assertEquals("9f5de643e95d7ca0c24f79e77480a996ea65024ab5af229d175704527f4d5275", sha(previous.file))
        assertTrue("Cancellation must remove staging bytes", app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") })
        assertEquals("Cancellation must not retry", 2, server.gets.get())
    }

    @Test fun gracefulEofDownloadRetriesFromByteZeroAndPublishesExactSha256() = scenario("eof-retry-sha256") { server, vm ->
        val truncated = server.enqueue(Mode.SHORT_BODY)
        server.enqueue(Mode.COMPLETE)
        vm.openFile(vm.browser.value.entries.single())
        await(server, "partial fixed-length body delivered before clean EOF") {
            truncated.prefixSent.count == 0L && (vm.transfer.value?.done ?: 0) >= server.prefixSize
        }
        assertFalse("A truncated response must not open Preview", vm.stack.value.last() is Screen.Preview)
        truncated.release.countDown()
        await(server, "complete retry after clean EOF") { vm.stack.value.last() is Screen.Preview || vm.notice.value != null }
        val preview = vm.stack.value.last() as? Screen.Preview
        assertNotNull("A truncated fixed-length GET must reconnect once: ${vm.notice.value}", preview)
        assertEquals(server.payload.size.toLong(), preview!!.file.length())
        assertEquals(expectedSha, sha(preview.file))
        assertEquals("Exactly the original GET and one full retry", 2, server.gets.get())
        assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") })
        assertNull(vm.transfer.value)
    }

    @Test fun gracefulEofOfFixedLengthGetIsReportedAsDisconnected() = scenario("eof-classification") { server, vm ->
        val truncated = server.enqueue(Mode.SHORT_BODY)
        val entry = vm.browser.value.entries.single()
        val conn = checkNotNull(vm.connection(vm.browser.value.connId))
        val output = ByteArrayOutputStream()
        val result = runBlocking(Dispatchers.IO) {
            runCatching { app.sessions.get(conn).download(entry.path, output) { done, _ ->
                if (done >= server.prefixSize) truncated.release.countDown()
                true
            } }
        }
        val error = result.exceptionOrNull()
        assertTrue("Expected a mapped client failure, got $error", error is SmbError)
        error as SmbError
        assertEquals(error.technical, ErrorKind.DISCONNECTED, error.kind)
        assertEquals(server.prefixSize, output.size().toLong())
        assertEquals(1, server.gets.get())
    }

    @Test fun localOutputProtocolErrorDoesNotTriggerRemoteReconnect() = scenario("local-sink-error") { server, vm ->
        server.enqueue(Mode.COMPLETE)
        val entry = vm.browser.value.entries.single()
        val conn = checkNotNull(vm.connection(vm.browser.value.connId))
        val sinkFailure = ProtocolException("synthetic local output failure")
        val output = object : OutputStream() {
            override fun write(value: Int) { throw sinkFailure }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { throw sinkFailure }
        }
        val result = runBlocking(Dispatchers.IO) {
            runCatching { app.sessions.use(conn) { it.download(entry.path, output) } }
        }
        val error = result.exceptionOrNull()
        assertTrue("Expected a mapped local sink failure, got $error", error is SmbError)
        assertEquals(ErrorKind.UNKNOWN, (error as SmbError).kind)
        assertSame(sinkFailure, error.cause)
        assertEquals("A local sink failure must not send another GET", 1, server.gets.get())
    }

    @Test fun cancellationBeforeGracefulEofDoesNotReconnectOrReplacePreviousCopy() = scenario("cancel-before-eof") { server, vm ->
        val previous = previousPreview(server, vm)
        val truncated = server.enqueue(Mode.SHORT_BODY)
        server.enqueue(Mode.COMPLETE) // Canary: an erroneous retry completes instead of failing the fixture.
        vm.openFile(vm.browser.value.entries.single())
        await(server, "received partial body before cancellation and EOF") {
            truncated.prefixSent.count == 0L && (vm.transfer.value?.done ?: 0) >= server.prefixSize
        }
        val requestsBeforeCancel = server.requests.size
        vm.viewModelScope.cancel()
        truncated.release.countDown()
        await(server, "cancelled EOF cleanup") { vm.transfer.value == null }
        assertEquals("A cancelled EOF must not send another GET", 2, server.gets.get())
        assertEquals("Cancellation must not reopen the WebDAV session", requestsBeforeCancel, server.requests.size)
        assertFalse(vm.stack.value.last() is Screen.Preview)
        assertEquals("9f5de643e95d7ca0c24f79e77480a996ea65024ab5af229d175704527f4d5275", sha(previous.file))
        assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.endsWith(".part") })
    }

    @Test fun tcpResetUploadReopensDocumentAtByteZeroAndStoresExactSha256() = scenario("upload-retry-sha256") { server, vm ->
        val source = File(app.cacheDir, "synthetic-upload-source.bin").apply { writeBytes(server.payload) }
        val authority = "app.shareon.synthetic.upload.recovery"
        val provider = UploadProvider(source)
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        try {
            vm.upload(listOf(Uri.parse("content://$authority/document/upload")))
            await(server, "partial PUT bytes actually received by the server") { server.firstPutReceived.count == 0L }
            assertEquals(server.prefixSize, server.firstPutBytes.get().toLong())
            assertNull("No success before the interrupted PUT is acknowledged", vm.toast.value)
            assertNull(server.uploaded.get())
            server.releaseFirstPut.countDown()
            await(server, "upload retry result") { vm.transfer.value == null && (vm.toast.value != null || vm.notice.value != null) }
            assertNull("A reset with no committed object must retry successfully: ${vm.notice.value}", vm.notice.value)
            val stored = checkNotNull(server.uploaded.get()) { "Successful upload must be stored by the server" }
            assertEquals(server.payload.size, stored.size)
            assertEquals(expectedSha, MessageDigest.getInstance("SHA-256").digest(stored).joinToString("") { "%02x".format(it) })
            assertEquals("Exactly one original PUT and one retry", 2, server.puts.get())
            assertEquals(listOf("/upload.bin", "/upload.bin"), server.putPaths.toList())
            assertEquals("Reopen the document for every attempt", 2, provider.descriptors.size)
            assertTrue("Close failed source before reopening it", provider.firstClosedBeforeReopen.get())
            assertTrue("Every document descriptor must close after the transfer", provider.descriptors.all { !it.fileDescriptor.valid() })
        } finally {
            server.releaseFirstPut.countDown()
            ShadowContentResolver.registerProviderInternal(authority, null)
        }
    }

    @Test fun twoBrokenPipeUploadsFailWithoutSuccessAndCloseBothSources() = scenario("upload-two-resets") { server, vm ->
        server.resetEveryPut = true
        val source = File(app.cacheDir, "synthetic-upload-source.bin").apply { writeBytes(server.payload) }
        val authority = "app.shareon.synthetic.upload.recovery"
        val provider = UploadProvider(source)
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        try {
            vm.upload(listOf(Uri.parse("content://$authority/document/upload")))
            await(server, "first received upload before repeated fault") { server.firstPutReceived.count == 0L }
            server.releaseFirstPut.countDown()
            await(server, "bounded upload failure") { vm.notice.value != null && vm.transfer.value == null }
            assertNull("Failed uploads cannot publish success", vm.toast.value)
            assertNull(server.uploaded.get())
            assertEquals("Exactly two attempts, never a third", 2, server.puts.get())
            assertEquals(2, provider.descriptors.size)
            assertTrue(provider.firstClosedBeforeReopen.get())
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
        } finally { server.releaseFirstPut.countDown(); ShadowContentResolver.registerProviderInternal(authority, null) }
    }

    @Test fun cancellationBeforeUploadResetDoesNotReconnectOrReportSuccess() = scenario("upload-cancel-reset") { server, vm ->
        val source = File(app.cacheDir, "synthetic-upload-source.bin").apply { writeBytes(server.payload) }
        val authority = "app.shareon.synthetic.upload.recovery"
        val provider = UploadProvider(source)
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        try {
            vm.upload(listOf(Uri.parse("content://$authority/document/upload")))
            await(server, "received upload bytes before cancellation") { server.firstPutReceived.count == 0L }
            val requestCount = server.requests.size
            vm.viewModelScope.cancel()
            server.releaseFirstPut.countDown()
            await(server, "cancelled upload cleanup") { vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!.isCompleted }
            assertNull(vm.transfer.value); assertNull(vm.toast.value); assertNull(server.uploaded.get())
            assertEquals("Cancellation must not reopen the remote session", requestCount, server.requests.size)
            assertEquals(1, server.puts.get())
            assertEquals(1, provider.descriptors.size)
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
        } finally { server.releaseFirstPut.countDown(); ShadowContentResolver.registerProviderInternal(authority, null) }
    }

    @Test fun localInputBrokenPipeDoesNotReconnectTheRemoteUpload() = scenario("upload-local-input-error") { server, vm ->
        server.expectSourceAbort = true
        val sourceFailure = SocketException("Broken pipe")
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        val input = object : InputStream() {
            override fun read(): Int = throw AssertionError("Copy should use a bounded buffer")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (reads.incrementAndGet() > 1) throw sourceFailure
                val n = minOf(length, 256 * 1024)
                server.payload.copyInto(bytes, offset, 0, n)
                return n
            }
            override fun close() { closes.incrementAndGet() }
        }
        val conn = checkNotNull(vm.connection(vm.browser.value.connId))
        val failure = runBlocking(Dispatchers.IO) {
            runCatching { app.sessions.use(conn) { session -> input.use { session.upload("upload.bin", it, server.payload.size.toLong()) } } }
        }.exceptionOrNull()
        assertTrue(failure is SmbError)
        assertEquals("A source read failure must not trigger a remote retry", ErrorKind.UNKNOWN, (failure as SmbError).kind)
        assertSame(sourceFailure, failure.cause)
        assertEquals(2, reads.get())
        assertEquals(1, closes.get())
        assertNull(server.uploaded.get())
        await(server, "observed aborted local-source PUT") { server.puts.get() == 1 }
        assertEquals("A local input error cannot create a retry PUT", 1, server.puts.get())
    }

    @Test fun retainedPartialUploadIsNotOverwrittenOnReconnect() = scenario("upload-retained-partial") { server, vm ->
        server.putOutcome = PutOutcome.RETAIN_PARTIAL
        val source = File(app.cacheDir, "synthetic-uncertain-upload.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "partial object stored before connection reset") { server.firstPutReceived.count == 0L }
            assertEquals(server.prefixSize, server.firstPutBytes.get().toLong())
            assertEquals(server.prefixSize.toInt(), checkNotNull(server.uploaded.get()).size)
            assertNull("Unacknowledged partial PUT cannot publish success", vm.toast.value)
            server.releaseFirstPut.countDown()
            await(server, "retained-object result") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
            assertArrayEquals("Reconnect must preserve the server's retained partial object", server.payload.copyOf(server.prefixSize.toInt()), server.uploaded.get())
            assertNotNull("An unacknowledged existing object requires a visible failure", vm.notice.value)
            assertNull("Existing partial object must not count as a successful upload", vm.toast.value)
            assertEquals("Preflight must stop before sending a second PUT", 1, server.puts.get())
            assertTrue(server.uploadProbes.contains("present:${server.prefixSize}"))
            assertEquals("Source is reopened for retry, even when preflight rejects it", 2, provider.descriptors.size)
            assertTrue(provider.firstClosedBeforeReopen.get())
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals("The source document must remain unchanged", expectedSha, sha(source))
        }
    }

    @Test fun committedUploadWithLostAckIsNotOverwrittenOrReportedAsSuccess() = scenario("upload-committed-lost-ack") { server, vm ->
        server.putOutcome = PutOutcome.COMMIT_WITHOUT_ACK
        val source = File(app.cacheDir, "synthetic-uncertain-upload.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "complete PUT actually stored before losing its ACK") { server.firstPutReceived.count == 0L }
            assertEquals(server.payload.size, server.firstPutBytes.get())
            assertArrayEquals(server.payload, server.uploaded.get())
            assertNull("Stored bytes alone are not a successful response", vm.toast.value)
            server.releaseFirstPut.countDown()
            await(server, "lost-ACK result") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
            assertNotNull("Uncertain completion must remain visible to the user", vm.notice.value)
            assertNull("Do not claim success without an ACK", vm.toast.value)
            val stored = checkNotNull(server.uploaded.get())
            assertEquals(expectedSha, MessageDigest.getInstance("SHA-256").digest(stored).joinToString("") { "%02x".format(it) })
            assertEquals("Do not replay a PUT after the object was committed", 1, server.puts.get())
            assertEquals(listOf("/upload.bin"), server.putPaths.toList())
            assertTrue("At most one application reconnect is allowed", provider.descriptors.size in 1..2)
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals(expectedSha, sha(source))
        }
    }

    @Test fun conditionalRetryPreservesRetainedPartialWhenPreflightIsStale() = scenario("upload-stale-probe-conditional") { server, vm ->
        server.putOutcome = PutOutcome.RETAIN_PARTIAL
        server.hideRetainedFromProbe = true
        val source = File(app.cacheDir, "synthetic-uncertain-upload.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "partial PUT retained before stale existence probe") { server.firstPutReceived.count == 0L }
            assertEquals(server.prefixSize, server.firstPutBytes.get().toLong())
            assertNull(vm.toast.value)
            server.releaseFirstPut.countDown()
            await(server, "conditional retry result") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
            assertArrayEquals("A stale probe cannot authorize replacing the partial object", server.payload.copyOf(server.prefixSize.toInt()), server.uploaded.get())
            assertNotNull("A failed conditional PUT requires a visible error", vm.notice.value)
            assertNull(vm.toast.value)
            assertTrue(server.uploadProbes.contains("hidden:${server.prefixSize}"))
            assertEquals("The server must receive and reject exactly one conditional retry", 2, server.puts.get())
            assertEquals(listOf("*", "*"), server.putConditions.toList())
            assertEquals(1, server.preconditionFailures.get())
            assertEquals(2, provider.descriptors.size)
            assertTrue(provider.firstClosedBeforeReopen.get())
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals(expectedSha, sha(source))
        }
    }

    @Test fun absentResponseAfterWholeUploadDoesNotClaimSuccessOrReplay() = scenario("upload-full-body-eof") { server, vm ->
        server.putOutcome = PutOutcome.DISCARD_FULL_EOF
        val source = File(app.cacheDir, "synthetic-response-eof.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "whole request body received before response EOF") {
                server.firstPutReceived.count == 0L && vm.transfer.value?.done == server.payload.size.toLong()
            }
            assertEquals(server.payload.size, server.firstPutBytes.get())
            assertNull(server.uploaded.get()); assertNull(vm.toast.value)
            server.releaseFirstPut.countDown()
            await(server, "uncertain whole-body response result") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
            assertNotNull("Missing acknowledgement must remain a visible uncertain failure", vm.notice.value)
            assertNull("Sent bytes do not establish remote success", vm.toast.value)
            assertNull("The discarded object must not be created by an implicit replay", server.uploaded.get())
            assertEquals(1, server.puts.get()); assertEquals(listOf("*"), server.putConditions.toList())
            assertEquals(1, provider.descriptors.size)
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals(expectedSha, sha(source))
        }
    }

    @Test fun responseEofIsUnknownAndDifferentFromAnInterruptedSocketWrite() = scenario("upload-response-eof-classification") { server, vm ->
        server.putOutcome = PutOutcome.DISCARD_FULL_EOF
        val closes = AtomicInteger()
        val input = object : ByteArrayInputStream(server.payload) {
            override fun close() { closes.incrementAndGet(); super.close() }
        }
        val conn = checkNotNull(vm.connection(vm.browser.value.connId))
        val failure = runBlocking(Dispatchers.IO) {
            runCatching { app.sessions.use(conn) { session -> input.use {
                session.upload("upload.bin", it, server.payload.size.toLong()) { done, total ->
                    if (done == total) server.releaseFirstPut.countDown()
                    true
                }
            } } }
        }.exceptionOrNull()
        assertTrue(failure is SmbError)
        val error = failure as SmbError
        val chain = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
        assertEquals(ErrorKind.UNKNOWN, error.kind)
        assertTrue("The remote response header read must be the EOF cause", chain.any { it is EOFException })
        assertTrue(error.technical.contains("unexpected end of stream"))
        assertEquals(server.payload.size, server.firstPutBytes.get())
        assertEquals(1, server.puts.get()); assertEquals(1, closes.get())
        assertNull(server.uploaded.get())
        System.getProperty("shareon.transfer.artifacts")?.let(::File)?.let { dir ->
            dir.mkdirs()
            File(dir, "response-eof-cause.txt").writeText("kind=${error.kind};causes=${chain.map { it.javaClass.simpleName }};technical=${error.technical}\n")
        }
    }

    @Test fun committedWholeUploadWithResponseEofIsPreservedWithoutFalseSuccess() = scenario("upload-committed-response-eof") { server, vm ->
        server.putOutcome = PutOutcome.COMMIT_FULL_EOF
        val source = File(app.cacheDir, "synthetic-response-eof.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "complete object committed before response EOF") {
                server.firstPutReceived.count == 0L && vm.transfer.value?.done == server.payload.size.toLong()
            }
            assertArrayEquals(server.payload, server.uploaded.get()); assertNull(vm.toast.value)
            server.releaseFirstPut.countDown()
            await(server, "committed-object uncertain response") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
            assertNotNull(vm.notice.value); assertNull(vm.toast.value)
            assertEquals(1, server.puts.get()); assertEquals(listOf("*"), server.putConditions.toList())
            val stored = checkNotNull(server.uploaded.get())
            assertEquals(expectedSha, MessageDigest.getInstance("SHA-256").digest(stored).joinToString("") { "%02x".format(it) })
            assertEquals(1, provider.descriptors.size)
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals(expectedSha, sha(source))
        }
    }

    @Test fun cancellationAfterWholeBodyBeforeResponseEofDoesNotReconnect() = scenario("upload-cancel-response-eof") { server, vm ->
        server.putOutcome = PutOutcome.DISCARD_FULL_EOF
        val source = File(app.cacheDir, "synthetic-response-eof.bin").apply { writeBytes(server.payload) }
        withUncertainUploadSource(source) { provider, uri ->
            vm.upload(listOf(uri))
            await(server, "whole body delivered before explicit lifecycle cancellation") {
                server.firstPutReceived.count == 0L && vm.transfer.value?.done == server.payload.size.toLong()
            }
            val requests = server.requests.size
            vm.viewModelScope.cancel()
            server.releaseFirstPut.countDown()
            await(server, "cancelled response EOF cleanup") { vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!.isCompleted }
            assertNull(vm.notice.value); assertNull(vm.toast.value); assertNull(vm.transfer.value)
            assertEquals(requests, server.requests.size); assertEquals(1, server.puts.get())
            assertNull(server.uploaded.get()); assertEquals(1, provider.descriptors.size)
            assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
            assertEquals(expectedSha, sha(source))
        }
    }

    @Test fun localSourceEofIsNotMistakenForTheRemoteResponseEof() = scenario("upload-local-source-eof") { server, vm ->
        server.expectSourceAbort = true
        val sourceFailure = EOFException("synthetic local input failure")
        val reads = AtomicInteger(); val closes = AtomicInteger()
        val input = object : InputStream() {
            override fun read(): Int = throw AssertionError("Copy must use a bounded buffer")
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (reads.incrementAndGet() > 1) throw sourceFailure
                val count = minOf(length, 256 * 1024)
                server.payload.copyInto(bytes, offset, 0, count)
                return count
            }
            override fun close() { closes.incrementAndGet() }
        }
        val conn = checkNotNull(vm.connection(vm.browser.value.connId))
        val failure = runBlocking(Dispatchers.IO) {
            runCatching { app.sessions.use(conn) { session -> input.use { session.upload("upload.bin", it, server.payload.size.toLong()) } } }
        }.exceptionOrNull()
        assertTrue(failure is SmbError)
        val error = failure as SmbError
        assertSame("The EOF came from the local source, not response parsing", sourceFailure, error.cause)
        assertEquals(ErrorKind.UNKNOWN, error.kind)
        assertFalse(error.technical.contains("unexpected end of stream"))
        assertEquals(2, reads.get()); assertEquals(1, closes.get())
        await(server, "observed aborted local-source PUT") { server.puts.get() == 1 }
        assertEquals(1, server.puts.get()); assertNull(server.uploaded.get())
    }

    @Test fun missingUploadConfirmationHasEnglishGuidance() = unconfirmedNotice("upload-confirmation-en", false, PutOutcome.DISCARD_FULL_EOF)

    @Test fun missingCommittedUploadConfirmationHasSpanishGuidance() = unconfirmedNotice("upload-confirmation-es", true, PutOutcome.COMMIT_FULL_EOF)

    @Test fun localSourceEofAfterLastByteKeepsGenericError() = scenario("upload-local-final-source-eof") { server, vm ->
        val previousLanguage = L.es
        L.es = false
        try {
            server.expectSourceAbort = true
            val sourceFailure = EOFException("synthetic local final read failure")
            val closes = AtomicInteger()
            var position = 0
            var observedProgress = 0L
            val input = object : InputStream() {
                override fun read(): Int = throw AssertionError("Copy must use a bounded buffer")
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (position == server.payload.size) throw sourceFailure
                    val count = minOf(length, server.payload.size - position)
                    server.payload.copyInto(bytes, offset, position, position + count)
                    position += count
                    return count
                }
                override fun close() { closes.incrementAndGet() }
            }
            val conn = checkNotNull(vm.connection(vm.browser.value.connId))
            val failure = runBlocking(Dispatchers.IO) {
                runCatching {
                    app.sessions.use(conn) { session ->
                        input.use { session.upload("upload.bin", it, server.payload.size.toLong()) { done, _ -> observedProgress = done; true } }
                    }
                }
            }.exceptionOrNull()
            assertTrue(failure is SmbError)
            val error = failure as SmbError
            assertSame("The full source still failed before its normal end", sourceFailure, error.cause)
            assertEquals(server.payload.size, position)
            assertEquals(server.payload.size.toLong(), observedProgress)
            assertEquals(ErrorKind.UNKNOWN, error.kind)
            assertEquals("The operation couldn't be completed.", error.userMessage)
            assertEquals(1, closes.get()); assertEquals(1, server.puts.get())
            assertNull(server.uploaded.get())
        } finally { L.es = previousLanguage }
    }

    private fun unconfirmedNotice(name: String, spanish: Boolean, outcome: PutOutcome) = scenario(name) { server, vm ->
        val previousLanguage = L.es
        L.es = spanish
        try {
            server.putOutcome = outcome
            val source = File(app.cacheDir, "synthetic-confirmation-source.bin").apply { writeBytes(server.payload) }
            withUncertainUploadSource(source) { provider, uri ->
                vm.upload(listOf(uri))
                await(server, "whole request body before missing confirmation") {
                    server.firstPutReceived.count == 0L && vm.transfer.value?.done == server.payload.size.toLong()
                }
                val requestCount = server.requests.size
                assertNull(vm.toast.value)
                server.releaseFirstPut.countDown()
                await(server, "specific uncertain-upload notice") { vm.transfer.value == null && (vm.notice.value != null || vm.toast.value != null) }
                val notice = checkNotNull(vm.notice.value)
                assertEquals(if (spanish)
                    "No se recibió confirmación de esta subida. Comprueba el destino antes de volver a enviar el archivo."
                else "No confirmation was received for this upload. Check the destination before sending the file again.", notice.message)
                assertNull(vm.toast.value)
                assertEquals(1, server.puts.get()); assertEquals(requestCount, server.requests.size)
                assertEquals(listOf("*"), server.putConditions.toList())
                if (outcome == PutOutcome.COMMIT_FULL_EOF) {
                    val stored = checkNotNull(server.uploaded.get())
                    assertEquals(expectedSha, MessageDigest.getInstance("SHA-256").digest(stored).joinToString("") { "%02x".format(it) })
                } else assertNull(server.uploaded.get())
                assertEquals(1, provider.descriptors.size)
                assertTrue(provider.descriptors.all { !it.fileDescriptor.valid() })
                assertEquals(expectedSha, sha(source))
            }
        } finally { L.es = previousLanguage }
    }

    private fun withUncertainUploadSource(source: File, test: (UploadProvider, Uri) -> Unit) {
        val authority = "app.shareon.synthetic.upload.uncertain.commit"
        val provider = UploadProvider(source)
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        try { test(provider, Uri.parse("content://$authority/document/upload")) }
        finally { ShadowContentResolver.registerProviderInternal(authority, null) }
    }

    /** Real descriptor-backed, non-resettable input; only document metadata/storage is synthetic. */
    private class UploadProvider(private val file: File) : ContentProvider() {
        val descriptors = CopyOnWriteArrayList<ParcelFileDescriptor>()
        val firstClosedBeforeReopen = AtomicBoolean(false)
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("upload.bin", file.length())) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(mode == "r") { "Upload must only read its source" }
            descriptors.firstOrNull()?.let { firstClosedBeforeReopen.set(!it.fileDescriptor.valid()) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also {
                check(it.fileDescriptor.valid()) { "Synthetic source descriptor must be live on open" }
                descriptors.add(it)
            }
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected source mutation")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected source mutation")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected source mutation")
    }

    private enum class Mode { COMPLETE, RESET, PAUSE_COMPLETE, SHORT_BODY }
    private enum class PutOutcome { DISCARD_PARTIAL, RETAIN_PARTIAL, COMMIT_WITHOUT_ACK, DISCARD_FULL_EOF, COMMIT_FULL_EOF }
    private class Reply(val mode: Mode, val body: ByteArray) {
        val prefixSent = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    /** Tiny strict WebDAV fixture; no external credentials, services or fixed ports. */
    private class DavServer : Closeable {
        val payload = ByteArray(512 * 1024 + 97) { ((it * 37 + 11) % 251).toByte() }
        val prefixSize = 17 * 1024L
        private val listener = openTransferFixtureListener()
        val port = listener.localPort
        private val stopped = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val replies = ConcurrentLinkedQueue<Reply>()
        private val allReplies = CopyOnWriteArrayList<Reply>()
        val gets = AtomicInteger()
        val puts = AtomicInteger()
        val putPaths = CopyOnWriteArrayList<String>()
        val firstPutReceived = CountDownLatch(1)
        val releaseFirstPut = CountDownLatch(1)
        val firstPutBytes = AtomicInteger()
        val uploaded = AtomicReference<ByteArray?>()
        val uploadProbes = CopyOnWriteArrayList<String>()
        val putConditions = CopyOnWriteArrayList<String>()
        val preconditionFailures = AtomicInteger()
        @Volatile var putOutcome = PutOutcome.DISCARD_PARTIAL
        @Volatile var hideRetainedFromProbe = false
        @Volatile var expectSourceAbort = false
        @Volatile var resetEveryPut = false
        val requests = CopyOnWriteArrayList<String>()
        var closedVerified = false; private set
        private val worker = Thread({ serve() }, "synthetic-webdav-transfer").apply { isDaemon = true }
        init {
            try { worker.start() } catch (failure: Throwable) { listener.close(); throw failure }
        }
        fun enqueue(mode: Mode, body: ByteArray = payload) = Reply(mode, body).also { replies.add(it); allReplies.add(it) }
        fun checkFailure() { failure.get()?.let { throw AssertionError("Synthetic WebDAV fixture failed", it) } }
        private fun line(input: InputStream): String {
            val out = StringBuilder()
            while (out.length < 8192) {
                val c = input.read()
                check(c >= 0) { "Unexpected EOF in request headers" }
                if (c == 10) return out.toString().trimEnd('\r')
                out.append(c.toChar())
            }
            error("Oversized synthetic request header")
        }
        private fun serve() {
            try {
                while (!stopped.get()) {
                    val socket = listener.accept().also { sockets.add(it); it.soTimeout = 5000 }
                    try { socket.use { respond(it) } } finally { sockets.remove(socket) }
                }
            } catch (e: Throwable) {
                if (!stopped.get()) failure.compareAndSet(null, e)
            }
        }
        private fun respond(socket: Socket) {
            val input = socket.getInputStream()
            val request = line(input).split(' ')
            check(request.size == 3)
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line(input); if (header.isEmpty()) break
                headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
            }
            val length = headers["content-length"]?.toInt() ?: 0
            val method = request[0]; val path = request[1]
            check(path == "/" || path == "/payload.bin" || path == "/upload.bin")
            requests.add("$method $path")
            val output = socket.getOutputStream()
            fun head(status: String, size: Int, type: String) {
                output.write("HTTP/1.1 $status\r\nContent-Length: $size\r\nContent-Type: $type\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            }
            if (method == "PUT") {
                check(path == "/upload.bin" && length == payload.size)
                if (putOutcome == PutOutcome.DISCARD_PARTIAL) check(headers["if-none-match"] == "*")
                putPaths.add(path)
                putConditions.add(headers["if-none-match"] ?: "absent")
                if (expectSourceAbort) {
                    check(puts.incrementAndGet() == 1) { "Local source failures cannot retry" }
                    // Client intentionally aborts its body after a source IOException. No success or object is committed.
                    try { input.readNBytes(length) } catch (_: SocketException) { /* Expected client abort, only in this explicit scenario. */ }
                    return
                }
                val attempt = puts.incrementAndGet()
                check(attempt <= 2) { "Unexpected third PUT: retry must be bounded" }
                if (attempt > 1 && uploaded.get() != null && headers["if-none-match"] == "*") {
                    check(input.readNBytes(length).size == length)
                    preconditionFailures.incrementAndGet()
                    head("412 Precondition Failed", 0, "text/plain"); output.flush(); return
                }
                when {
                    attempt == 1 || resetEveryPut -> {
                        val receivedSize = when (putOutcome) {
                            PutOutcome.COMMIT_WITHOUT_ACK, PutOutcome.DISCARD_FULL_EOF, PutOutcome.COMMIT_FULL_EOF -> length
                            else -> prefixSize.toInt()
                        }
                        val prefix = input.readNBytes(receivedSize)
                        check(prefix.size == receivedSize && prefix.contentEquals(payload.copyOf(prefix.size)))
                        if (putOutcome in setOf(PutOutcome.RETAIN_PARTIAL, PutOutcome.COMMIT_WITHOUT_ACK, PutOutcome.COMMIT_FULL_EOF)) uploaded.set(prefix)
                        if (attempt == 1) {
                            firstPutBytes.set(prefix.size); firstPutReceived.countDown()
                            check(releaseFirstPut.await(8, TimeUnit.SECONDS)) { "Upload fault boundary was not released" }
                        }
                        if (putOutcome == PutOutcome.DISCARD_FULL_EOF || putOutcome == PutOutcome.COMMIT_FULL_EOF)
                            socket.shutdownOutput() // Graceful response EOF, after reading the complete body.
                        else socket.setSoLinger(true, 0) // Drop the ACK; explicit modes may retain the received object.
                    }
                    else -> {
                        val body = input.readNBytes(length)
                        if (body.size == length) {
                            uploaded.set(body); head("201 Created", 0, "application/octet-stream"); output.flush()
                        }
                    }
                }
                return
            }
            check(length in 0..16384)
            check(input.readNBytes(length).size == length)
            if (path == "/upload.bin") {
                check(method == "PROPFIND" && headers["depth"] == "0")
                val stored = uploaded.get()
                uploadProbes.add(if (stored == null) "absent" else if (hideRetainedFromProbe) "hidden:${stored.size}" else "present:${stored.size}")
                if (stored == null || hideRetainedFromProbe) head("404 Not Found", 0, "text/plain")
                else {
                    val xml = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/upload.bin</d:href>" +
                        "<d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${stored.size}</d:getcontentlength>" +
                        "</d:prop></d:propstat></d:response></d:multistatus>").toByteArray()
                    head("207 Multi-Status", xml.size, "application/xml"); output.write(xml)
                }
                output.flush(); return
            }
            when (method) {
                "PROPFIND" -> {
                    val root = "<d:response><d:href>/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>"
                    val file = "<d:response><d:href>/payload.bin</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${payload.size}</d:getcontentlength></d:prop></d:propstat></d:response>"
                    val xml = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">" +
                        (if (path == "/payload.bin") file else root + if (headers["depth"] == "1") file else "") + "</d:multistatus>").toByteArray()
                    head("207 Multi-Status", xml.size, "application/xml"); output.write(xml); output.flush()
                }
                "GET" -> {
                    check(path == "/payload.bin")
                    val reply = checkNotNull(replies.poll()) { "Unplanned GET: possible extra retry" }; gets.incrementAndGet()
                    val body = reply.body
                    head("200 OK", body.size, "application/octet-stream")
                    if (reply.mode == Mode.COMPLETE) { output.write(body); output.flush(); return }
                    output.write(body, 0, prefixSize.toInt()); output.flush(); reply.prefixSent.countDown()
                    check(reply.release.await(8, TimeUnit.SECONDS)) { "Fault boundary was not released" }
                    if (reply.mode == Mode.SHORT_BODY) { socket.shutdownOutput(); return }
                    if (reply.mode == Mode.RESET) socket.setSoLinger(true, 0)
                    else try { output.write(body, prefixSize.toInt(), body.size - prefixSize.toInt()); output.flush() }
                    catch (_: SocketException) { /* The cancellation case may close its reader first. */ }
                }
                else -> error("Unexpected remote mutation: $method")
            }
        }
        override fun close() {
            stopped.set(true); releaseFirstPut.countDown(); allReplies.forEach { it.release.countDown() }
            listener.close(); sockets.forEach { runCatching { it.close() } }; worker.join(3000)
            check(!worker.isAlive) { "Fixture worker did not stop" }
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                error("Owned fixture endpoint remained open")
            } catch (_: ConnectException) { closedVerified = true }
            checkFailure()
        }
    }
}
