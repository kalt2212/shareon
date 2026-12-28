package app.shareon.core

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicReference

class FtpReplyPrivacyTest {
    @Test fun ftpErrorRepliesKeepStatusWithoutEchoingServerData() {
        for (rejectLogin in listOf(true, false)) {
            Fixture(rejectLogin).use { fixture ->
                val conn = SmbConnection("qa-ftp-privacy", "Synthetic FTP privacy", "127.0.0.1", "",
                    username = "qa-user", port = fixture.port, protocol = Protocol.FTP)
                val failure = runCatching { FtpSession.open(conn, "qa-password", 3) }.exceptionOrNull()
                assertTrue(failure is SmbError)
                val error = failure as SmbError
                assertEquals(if (rejectLogin) ErrorKind.AUTH_FAILED else ErrorKind.ACCESS_DENIED, error.kind)
                assertEquals(if (rejectLogin) "login -> FTP 530" else "TYPE I -> FTP 550", error.technical)
                assertFalse(error.toString().contains("qa-private-ftp-owner"))
                assertFalse(error.toString().contains("qa-private-root"))
            }
        }
    }

    /** Only a control channel; both cases reject connection setup, never read/write remote data. */
    private class Fixture(private val rejectLogin: Boolean) : Closeable {
        private val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val port = listener.localPort.also { check(it != 445 && it != 53682) }
        @Volatile private var client: Socket? = null
        @Volatile private var closing = false
        private val failure = AtomicReference<Throwable>()
        private val worker = Thread({
            try {
                listener.accept().use { socket ->
                    client = socket; socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    val output = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                    fun reply(text: String) { output.write(text + "\r\n"); output.flush() }
                    reply("220 Synthetic QA FTP")
                    while (!closing) {
                        val line = input.readLine() ?: break
                        when (line.substringBefore(' ').uppercase()) {
                            "USER" -> reply("331 Synthetic password required")
                            "PASS" -> reply(if (rejectLogin) "530 qa-private-ftp-owner at /qa-private-root" else "230 Synthetic login accepted")
                            "TYPE" -> reply("550 Permission denied: qa-private-ftp-owner at /qa-private-root")
                            else -> throw AssertionError("Unexpected synthetic FTP setup command")
                        }
                    }
                }
            } catch (e: Throwable) { if (!(closing && e is SocketException)) failure.set(e) }
        }, "owned-ftp-error-privacy").apply { start() }

        override fun close() {
            closing = true; client?.close(); listener.close(); worker.join(6000)
            assertFalse("Own FTP worker must close", worker.isAlive)
            failure.get()?.let { throw AssertionError("Synthetic FTP fixture failed", it) }
            val endpointClosed = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isFailure
            assertTrue(endpointClosed)
            System.getProperty("shareon.transfer.artifacts")?.let { folder ->
                File(folder).mkdirs()
                File(folder, "ftp-error-privacy-${if (rejectLogin) "login" else "type"}.json")
                    .writeText("{\"endpoint_closed\":$endpointClosed,\"worker_stopped\":${!worker.isAlive},\"port\":$port}\n")
            }
        }
    }
}
