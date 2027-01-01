package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * KNOWN LIMIT (ADR-151), not the wanted behaviour. A LIST row dates a file to the minute, or to the day when it is
 * old. A remote edit that keeps both the size and that date looks like no change, so a local edit replaces it without
 * a conflict. The `...IsOverwrittenSilently` tests record what the app does today: once it is fixed they fail, and
 * then they must expect the same conflict as the controls.
 */
class FtpListPrecisionTest {
    private val minute = "Dec 14 17:00"
    private val day = "Dec 14  2024"

    @Test fun uploadEditInTheSameMinuteIsOverwrittenSilently() = overwritten(SyncMode.UPLOAD, minute)
    @Test fun bothWaysEditInTheSameMinuteIsOverwrittenSilently() = overwritten(SyncMode.BOTH, minute)
    @Test fun uploadEditOnTheSameDayIsOverwrittenSilently() = overwritten(SyncMode.UPLOAD, day)
    @Test fun bothWaysEditOnTheSameDayIsOverwrittenSilently() = overwritten(SyncMode.BOTH, day)

    /** Controls: the same edits are a conflict as soon as the server reveals a different date. */
    @Test fun uploadEditInTheNextMinuteIsAConflict() = conflict(SyncMode.UPLOAD, listedAfter = "Dec 14 17:01")
    @Test fun bothWaysEditInTheNextMinuteIsAConflict() = conflict(SyncMode.BOTH, listedAfter = "Dec 14 17:01")
    @Test fun uploadEditInTheSameMinuteWithMlstSecondsIsAConflict() = conflict(SyncMode.UPLOAD, minute, seconds = true)
    @Test fun bothWaysEditInTheSameMinuteWithMlstSecondsIsAConflict() = conflict(SyncMode.BOTH, minute, seconds = true)

    private fun overwritten(mode: SyncMode, listed: String) = secondSync(mode, listed, listed, seconds = false) { report, remote, commands ->
        assertEquals(SyncReport(uploaded = 1), report)
        assertEquals("local", remote)
        // The remote copy is never read, so nothing could have noticed the edit.
        assertFalse("RETR" in commands)
    }

    private fun conflict(mode: SyncMode, listedAfter: String, seconds: Boolean = false) =
        secondSync(mode, minute, listedAfter, seconds) { report, remote, commands ->
            assertEquals(SyncReport(conflicts = listOf("file")), report)
            assertEquals("edit", remote)
            assertTrue(commands.none { it in setOf("STOR", "RNFR", "RNTO", "DELE") })
        }

    /** Syncs "base", edits both copies (the remote one keeps its length) and syncs again from the saved state. */
    private fun secondSync(
        mode: SyncMode, listedBefore: String, listedAfter: String, seconds: Boolean,
        check: (SyncReport, String, List<String>) -> Unit,
    ) {
        val listed = AtomicReference(listedBefore)
        val second = AtomicReference("10")
        lateinit var server: FtpStorageServer
        server = FtpStorageServer(
            null, unixList = true,
            directoryListing = {
                server.root.listFiles()!!.joinToString("\r\n") {
                    "-rw-r--r-- 1 user group ${it.length()} ${listed.get()} ${it.name}"
                }
            },
            mlst = if (!seconds) null else { path -> "type=file;modify=202612141700${second.get()}; $path" },
        )
        server.use {
            val file = File(server.root, "file").apply { writeText("base") }
            val local = MemoryFolder(mutableMapOf("file" to "base".toByteArray()))
            server.open().use { remote ->
                val first = SyncEngine(remote, local, mode, null)
                assertEquals(SyncReport(), first.run(""))

                file.writeText("edit")
                listed.set(listedAfter)
                second.set("40")
                local.files["file"] = "local".toByteArray()
                server.commands.clear()

                val report = SyncEngine(remote, local, mode, first.state()).run("")
                println("mode=$mode listed=$listedBefore->$listedAfter seconds=$seconds report=$report commands=${server.commands}")
                assertTrue("LIST" in server.commands)
                assertEquals("local", local.files.getValue("file").decodeToString())
                check(report, file.readText(), server.commands.toList())
            }
        }
    }
}
