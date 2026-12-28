package app.shareon

import app.shareon.core.*
import app.shareon.data.SessionManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Keep the edited local A unchanged. Only the original restrictions may authorize its profile CA. */
@RunWith(Parameterized::class)
class SessionProfileRevocationTest(private val change: Change) {
    enum class Change { HOST, PORT, REMOVAL }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun changes() = Change.entries.toList()
        private val tls by lazy { ProfileDavFixture() }
    }

    private inner class Fixture : AutoCloseable {
        private val listener = tls.server.serverSocketFactory.createServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
            .apply { soTimeout = 5000 }
        private val original = SmbConnection("corp", "Managed", "127.0.0.1", "", port = listener.localPort,
            protocol = Protocol.WEBDAVS, managed = true)
        val local = original.copy(name = "Local A")
        @Volatile private var state = ManagedState(listOf(original), Policy(), emptySet(), emptyList(), true, emptyMap())
        var opens = 0
        var closes = 0
        // Intentionally no general rejection callback. The profile guard must suffice by itself.
        val manager = SessionManager(
            credentialsFor = { c ->
                opens++
                Credentials(profileTrust = tls.trust(state, c))
            },
            knownHosts = KnownHosts.Memory(),
            closer = Executor { it.run(); closes++ },
            allowsProfileCa = { state.allowsProfileCa(it) },
        )

        fun revoke() {
            state = when (change) {
                Change.HOST -> state.copy(connections = listOf(original.copy(host = "b.invalid")))
                Change.PORT -> state.copy(connections = listOf(original.copy(port = 1)))
                Change.REMOVAL -> state.copy(connections = emptyList(), removedIds = setOf(original.id))
            }
        }

        private fun <T> serve(block: (SSLSocket) -> T): FutureTask<T> {
            val result = FutureTask {
                (listener.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 5000
                    try {
                        block(socket)
                    } catch (failure: Exception) {
                        // Some client-side failures terminate the test before it awaits the server.
                        System.err.println("Synthetic WebDAV peer failed for $change")
                        failure.printStackTrace(System.err)
                        throw failure
                    }
                }
            }
            thread(name = "profile-dav-loopback", isDaemon = true) { result.run() }
            return result
        }

        // Wait for the opening PROPFIND before changing restrictions. The subsequent read observes
        // the actual pooled socket, so queuing a close without running it is not sufficient.
        fun observeClose(duringOpen: Boolean = false) = serve { peer ->
            val input = peer.inputStream.bufferedReader(Charsets.US_ASCII)
            check(input.readLine().startsWith("PROPFIND "))
            val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            val length = headers.single { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
            repeat(length) { check(input.read() >= 0) }
            if (duringOpen) revoke()
            val body = """<d:multistatus xmlns:d="DAV:"/>"""
            val response = "HTTP/1.1 207 Multi-Status\r\nContent-Type: application/xml\r\nContent-Length: ${body.length}\r\n\r\n$body"
            peer.outputStream.apply { write(response.toByteArray()); flush() }
            input.read()
        }

        fun assertClosed(observation: FutureTask<Int>) {
            assertEquals(1, closes)
            assertEquals("expected EOF, not another request", -1, observation.get(6, TimeUnit.SECONDS).toInt())
        }

        fun assertFreshOpenRejected() {
            val rejected = serve { peer ->
                try {
                    peer.startHandshake()
                    false
                } catch (e: IOException) {
                    // JSSE can see a closed socket instead of a TLS alert when the client rejects the peer.
                    if (e !is SSLException && e !is SocketException) throw e
                    true
                }
            }
            val error = assertThrows(SmbError::class.java) { manager.get(local) }
            assertEquals(ErrorKind.CERTIFICATE, error.kind)
            assertTrue(rejected.get(6, TimeUnit.SECONDS))
            assertEquals(2, opens)
            assertEquals(1, closes)
        }

        // Use the pooled PROPFIND socket for the transfer. No polling, sleeps or policy observer:
        // only the per-block guard can stop the body before the final operation check.
        fun transfer(upload: Boolean) {
            val block = 256 * 1024
            val total = 8 * block
            val firstReceived = CountDownLatch(1)
            val continueDownload = java.util.concurrent.CompletableFuture<Boolean>()
            val observation = serve { peer ->
                val input = peer.inputStream.buffered()
                val output = peer.outputStream
                fun request(method: String): Int {
                    // Read exactly through CRLF CRLF without decoding or losing any body bytes.
                    val headers = StringBuilder()
                    while (!headers.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        check(b >= 0 && headers.length < 16384)
                        headers.append(b.toChar())
                    }
                    check(headers.startsWith("$method "))
                    return headers.lines().firstOrNull { it.startsWith("Content-Length:", true) }
                        ?.substringAfter(':')?.trim()?.toInt() ?: 0
                }
                fun reply(status: String, length: Int) {
                    output.write("HTTP/1.1 $status\r\nContent-Length: $length\r\n\r\n".toByteArray())
                }
                repeat(request("PROPFIND")) { check(input.read() >= 0) }
                val xml = """<d:multistatus xmlns:d="DAV:"/>""".toByteArray()
                reply("207 Multi-Status", xml.size)
                output.write(xml)
                output.flush()

                val bytes = ByteArray(block)
                var transferred = 0
                if (upload) {
                    check(request("PUT") == total)
                    while (transferred < total) {
                        val n = input.read(bytes)
                        if (n < 0) break
                        transferred += n
                        if (transferred >= block) firstReceived.countDown()
                    }
                    if (transferred == total) {
                        reply("201 Created", 0)
                        output.flush()
                    }
                } else {
                    request("GET")
                    reply("200 OK", total)
                    output.write(bytes)
                    output.flush()
                    transferred = block
                    // If the guard is absent the progress callback asks for the rest of the body.
                    if (continueDownload.get(5, TimeUnit.SECONDS)) {
                        repeat(total / block - 1) { output.write(bytes) }
                        output.flush()
                        transferred = total
                    }
                }
                check(input.read() == -1) { "Expected EOF without another request" }
                transferred
            }

            val destination = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, off: Int, len: Int) {
                    super.write(bytes, off, len)
                    if (size() == block) revoke()
                }
            }
            val source = object : ByteArrayInputStream(ByteArray(total)) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    // The second read is in flight. Wait for the peer to receive the first block
                    // before revoking, so at most that second block can still be written.
                    if (pos == block) {
                        check(firstReceived.await(5, TimeUnit.SECONDS))
                        revoke()
                    }
                    return super.read(bytes, off, len)
                }
            }
            var attempts = 0
            try {
                denied {
                    manager.use(local) { session ->
                        attempts++
                        if (upload) session.upload("fixture", source, total.toLong(), overwrite = true)
                        else session.download("fixture", destination) { done, _ ->
                            if (done >= block) continueDownload.complete(true)
                            true
                        }
                    }
                }
            } finally { continueDownload.complete(false) }
            val transferred = observation.get(6, TimeUnit.SECONDS)
            println("$change upload=$upload bytes=$transferred/$total EOF attempts=$attempts opens=$opens closes=$closes")
            assertEquals(1, attempts)
            assertEquals(1, opens)
            assertEquals(1, closes)
            assertTrue("Unexpected byte count $transferred", transferred in block..(if (upload) 2 * block else block))
            if (!upload) assertEquals(block, destination.size())
            listener.soTimeout = 200
            assertThrows(java.net.SocketTimeoutException::class.java) { listener.accept().close() }
        }

        override fun close() {
            manager.closeAll()
            listener.close()
        }
    }

    private fun denied(operation: () -> Unit) {
        val error = assertThrows(SmbError::class.java) { operation() }
        assertEquals(ErrorKind.ACCESS_DENIED, error.kind)
        assertEquals("TLS policy changed", error.technical)
    }

    @Test fun uploadStopsAtFirstProgressCheckAfterRevocation() = Fixture().use { it.transfer(upload = true) }
    @Test fun downloadStopsAtFirstProgressCheckAfterRevocation() = Fixture().use { it.transfer(upload = false) }

    @Test fun changeDuringOpenClosesBeforeHandout() {
        Fixture().use { f ->
            val eof = f.observeClose(duringOpen = true)
            denied { f.manager.get(f.local) }
            f.assertClosed(eof)
            f.assertFreshOpenRejected()
        }
    }

    @Test fun cachedSessionCannotBeReusedEvenBeforeRevalidation() {
        Fixture().use { f ->
            val eof = f.observeClose()
            f.manager.get(f.local)
            assertTrue(f.manager.get(f.local).isConnected)
            assertEquals(1, f.opens)
            assertEquals(0, f.closes)
            f.revoke()
            f.assertFreshOpenRejected()
            f.assertClosed(eof)
        }
    }

    @Test fun deliveredSessionIsDeniedBeforeAnotherRequest() {
        Fixture().use { f ->
            val eof = f.observeClose()
            val session = f.manager.get(f.local)
            f.revoke()
            denied { session.list("") }
            f.assertClosed(eof)
            f.assertFreshOpenRejected()
        }
    }

    @Test fun revalidationEvictsOnceAndInvalidatesDeliveredHandle() {
        Fixture().use { f ->
            val eof = f.observeClose()
            val session = f.manager.get(f.local)
            f.revoke()
            f.manager.revalidate()
            f.assertClosed(eof)
            denied { session.list("") }
            f.assertFreshOpenRejected()
        }
    }
}
