package app.shareon.core

import org.junit.Assert.*
import org.junit.Test

/**
 * Key exchange offered by SFTP (ADR-79). sshj 0.40.0 has no post-quantum hybrid, so the classical order is pinned:
 * if a sshj upgrade starts offering mlkem768x25519-sha256 or sntrup761x25519-sha512, this test fails on purpose
 * so the upgrade prefers it in [SftpSession.sshConfig] with the classical algorithms kept as fallback.
 */
class SftpTransportTest {
    private val offered = SftpSession.sshConfig().keyExchangeFactories.map { it.name }

    @Test fun keyExchangeOrderIsPinned() {
        assertEquals(
            listOf(
                "curve25519-sha256", "curve25519-sha256@libssh.org", "diffie-hellman-group-exchange-sha256",
                "ecdh-sha2-nistp521", "ecdh-sha2-nistp384", "ecdh-sha2-nistp256",
            ),
            offered.take(6),
        )
    }

    @Test fun noPostQuantumHybridIsOfferedYetByThisSshj() {
        val pq = offered.filter { it.startsWith("mlkem") || it.startsWith("sntrup") }
        assertTrue("sshj now offers $pq: prefer it in SftpSession.sshConfig() and update this test (ADR-79)", pq.isEmpty())
    }
}
