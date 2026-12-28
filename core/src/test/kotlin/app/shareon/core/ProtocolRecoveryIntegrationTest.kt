package app.shareon.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

/** Opt-in, isolated QA fixture only. No default server, port, account or data is used. */
class ProtocolRecoveryIntegrationTest {
    private fun fixturePort(protocol: String): Int {
        assumeTrue("Explicit synthetic protocol fixture required", System.getProperty("shareon.qa.protocol.enabled") == "true")
        return System.getProperty("shareon.qa.$protocol.port").toInt().also { require(it in 1024..65535) }
    }
    private fun sftp(): SftpSession {
        val port = fixturePort("sftp")
        val pin = System.getenv("SFTP_TEST_FP").orEmpty()
        require(HostKeys.isValidFingerprint(pin)) { "Synthetic server fingerprint required" }
        return SftpSession.open(SmbConnection("qa-sftp", "synthetic", "127.0.0.1", "", username = "ana",
            port = port, protocol = Protocol.SFTP, hostKey = pin), System.getenv("SYNTHETIC_QA_SFTP_PASSWORD"), KnownHosts.Memory())
    }
    private fun smb(id: String = "qa-smb"): SmbSession = SmbSession.open(
        SmbConnection(id, "synthetic", "127.0.0.1", "share1", domain = "AZURE", username = "cuentaazure",
            port = fixturePort("smb"), encrypt = true), System.getenv("SYNTHETIC_QA_SMB_PASSWORD"))
    private fun name() = "protocol-recovery-${UUID.randomUUID()}"
    private fun payload(size: Int) = ByteArray(size) { ((it * 31 + 7) % 251).toByte() }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    /** Deliberately permits full-sized reads and has no reset/mark capability. */
    private fun source(bytes: ByteArray): InputStream = object : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        override fun read() = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int) = delegate.read(b, off, len)
    }
    private fun assertContent(session: RemoteSession, path: String, expected: ByteArray) {
        val actual = ByteArrayOutputStream()
        assertEquals(expected.size.toLong(), session.download(path, actual))
        assertEquals(expected.size, actual.size())
        assertArrayEquals(sha(expected), sha(actual.toByteArray()))
    }
    private fun sftpTransfer(size: Long) {
        val bytes = payload(700_000); val path = name()
        try {
            sftp().use { s ->
                assertTrue(s.isEncrypted)
                source(bytes).use { assertEquals(bytes.size.toLong(), s.upload(path, it, size)) }
                assertContent(s, path, bytes)
            }
        } finally { sftp().use { if (it.exists(path)) it.delete(it.stat(path)) } }
    }
    // A regression to unfragmented sshj writes fails here on a normal full-sized input read.
    @Test fun sftpKnownLengthUploadPreservesLargePayloadSha256() = sftpTransfer(700_000)
    @Test fun sftpUnknownLengthUploadPreservesLargePayloadSha256() = sftpTransfer(-1)

    @Test fun sftpOverwriteShorterPayloadLeavesNoOldTail() {
        val path = name(); val large = payload(700_000); val short = payload(12_345)
        try {
            sftp().use { s ->
                source(large).use { s.upload(path, it, large.size.toLong()) }
                source(short).use { assertEquals(short.size.toLong(), s.upload(path, it, -1, overwrite = true)) }
                assertEquals(short.size.toLong(), s.stat(path).size)
                assertContent(s, path, short)
            }
        } finally { sftp().use { if (it.exists(path)) it.delete(it.stat(path)) } }
    }

    @Test fun sftpCancellationKeepsTypedFailureAndSessionUsable() {
        val path = name(); val small = name(); val bytes = payload(900_000)
        try {
            sftp().use { s ->
                var callbacks = 0; var observed = 0L
                val failure = runCatching {
                    source(bytes).use { input -> s.upload(path, input, bytes.size.toLong(), progress = { done, _ ->
                        callbacks++; observed = done; false
                    }) }
                }.exceptionOrNull()
                assertTrue("Cancellation must remain typed, not become an SSH transport failure", failure is CancellationException)
                assertEquals(1, callbacks); assertTrue(observed in 1 until bytes.size.toLong())
                assertTrue(s.isConnected)
                source(byteArrayOf(7, 8, 9)).use { assertEquals(3L, s.upload(small, it, 3)) }
                assertContent(s, small, byteArrayOf(7, 8, 9))
            }
        } finally { sftp().use { s -> listOf(path, small).forEach { if (s.exists(it)) s.delete(s.stat(it)) } } }
    }

    @Test fun sftpEmptyAndSingleByteUploadsRemainSupported() {
        val path = name()
        try {
            sftp().use { s ->
                source(byteArrayOf()).use { assertEquals(0L, s.upload(path, it, 0)) }; assertContent(s, path, byteArrayOf())
                source(byteArrayOf(23)).use { assertEquals(1L, s.upload(path, it, 1, overwrite = true)) }; assertContent(s, path, byteArrayOf(23))
            }
        } finally { sftp().use { if (it.exists(path)) it.delete(it.stat(path)) } }
    }

    @Test fun sftpServerWriteRefusalIsNotSuccessAndSessionStillWorks() {
        sftp().use { s ->
            val failure = runCatching { source(payload(10)).use { s.upload("read-only/${name()}", it, 10) } }.exceptionOrNull()
            assertTrue(failure is SmbError); assertEquals(ErrorKind.ACCESS_DENIED, (failure as SmbError).kind)
            assertTrue(s.isConnected); assertTrue(s.list("docs").any { it.name == "leeme.txt" })
        }
    }

    private fun smbFolder(block: (SmbSession, String) -> Unit) {
        val dir = "docs/${name()}"
        try { smb().use { s -> assertTrue(s.isEncrypted); s.mkdir(dir); block(s, dir) } }
        finally { smb("qa-cleanup").use { if (it.exists(dir)) it.delete(it.stat(dir)) } }
    }
    // The server has acknowledged deletion; a primed directory must not serve the old lease contents.
    @Test fun smbSameSessionListDropsDeletedEntryImmediately() = smbFolder { s, dir ->
        source(byteArrayOf(1)).use { s.upload("$dir/x.txt", it, 1) }
        assertEquals(listOf("x.txt"), s.list(dir).map { it.name })
        s.delete(s.stat("$dir/x.txt"))
        assertEquals(emptyList<String>(), s.list(dir).map { it.name })
        smb("qa-fresh").use { assertEquals(it.list(dir).map { e -> e.name }, s.list(dir).map { e -> e.name }) }
    }

    @Test fun smbSameSessionListReflectsUploadRenameAndShortOverwrite() = smbFolder { s, dir ->
        assertTrue(s.list(dir).isEmpty())
        source(payload(1024)).use { s.upload("$dir/x.txt", it, 1024) }
        assertEquals(listOf("x.txt"), s.list(dir).map { it.name })
        s.rename("$dir/x.txt", "y.txt")
        assertEquals(listOf("y.txt"), s.list(dir).map { it.name })
        source(byteArrayOf(4, 5)).use { s.upload("$dir/y.txt", it, 2, overwrite = true) }
        assertEquals(2L, s.list(dir).single().size); assertContent(s, "$dir/y.txt", byteArrayOf(4, 5))
    }

    @Test fun smbExistingSessionSeesMutationsAcknowledgedByAnotherSession() = smbFolder { observer, dir ->
        assertTrue(observer.list(dir).isEmpty())
        smb("qa-writer").use { writer ->
            assertTrue(writer.isEncrypted)
            source(byteArrayOf(1, 2)).use { writer.upload("$dir/other.txt", it, 2) }
            assertEquals(listOf("other.txt"), observer.list(dir).map { it.name })
            writer.rename("$dir/other.txt", "renamed.txt")
            assertEquals(listOf("renamed.txt"), observer.list(dir).map { it.name })
            writer.delete(writer.stat("$dir/renamed.txt"))
            assertTrue(observer.list(dir).isEmpty())
        }
    }

    @Test fun smbCachedParentDropsRecursivelyRemovedDirectory() = smbFolder { s, dir ->
        s.mkdir("$dir/child"); source(byteArrayOf(3)).use { s.upload("$dir/child/file.txt", it, 1) }
        assertEquals(listOf("child"), s.list(dir).map { it.name }); assertEquals(listOf("file.txt"), s.list("$dir/child").map { it.name })
        s.delete(s.stat("$dir/child"))
        assertTrue(s.list(dir).isEmpty()); assertFalse(s.exists("$dir/child"))
    }
}
