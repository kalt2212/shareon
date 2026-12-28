package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

class FtpRecoveryTest {
    private val payload = ByteArray(16384) { it.toByte() }
    private fun FtpSession.put(name: String, overwrite: Boolean = true) =
        upload(name, payload.inputStream(), payload.size.toLong(), overwrite)

    @Test fun strictTls12AcceptsPeerFinWithoutPeerAlert() = strict("TLSv1.2", 0)
    @Test fun strictTls13AcceptsPeerFinWithoutPeerAlert() = strict("TLSv1.3", 0)
    @Test fun strictSlowTls13UsesConfiguredTimeout() = strict("TLSv1.3", 5600)

    private fun strict(version: String, delay: Long) {
        FtpStorageServer(version, strictDelay = delay).use { server ->
            server.open().use { session ->
                val start = System.nanoTime()
                assertEquals(payload.size.toLong(), session.put("file"))
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= delay)
                assertArrayEquals(payload, File(server.root, "file").readBytes())
                val stages = server.commands.filter { it in setOf("STOR", "SIZE", "RNFR", "RNTO") }
                assertTrue("SIZE" in stages.subList(stages.indexOf("STOR") + 1, stages.indexOf("RNFR")))
                assertEquals("RNTO", stages.last())
            }
        }
    }

    @Test fun lateDownload226CannotAcknowledgeARejectedDelete() = delayed("226", down = true)
    @Test fun lateUpload226InvalidatesControlBeforeCleanup() = delayed("226")
    @Test fun lateSizeInvalidatesControlBeforeCleanup() = delayed("SIZE")
    @Test fun lateRnfrInvalidatesControlBeforeCleanup() = delayed("RNFR")
    @Test fun lostRntoReportsUncertaintyAndRequiresRecheck() = delayed("RNTO")
    @Test fun lateFtps226CannotAcknowledgeARejectedDelete() = delayed("226", down = true, tls = true)

    private fun delayed(phase: String, down: Boolean = false, tls: Boolean = false) {
        FtpStorageServer(if (tls) "TLSv1.3" else null, delayedReply = phase, rejectDelete = true).use { server ->
            val old = File(server.root, "file").apply { writeText("old") }
            val victim = File(server.root, "protected").apply { writeText("keep") }
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) {
                    if (down) session.download("file", ByteArrayOutputStream()) else session.put("file")
                }
                assertTrue(server.lateReply.await(3, TimeUnit.SECONDS))
                val delete = runCatching { session.delete(RemoteEntry("protected", "protected", false, 4, 1)) }
                println("$phase down=$down error=${error.kind} delete=$delete commands=${server.commands}")
                assertTrue("A delayed reply must never acknowledge DELE", delete.isFailure)
                assertFalse(session.isConnected)
                assertFalse("No cleanup on an uncertain control channel", "DELE" in server.commands)
                assertEquals("keep", victim.readText())
                if (phase == "RNTO") {
                    assertArrayEquals(payload, old.readBytes())
                    assertTrue(error.userMessage, Regex("comprueba|check", RegexOption.IGNORE_CASE).containsMatchIn(error.userMessage))
                    assertTrue(error.userMessage, Regex("inciert|no se (pudo|ha podido) confirmar|uncertain|confirm", RegexOption.IGNORE_CASE).containsMatchIn(error.userMessage))
                } else assertEquals("old", old.readText())
            }
        }
    }

    @Test fun completeStorRefusalKeepsIndependentFileUsable() {
        FtpStorageServer(rejectFirstStore = true).use { server ->
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.put("denied") }
                assertTrue(session.isConnected)
                session.put("allowed", false)
                assertFalse(File(server.root, "denied").exists())
                assertArrayEquals(payload, File(server.root, "allowed").readBytes())
            }
        }
    }

    @Test fun serverMayAllowCreationButRejectOverwrite() {
        FtpStorageServer(rejectOverwrite = true).use { server ->
            val old = File(server.root, "old").apply { writeText("keep") }
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.put("old") }
                assertEquals("keep", old.readText())
                session.put("new", false)
                assertArrayEquals(payload, File(server.root, "new").readBytes())
                assertEquals("keep", old.readText())
            }
        }
    }

    @Test fun unixListLinkCannotBeOverwritten() = unsafe("lrwxrwxrwx 1 user group 4 Dec 14 17:00 file -> real", true)
    @Test fun unknownTypeCannotBeOverwritten() = unsafe("type=unknown;size=4; file", false)
    @Test fun directoryCannotBeOverwritten() = unsafe("type=dir; file", false)
    @Test fun duplicateListingCannotAuthorizeOverwrite() =
        unsafe("type=file;size=4; file\r\ntype=dir; file", false)

    private fun unsafe(listing: String, unix: Boolean) {
        FtpStorageServer(null, listing = listing, unixList = unix).use { server ->
            val old = File(server.root, "file").apply { writeText("keep") }
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.put("file") }
                assertTrue(error.userMessage, Regex("nombre|carpeta|name|folder", RegexOption.IGNORE_CASE).containsMatchIn(error.userMessage))
                assertEquals("keep", old.readText())
                assertTrue(server.commands.none { it in setOf("RNTO", "DELE", "STOR") })
            }
        }
    }

    @Test fun linkCannotBeReadOrDeletedEvenViaStaleEntry() {
        val listing = "lrwxrwxrwx 1 user group 4 Dec 14 17:00 file -> real"
        FtpStorageServer(null, listing = listing, unixList = true).use { server ->
            val old = File(server.root, "file").apply { writeText("keep") }
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.download("file", ByteArrayOutputStream()) }
                assertThrows(SmbError::class.java) { session.delete(RemoteEntry("file", "file", false, 4, 1)) }
                assertEquals("keep", old.readText())
                assertTrue(server.commands.none { it in setOf("RETR", "DELE") })
            }
        }
    }

    @Test fun absentListingSizeIsNotKnownZero() {
        FtpStorageServer(null, listing = "type=file;modify=20261214170000; file", missingSize = true).use { server ->
            File(server.root, "file").writeText("data")
            server.open().use { session ->
                assertTrue(session.list("").single().size < 0)
                val error = assertThrows(SmbError::class.java) { session.download("file", ByteArrayOutputStream()) }
                assertEquals("SIZE_UNAVAILABLE", error.kind.name)
            }
        }
    }

    @Test fun stageThatChangedTypeCannotBePublishedOrRemoved() {
        FtpStorageServer(changedStage = true).use { server ->
            val old = File(server.root, "file").apply { writeText("keep") }
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.put("file") }
                assertEquals("keep", old.readText())
                assertTrue(server.commands.none { it in setOf("DELE", "RNFR", "RNTO") })
            }
        }
    }

    @Test fun incompleteListingCannotAuthorizeOverwritingAnExistingFile() {
        FtpStorageServer(null, listing = "type=file;size=1; other").use { server ->
            val old = File(server.root, "file").apply { writeText("keep") }
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.put("file", false) }
                assertEquals("keep", old.readText())
                assertFalse("STOR" in server.commands)
            }
        }
    }

    @Test fun resetDuringUploadCannotTriggerSessionManagerReplay() {
        FtpStorageServer(resetUpload = true).use { server ->
            val old = File(server.root, "file").apply { writeText("keep") }
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.put("file") }
                assertNotEquals("SessionManager automatically retries DISCONNECTED", ErrorKind.DISCONNECTED, error.kind)
                assertFalse(session.isConnected)
                assertEquals("keep", old.readText())
                assertFalse("RNTO" in server.commands)
            }
        }
    }
}
