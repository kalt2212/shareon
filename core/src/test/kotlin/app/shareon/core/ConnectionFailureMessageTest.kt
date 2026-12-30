package app.shareon.core

import java.net.InetSocketAddress
import java.net.Socket
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** The same refused connection in every protocol: only SMB may mention SMB and its port 445. */
class ConnectionFailureMessageTest {
    private val language = L.es
    /** Bound but not listening: it refuses connections and no other process can take the port. */
    private val closed = Socket()

    @Before fun reservePort() { closed.bind(InetSocketAddress("127.0.0.1", 0)) }
    @After fun release() { closed.close(); L.es = language }

    private val others = listOf(Protocol.WEBDAV, Protocol.WEBDAVS, Protocol.SFTP, Protocol.FTPS, Protocol.FTP, Protocol.S3)

    private fun conn(protocol: Protocol) = SmbConnection("fixture", "Fixture", "127.0.0.1", "fixture",
        username = "fixture", port = closed.localPort, protocol = protocol)

    private fun openError(protocol: Protocol): SmbError {
        try { Remote.open(conn(protocol), "fixture", KnownHosts.Memory(), 5).close() } catch (e: SmbError) { return e }
        throw AssertionError("$protocol must not connect")
    }

    private fun diagnosticsError(protocol: Protocol): SmbError =
        checkNotNull(Diagnostics.run(conn(protocol), "fixture", tcpTimeoutMs = 5000).error)

    private fun check(protocol: Protocol, smbHelp: String, nextStep: String) {
        for (error in listOf(openError(protocol), diagnosticsError(protocol))) {
            assertEquals("$protocol", ErrorKind.PORT_BLOCKED, error.kind)
            if (protocol == Protocol.SMB) assertTrue(error.userMessage, error.userMessage.contains(smbHelp))
            else {
                assertFalse("$protocol: ${error.userMessage}", error.userMessage.contains("SMB"))
                assertFalse("$protocol: ${error.userMessage}", error.userMessage.contains("445"))
                assertTrue("$protocol: ${error.userMessage}", error.userMessage.contains(nextStep))
            }
        }
    }

    @Test fun smbKeepsItsHelpInSpanish() { L.es = true; check(Protocol.SMB, "En SMB (445)", "") }

    @Test fun smbKeepsItsHelpInEnglish() { L.es = false; check(Protocol.SMB, "For SMB (445)", "") }

    @Test fun otherProtocolsDoNotMentionSmbInSpanish() {
        L.es = true
        others.forEach { check(it, "", "vuelve a intentarlo") }
    }

    @Test fun otherProtocolsDoNotMentionSmbInEnglish() {
        L.es = false
        others.forEach { check(it, "", "try again") }
    }
}
