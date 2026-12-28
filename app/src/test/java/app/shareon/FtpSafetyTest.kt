package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FtpSafetyTest {
    @Test fun stor552() = negative(552)
    @Test fun stor451() = negative(451)
    @Test fun stor553() = negative(553)
    @Test fun retr552() = negative(552, true)

    private fun negative(code: Int, down: Boolean = false) {
        FtpStorageServer(null, finalNegative = code).use { server ->
            val local = MemoryFolder(mutableMapOf())
            for (name in listOf("a", "b")) {
                if (down) File(server.root, name).writeText("data") else local.files[name] = "data".toByteArray()
            }
            server.open().use { session ->
                val sync = SyncEngine(session, local, if (down) SyncMode.DOWNLOAD else SyncMode.UPLOAD, null)
                val report = sync.run("")
                println("final=$code report=$report commands=${server.commands}")
                assertEquals(1, report.errors.size)
                assertEquals(1, report.uploaded + report.downloaded)
                assertTrue(session.isConnected)
                assertTrue("a" !in if (down) local.files.keys else server.root.list()!!.toSet())
                assertEquals("data", if (down) local.files.getValue("b").decodeToString() else File(server.root, "b").readText())
                assertFalse(sync.state().contains("\"a\""))
            }
        }
    }

    @Test fun busyTransferDoesNotBlockConnectionProbe() {
        FtpStorageServer(null).use { server ->
            server.open().use { session ->
                val busy = CountDownLatch(1)
                val release = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val upload = pool.submit<Long> {
                        session.upload("file", "abc".byteInputStream(), 3) { _, _ ->
                            busy.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                    }
                    assertTrue(busy.await(3, TimeUnit.SECONDS))
                    val probe = pool.submit<Boolean> { session.isConnected }
                    assertTrue(probe.get(1, TimeUnit.SECONDS))
                    assertFalse("NOOP" in server.commands)
                    release.countDown()
                    assertEquals(3L, upload.get(5, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                    pool.shutdown()
                    pool.awaitTermination(6, TimeUnit.SECONDS)
                }
            }
        }
    }

    private val regular = "-rw-r--r-- 1 user group 4 Dec 14 17:00 "
    private val directory = "drwxr-xr-x 1 user group 0 Dec 14 17:00 "
    private val link = "lrwxrwxrwx 1 user group 4 Dec 14 17:00 "
    private fun translated(block: (Boolean) -> Unit) {
        val old = L.es
        try { for (es in listOf(true, false)) { L.es = es; block(es) } } finally { L.es = old }
    }

    @Test fun verifyLinksBeforeTraversal() = translated { _ ->
        FtpStorageServer(null, unixList = true, directoryListing = { path ->
            if (path == "/") "${link}shortcut -> real\r\n${directory}real" else "${regular}original"
        }).use { server ->
            File(server.root, "original").writeText("good")
            server.open().use { session ->
                assertTrue(session.list("").any { it.name == "shortcut" })
                for (action in listOf<() -> Unit>(
                    { session.list("shortcut") }, { session.stat("shortcut/original") },
                    { session.download("shortcut/original", ByteArrayOutputStream()) },
                    { session.upload("shortcut/original", "test".byteInputStream(), 4, true) },
                    { session.delete(RemoteEntry("original", "shortcut/original", false, 4, 1)) },
                )) {
                    val error = assertThrows(SmbError::class.java) { action() }
                    assertEquals(L.t("Elige el archivo original. ShareOn no abre enlaces.", "Choose the original file. ShareOn can’t open links."), error.userMessage)
                }
                assertTrue(server.requests.none { it.contains("/shortcut/") || it == "LIST /shortcut" })
                val bytes = ByteArrayOutputStream()
                session.download("real/original", bytes)
                assertEquals("good", bytes.toString())
            }
        }
    }

    @Test fun uncertainTypeIsVisibleButUnreadable() = translated { _ ->
        FtpStorageServer(null, listing = "type=unknown;size=4; item").use { server ->
            server.open().use { session ->
                assertEquals("item", session.list("").single().name)
                val error = assertThrows(SmbError::class.java) { session.download("item", ByteArrayOutputStream()) }
                assertEquals(L.t("No se pudo comprobar el tipo de elemento.", "Couldn’t verify the item type."), error.userMessage)
                assertFalse("RETR" in server.commands)
            }
        }
    }

    @Test fun syncUploadSkipsLinkAndKeepsSibling() = sync(SyncMode.UPLOAD)
    @Test fun syncDownloadSkipsLinkAndKeepsSibling() = sync(SyncMode.DOWNLOAD)
    @Test fun syncBothSkipsLinkAndKeepsSibling() = sync(SyncMode.BOTH)
    private fun sync(mode: SyncMode) = translated { _ ->
        FtpStorageServer(null, unixList = true, extraRows = "${link}blocked -> real").use { server ->
            val local = MemoryFolder(mutableMapOf("blocked" to "keep".toByteArray()))
            if (mode == SyncMode.UPLOAD) local.files["sibling"] = "good".toByteArray()
            else File(server.root, "sibling").writeText("good")
            server.open().use { session ->
                var state: String? = null
                repeat(2) { run ->
                    val engine = SyncEngine(session, local, mode, state)
                    val report = engine.run("")
                    assertEquals(1, report.errors.size)
                    assertEquals(1 - run, report.downloaded + report.uploaded)
                    assertTrue(report.summary, L.t("Sincronización incompleta. Se omitieron enlaces o elementos sin verificar.",
                        "Sync incomplete. Links or unverified items were skipped.") in report.summary)
                    assertNotNull(report.integrityFailure)
                    assertEquals("keep", local.files.getValue("blocked").decodeToString())
                    assertEquals("good", local.files.getValue("sibling").decodeToString())
                    assertEquals("good", File(server.root, "sibling").readText())
                    state = engine.state()
                    assertFalse(state!!.contains("\"blocked\""))
                    assertTrue(server.requests.none { it.startsWith("RETR /blocked") || it.startsWith("RNTO /blocked") })
                }
            }
        }
    }

    @Test fun nestedLinkAfterRegularStopsWholeDelete() = preflight("${link}alias -> target")
    @Test fun incompleteNestedListStopsWholeDelete() = preflight("unparseable entry")
    @Test fun failedNestedListStopsWholeDelete() = preflight(null)
    private fun preflight(nested: String?) = translated { _ ->
        FtpStorageServer(null, unixList = true, directoryListing = { path ->
            when (path) {
                "/" -> "${directory}folder"
                "/folder" -> "${regular}a\r\n${directory}sub"
                else -> nested
            }
        }).use { server ->
            val files = listOf("a", "alias", "target").map { File(server.root, it).apply { writeText("keep") } }
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.delete(RemoteEntry("folder", "folder", true, 0, 0)) }
                assertTrue(server.requests.toString(), server.commands.none { it in setOf("DELE", "RMD") })
                assertTrue(files.all { it.readText() == "keep" })
                assertEquals(L.t("No se borró nada. La carpeta contiene enlaces o no se pudo comprobar todo su contenido.",
                    "Nothing was deleted. The folder contains links or some items couldn’t be verified."), error.userMessage)
            }
        }
    }

    @Test fun changedDuringDeleteStopsBeforeSecondFile() {
        lateinit var first: File
        FtpStorageServer(null, unixList = true, directoryListing = { path ->
            if (path == "/") "${directory}folder" else if (first.exists()) "${regular}a\r\n${regular}b" else "${link}b -> target"
        }).use { server ->
            first = File(server.root, "a").apply { writeText("keep") }
            val second = File(server.root, "b").apply { writeText("keep") }
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.delete(RemoteEntry("folder", "folder", true, 0, 0)) }
                assertFalse(first.exists())
                assertEquals("keep", second.readText())
                assertTrue(error.userMessage, Regex("incomplet|detuvo|stopped", RegexOption.IGNORE_CASE).containsMatchIn(error.userMessage))
                assertFalse("RMD" in server.commands)
            }
        }
    }
    @Test fun linkedRootStopsDeleteBeforeListingItsContents() = translated { _ ->
        FtpStorageServer(null, unixList = true, directoryListing = { "${link}folder -> real" }).use { server ->
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.delete(RemoteEntry("folder", "folder", true, 0, 0)) }
                assertEquals(L.t("No se borró nada. La carpeta contiene enlaces o no se pudo comprobar todo su contenido.",
                    "Nothing was deleted. The folder contains links or some items couldn’t be verified."), error.userMessage)
                assertFalse(server.requests.any { it.startsWith("LIST ") && it.endsWith("/folder") })
                assertTrue(server.commands.none { it in setOf("DELE", "RMD") })
            }
        }
    }

    @Test fun rootLinkBlocksSyncInAllModes() {
        for (mode in SyncMode.entries) {
            FtpStorageServer(null, unixList = true, directoryListing = { "${link}shortcut -> target" }).use { server ->
                val local = MemoryFolder(mutableMapOf("source" to "keep".toByteArray()))
                server.open().use { session ->
                    val engine = SyncEngine(session, local, mode, null)
                    val report = engine.run("shortcut")
                    assertEquals(1, report.errors.size)
                    assertEquals(0, report.downloaded + report.uploaded + report.folders)
                    assertEquals("FTP_SYNC_INCOMPLETE", report.integrityFailure?.name)
                    assertFalse(server.requests.any { it.startsWith("LIST ") && it.endsWith("/shortcut") })
                    assertFalse(engine.state().contains("\"source\""))
                    assertEquals("keep", local.files.getValue("source").decodeToString())
                }
            }
        }
    }

    @Test fun safeFolderCanStillBeDeleted() {
        lateinit var root: File
        FtpStorageServer(null, unixList = true, directoryListing = { path ->
            val names = root.list()!!.toSet()
            when (path) {
                "/" -> "${directory}folder"
                "/folder" -> listOfNotNull(if ("a" in names) "${regular}a" else null,
                    if ("sub" in names) "${directory}sub" else null).joinToString("\r\n")
                "/folder/sub" -> if ("b" in names) "${regular}b" else ""
                else -> error(path)
            }
        }).use { server ->
            root = server.root
            for (name in listOf("folder", "sub")) File(root, name).mkdir()
            for (name in listOf("a", "b")) File(root, name).writeText("data")
            server.open().use { session ->
                session.delete(RemoteEntry("folder", "folder", true, 0, 0))
                assertTrue(root.list()!!.isEmpty())
                assertEquals(2, server.commands.count { it == "RMD" })
                assertEquals(2, server.commands.count { it == "DELE" })
            }
        }
    }

    @Test fun interruptedListCannotLeaveLate226ForNextOperation() {
        FtpStorageServer(null, unixList = true, interruptedList = true).use { server ->
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.list("") }
                assertFalse(session.isConnected)
                assertFalse("NOOP" in server.commands)
            }
        }
    }

    @Test fun failedListingIsNotAnEmptyDirectoryForSync() {
        for (mode in SyncMode.entries) {
            FtpStorageServer(null, unixList = true, directoryListing = { null }).use { server ->
                val local = MemoryFolder(mutableMapOf("source" to "keep".toByteArray()))
                server.open().use { session ->
                    val engine = SyncEngine(session, local, mode, null)
                    val report = engine.run("")
                    assertEquals(1, report.errors.size)
                    assertEquals("FTP_SYNC_INCOMPLETE", report.integrityFailure?.name)
                    assertEquals(0, report.downloaded + report.uploaded)
                    assertEquals(1, server.commands.count { it == "LIST" })
                    assertFalse(server.commands.any { it in setOf("DELE", "RMD", "RETR", "STOR") })
                    assertFalse(engine.state().contains("\"source\""))
                }
            }
        }
    }

    @Test fun linkInPlaceOfFilePreservesEarlierBaselineInEveryMode() {
        for (mode in SyncMode.entries) {
            val changed = java.util.concurrent.atomic.AtomicBoolean()
            FtpStorageServer("TLSv1.3", unixList = true, directoryListing = {
                if (changed.get()) "${link}item -> real" else "${regular}item"
            }).use { server ->
                val original = File(server.root, "item").apply { writeText("keep") }
                val local = MemoryFolder(mutableMapOf())
                server.open().use { session ->
                    val initial = SyncEngine(session, local, SyncMode.DOWNLOAD, null)
                    assertEquals(1, initial.run("").downloaded)
                    val baseline = initial.state()
                    local.files["item"] = "locally edited".toByteArray()
                    changed.set(true)
                    server.commands.clear()
                    repeat(2) {
                        val engine = SyncEngine(session, local, mode, baseline)
                        val report = engine.run("")
                        assertEquals(1, report.errors.size)
                        assertEquals(0, report.downloaded + report.uploaded)
                        assertEquals(baseline, engine.state())
                        assertEquals("locally edited", local.files.getValue("item").decodeToString())
                        assertEquals("keep", original.readText())
                        assertTrue(server.commands.none { it in setOf("RETR", "STOR", "DELE", "SIZE") })
                    }
                }
            }
        }
    }
}
