package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * One-way sync over real FTP sessions, with a server that has MLSD and with one that only has LIST.
 * A file changed on both sides is a conflict: neither copy is transferred or altered.
 */
class FtpConflictTest {
    @Test fun downloadConflictWithMlsd() = bothChanged(SyncMode.DOWNLOAD, listOnly = false)
    @Test fun downloadConflictWithListOnly() = bothChanged(SyncMode.DOWNLOAD, listOnly = true)
    @Test fun uploadConflictWithMlsd() = bothChanged(SyncMode.UPLOAD, listOnly = false)
    @Test fun uploadConflictWithListOnly() = bothChanged(SyncMode.UPLOAD, listOnly = true)

    @Test fun downloadSameSizeConflictWithMlsd() = bothChanged(SyncMode.DOWNLOAD, listOnly = false, sameSize = true)
    @Test fun downloadSameSizeConflictWithListOnly() = bothChanged(SyncMode.DOWNLOAD, listOnly = true, sameSize = true)
    @Test fun uploadSameSizeConflictWithMlsd() = bothChanged(SyncMode.UPLOAD, listOnly = false, sameSize = true)
    @Test fun uploadSameSizeConflictWithListOnly() = bothChanged(SyncMode.UPLOAD, listOnly = true, sameSize = true)

    @Test fun downloadFirstRunConflictWithMlsd() = firstRun(SyncMode.DOWNLOAD, listOnly = false)
    @Test fun downloadFirstRunConflictWithListOnly() = firstRun(SyncMode.DOWNLOAD, listOnly = true)
    @Test fun uploadFirstRunConflictWithMlsd() = firstRun(SyncMode.UPLOAD, listOnly = false)
    @Test fun uploadFirstRunConflictWithListOnly() = firstRun(SyncMode.UPLOAD, listOnly = true)

    @Test fun downloadSingleEditsWithMlsd() = oneChanged(SyncMode.DOWNLOAD, listOnly = false)
    @Test fun downloadSingleEditsWithListOnly() = oneChanged(SyncMode.DOWNLOAD, listOnly = true)
    @Test fun uploadSingleEditsWithMlsd() = oneChanged(SyncMode.UPLOAD, listOnly = false)
    @Test fun uploadSingleEditsWithListOnly() = oneChanged(SyncMode.UPLOAD, listOnly = true)

    /** @param sameSize the remote edit keeps the length, so only the server's date reveals it. */
    private fun bothChanged(mode: SyncMode, listOnly: Boolean, sameSize: Boolean = false) {
        val minute = AtomicReference("00")
        lateinit var server: FtpStorageServer
        server = if (!sameSize) FtpStorageServer(null, unixList = listOnly) else FtpStorageServer(
            null, unixList = listOnly,
            directoryListing = {
                server.root.listFiles()!!.joinToString("\r\n") {
                    "-rw-r--r-- 1 user group ${it.length()} Dec 14 17:${minute.get()} ${it.name}"
                }
            },
            mlst = if (listOnly) null else { path ->
                "type=file;size=${server.root.resolve("file").length()};modify=2026121417${minute.get()}00; $path"
            },
        )
        server.use {
            val file = server.root.resolve("file").apply { writeText("base") }
            val local = MemoryFolder(mutableMapOf())
            server.open().use { remote ->
                val baseline = baseline(remote, local)
                val remoteEdit = if (sameSize) "edit" else "remote edit"
                file.writeText(remoteEdit)
                minute.set("30")
                local.files["file"] = "local".toByteArray()
                assertConflictTwice(server, remote, local, mode, baseline, remoteEdit)
                assertListing(server, listOnly)
            }
        }
    }

    private fun firstRun(mode: SyncMode, listOnly: Boolean) {
        FtpStorageServer(null, unixList = listOnly).use { server ->
            server.root.resolve("file").writeText("remote edit")
            val local = MemoryFolder(mutableMapOf("file" to "local".toByteArray()))
            server.open().use { remote ->
                assertConflictTwice(server, remote, local, mode, null, "remote edit")
                assertListing(server, listOnly)
            }
        }
    }

    /** Controls: an edit on the source is copied and an edit on the destination alone is kept. */
    private fun oneChanged(mode: SyncMode, listOnly: Boolean) {
        FtpStorageServer(null, unixList = listOnly).use { server ->
            val file = server.root.resolve("file").apply { writeText("base") }
            val local = MemoryFolder(mutableMapOf())
            fun edit(onServer: Boolean, text: String) =
                if (onServer) file.writeText(text) else local.files["file"] = text.toByteArray()
            server.open().use { remote ->
                val fromServer = mode == SyncMode.DOWNLOAD
                val baseline = baseline(remote, local)

                edit(onServer = fromServer, text = "source edit")
                val copy = SyncEngine(remote, local, mode, baseline)
                val copied = copy.run("")
                assertEquals(emptyList<String>(), copied.conflicts + copied.errors)
                assertEquals(if (fromServer) 1 else 0, copied.downloaded)
                assertEquals(if (fromServer) 0 else 1, copied.uploaded)
                assertEquals("source edit", file.readText())
                assertEquals("source edit", local.text())

                edit(onServer = !fromServer, text = "kept")
                val kept = SyncEngine(remote, local, mode, copy.state()).run("")
                assertEquals(SyncReport(), kept)
                assertEquals(if (fromServer) "source edit" else "kept", file.readText())
                assertEquals(if (fromServer) "kept" else "source edit", local.text())
                assertListing(server, listOnly)
            }
        }
    }

    private fun baseline(remote: RemoteSession, local: MemoryFolder): String {
        val seed = SyncEngine(remote, local, SyncMode.DOWNLOAD, null)
        assertEquals(1, seed.run("").downloaded)
        assertEquals("base", local.text())
        return seed.state()
    }

    /** The second run starts from the state the first one saved, as the app does. */
    private fun assertConflictTwice(
        server: FtpStorageServer, remote: RemoteSession, local: MemoryFolder,
        mode: SyncMode, previous: String?, remoteEdit: String,
    ) {
        var state = previous
        repeat(2) { run ->
            server.commands.clear()
            val engine = SyncEngine(remote, local, mode, state)
            val report = engine.run("")
            state = engine.state()
            println("mode=$mode run=$run report=$report commands=${server.commands}")
            assertEquals(SyncReport(conflicts = listOf("file")), report)
            assertEquals(listOf("file"), server.root.list()!!.toList())
            assertEquals(remoteEdit, File(server.root, "file").readText())
            assertEquals("local", local.text())
            assertTrue(server.commands.none { it in setOf("RETR", "STOR", "RNFR", "RNTO", "DELE") })
        }
    }

    /** Proves which listing the session really used. */
    private fun assertListing(server: FtpStorageServer, listOnly: Boolean) =
        assertEquals(listOnly, "LIST" in server.commands)

    private fun MemoryFolder.text() = files.getValue("file").decodeToString()
}
