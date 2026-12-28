package app.shareon.core

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator

@RunWith(Parameterized::class)
class SftpDiagnosticsTest(private val spanish: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "es={0}") fun languages() = listOf(true, false)
    }

    private fun diagnose(pin: String, mismatch: SmbError? = null, sshPort: Int? = null): String {
        val previous = L.es
        try {
            L.es = spanish
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                val c = SmbConnection("fixture", "fixture", "127.0.0.1", "/base-marker", username = "fixture",
                    protocol = Protocol.SFTP, hostKey = pin, port = sshPort ?: listener.localPort)
                var checks = 0
                val report = Diagnostics.run(c, "fixture", rejection = {
                    // In the sign-in step inject only the SSH peer failure, after DNS and TCP.
                    if (++checks == 4 && mismatch != null) throw mismatch
                    null
                })
                val error = requireNotNull(report.error)
                assertEquals(ErrorKind.HOST_KEY_MISMATCH, error.kind)
                assertNull(error.cause)
                assertEquals(error.kind.name, error.technical)
                val detail = report.steps.last().detail
                assertEquals(error.userMessage + "\n" + error.kind.name, detail)
                for (marker in listOf(pin, c.host, c.share, "peer-marker", "unsupported host_key")) {
                    assertFalse(detail.contains(marker))
                }
                return detail
            }
        } finally { L.es = previous }
    }

    @Test fun invalidFormatExplainsHowToConfigureThePin() {
        val detail = diagnose("SHA256:invalid-marker")
        assertTrue(detail.contains(if (spanish) "formato SHA256" else "SHA256:… format"))
        assertFalse(detail.contains(if (spanish) "ataque" else "attack"))
    }

    @Test fun legacyMd5RequiresSha256() {
        val detail = diagnose("MD5:" + List(16) { "ab" }.joinToString(":"))
        assertTrue(detail.contains(if (spanish) "MD5, que ya no se admite" else "MD5, which is no longer supported"))
        assertTrue(detail.contains("SHA256"))
        assertFalse(detail.contains(if (spanish) "ataque" else "attack"))
    }

    @Test fun differentKeyWarnsWithoutEchoingThePeer() {
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pin = HostKeys.sha256(generator.generateKeyPair().public)
        val seen = generator.generateKeyPair().public
        assertFalse(HostKeys.matches(pin, seen))
        val detail = diagnose(pin, SmbError(ErrorKind.HOST_KEY_MISMATCH, "peer-marker /base-marker", "server ${HostKeys.sha256(seen)}"))
        assertFalse(detail.contains(HostKeys.sha256(seen)))
        // When an isolated OpenSSH fixture is supplied, also exercise sshj and SftpSession end to end.
        System.getenv("SHAREON_TEST_SSH_PORT")?.toInt()?.let { port ->
            assertEquals(detail, diagnose(pin, sshPort = port))
            println("OpenSSH loopback mismatch confirmed es=$spanish")
        }
        assertTrue(detail.contains(if (spanish) "ataque (intermediario)" else "man-in-the-middle attack"))
        assertTrue(detail.contains(if (spanish) "no se ha enviado la contraseña" else "password was not sent"))
    }
}
