package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class FtpListingTest {
    private val dir = RemoteEntry("folder", "folder", true, 0, 0)
    private fun File.put(name: String, text: String = "good") =
        resolve(name).apply { parentFile.mkdirs(); writeText(text) }

    private fun FtpStorageServer.hiddenTree() {
        root.put("folder/a.txt")
        root.put("folder/sub/.nomedia", "")
    }

    @Test fun deleteHiddenNestedFile() = deleteHidden(false)
    @Test fun deleteHiddenFolder() = deleteHidden(true)
    private fun deleteHidden(hiddenFolder: Boolean) {
        FtpStorageServer(null, unixList = true, hideDot = true, hierarchy = true).use { server ->
            server.hiddenTree()
            if (hiddenFolder) server.root.put("folder/.cache/.marker")
            server.open().use { remote ->
                val result = runCatching { remote.delete(dir) }
                val remaining = server.root.walkTopDown().map { it.relativeTo(server.root).path }.toList()
                println("hiddenFolder=$hiddenFolder result=$result remaining=$remaining requests=${server.requests}")
                assertTrue("Expected all entries removed, remaining=$remaining", result.isSuccess)
                assertFalse(server.root.resolve("folder").exists())
            }
        }
    }

    @Test fun blockedNameKeepsSiblingReadable() {
        FtpStorageServer(null, unixList = true, hierarchy = true).use { server ->
            val bad = server.root.put("a:b.txt", "untouched")
            server.root.put("valid.txt")
            server.open().use { remote ->
                val listing = remote.list("")
                assertEquals(setOf("a:b.txt", "valid.txt"), listing.map { it.name }.toSet())
                val blocked = listing.single { it.name == bad.name }
                val previous = L.es
                try {
                    L.es = true
                    assertEquals("Nombre no admitido", SmbErrors.message(requireNotNull(blocked.typeProblem)))
                } finally { L.es = previous }
                assertEquals(bad.name, blocked.path)
                assertThrows(SmbError::class.java) { remote.download(blocked.path, ByteArrayOutputStream()) }
                assertThrows(SmbError::class.java) { remote.delete(blocked) }
                assertThrows(SmbError::class.java) { remote.rename(blocked.path, "renamed") }
                assertEquals("untouched", bad.readText())
                assertEquals(4L, remote.stat("valid.txt").size)
                val bytes = ByteArrayOutputStream()
                remote.download("valid.txt", bytes)
                assertEquals("good", bytes.toString())
                assertTrue(server.requests.none { it.contains("a:b.txt") || it.contains("a_b.txt") })
            }
        }
    }

    @Test fun unsupportedNameBlocksDeletionIncludingHidden() = refuseDelete(false)
    @Test fun unreadableRowBlocksDeletionIncludingHidden() = refuseDelete(true)
    private fun refuseDelete(unreadable: Boolean) {
        FtpStorageServer(null, unixList = true, hideDot = true, hierarchy = true,
            extraRows = if (unreadable) "unparseable entry" else null).use { server ->
            server.hiddenTree()
            server.root.put("folder/.cache/item")
            if (!unreadable) server.root.put("folder/sub/a:b.txt")
            fun snapshot() = server.root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(server.root).path to it.digest() }
            val before = snapshot()
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.delete(dir) }
                assertEquals(ErrorKind.FTP_DELETE_BLOCKED, error.kind)
                assertEquals(before, snapshot())
                assertTrue(server.commands.none { it == "DELE" || it == "RMD" })
            }
        }
    }

    @Test fun listFailedOpenPreventsPartialDelete() = failedOpen(true)
    @Test fun mlsdFailedOpenPreventsPartialDelete() = failedOpen(false)
    private fun failedOpen(unix: Boolean) {
        FtpStorageServer(null, unixList = unix, hierarchy = true, unreadableDirectory = "/folder/sub").use { server ->
            server.hiddenTree()
            server.open().use { remote ->
                val listing = remote.list("folder/sub")
                val error = assertThrows(SmbError::class.java) { remote.delete(dir) }
                println("incomplete=${listing is IncompleteListing} error=${error.kind} requests=${server.requests}")
                assertTrue(server.commands.none { it == "DELE" || it == "RMD" })
                assertTrue(listing is IncompleteListing)
                assertEquals(ErrorKind.FTP_DELETE_BLOCKED, error.kind)
                assertEquals("good", server.root.resolve("folder/a.txt").readText())
                assertTrue(server.root.resolve("folder/sub/.nomedia").isFile)
            }
        }
    }

    @Test fun legitimateEmptyDirectoryCanBeDeleted() {
        for (unix in listOf(true, false)) {
            FtpStorageServer(null, unixList = unix, hierarchy = true).use { server ->
                val folder = server.root.resolve("folder")
                assertTrue(folder.mkdir())
                server.open().use { remote ->
                    val listing = remote.list("folder")
                    assertTrue(listing.isEmpty() && listing !is IncompleteListing)
                    remote.delete(dir)
                    assertFalse(folder.exists())
                }
            }
        }
    }

    @Test fun mlstCurrentDirectory() = navigate("type=cdir; /folder")
    @Test fun mlstCurrentDirectoryTrailingSlash() = navigate("type=cdir; /folder/")
    @Test fun mlstDirectoryTrailingSlash() = navigate("type=dir; /folder/")
    @Test fun mlstDifferentDirectory() = navigate("type=dir; /other/folder", false)
    @Test fun mlstDifferentCurrentDirectory() = navigate("type=cdir; /other/folder/", false)
    @Test fun mlstUnsafeDirectories() {
        for (type in listOf("pdir", "file", "unknown", "OS.unix=slink:/x", "OS.unix=symlink")) {
            navigate("type=$type; /folder/", false)
        }
    }

    private fun navigate(row: String, allowed: Boolean = true) {
        FtpStorageServer(null, hierarchy = true, mlst = { row }).use { server ->
            server.root.put("folder/valid")
            server.open().use { remote ->
                if (allowed) {
                    assertEquals(listOf("valid"), remote.list("folder").map { it.name })
                } else {
                    assertThrows(SmbError::class.java) { remote.list("folder") }
                    assertTrue(server.commands.none { it == "MLSD" || it == "LIST" })
                }
                assertTrue("MLST /folder" in server.requests)
            }
        }
    }

    @Test fun mlsdPseudoDirectoriesAreNotChildren() {
        FtpStorageServer(null, extraRows = "type=cdir; /parent/work\r\ntype=pdir; /parent").use { server ->
            server.root.put("valid")
            server.open().use { remote ->
                assertEquals(listOf("valid"), remote.list("").map { it.name })
                remote.upload("new", "copy".byteInputStream(), 4)
                assertEquals("copy", server.root.resolve("new").readText())
            }
        }
    }

    @Test fun missingDirectoryRequiresACompleteParentListing() {
        FtpStorageServer(null, unixList = true).use { server ->
            server.open().use { remote ->
                assertEquals(ErrorKind.NOT_FOUND, assertThrows(SmbError::class.java) { remote.list("missing") }.kind)
                assertEquals(ErrorKind.FTP_UNVERIFIED, assertThrows(SmbError::class.java) { remote.list("missing/child") }.kind)
                assertEquals(ErrorKind.FTP_UNVERIFIED, assertThrows(SmbError::class.java) { remote.list(".hidden") }.kind)
                server.extraRows = "unparseable entry"
                assertEquals(ErrorKind.FTP_UNVERIFIED, assertThrows(SmbError::class.java) { remote.list("uncertain") }.kind)
            }
        }
    }

    @Test fun mlsdLinkTargetWithSpaces() = mlsdLink("OS.unix=slink:/x with spaces")
    @Test fun mlsdSlinkKeepsSiblingUsable() = mlsdLink("OS.unix=slink:/x")
    @Test fun mlsdSymlinkKeepsSiblingUsable() = mlsdLink("OS.unix=symlink")

    @Test fun ambiguousMlsdLinkDoesNotEstablishThatAnotherNameIsAbsent() {
        val row = "type=OS.unix=slink:/srv/destino; raro;perm=r;size=7; enlace-qa"
        FtpStorageServer(null, extraRows = row).use { server ->
            server.root.put("known")
            server.open().use { remote ->
                assertEquals(listOf("known"), remote.list("").map { it.name })
                assertEquals(4L, remote.download("known", ByteArrayOutputStream()))
                assertThrows(SmbError::class.java) {
                    remote.upload("enlace-qa", "copy".byteInputStream(), 4, overwrite = true)
                }
                assertThrows(SmbError::class.java) {
                    remote.upload("known", "copy".byteInputStream(), 4, overwrite = true)
                }
                assertTrue(server.commands.none { it in setOf("STOR", "DELE", "RNFR", "RNTO") })
            }
        }
    }

    private fun mlsdLink(type: String) {
        FtpStorageServer(null, extraRows = "type=$type; alias with space").use { server ->
            server.root.put("valid")
            server.open().use { remote ->
                val listing = remote.list("")
                val link = listing.single { it.name == "alias with space" }
                assertEquals(ErrorKind.FTP_LINK, link.typeProblem)
                assertThrows(SmbError::class.java) { remote.download(link.path, ByteArrayOutputStream()) }
                assertThrows(SmbError::class.java) { remote.delete(link) }
                assertThrows(SmbError::class.java) { remote.list(link.path) }
                assertEquals(4L, remote.download("valid", ByteArrayOutputStream()))
                // A recognized link does not prevent confirming absence of another name.
                remote.upload("new", "copy".byteInputStream(), 4)
                assertEquals("copy", server.root.resolve("new").readText())
                assertTrue(server.requests.none { it.contains("/x") || it == "RETR /alias with space" || it == "DELE /alias with space" })
            }
        }
    }

    @Test fun unknownAbsenceBlocksCreationAndRenameButAllowsReading() {
        FtpStorageServer(null, unixList = true, extraRows = "unparseable entry").use { server ->
            val file = server.root.put("known")
            server.open().use { session ->
                assertEquals(4L, session.download("known", ByteArrayOutputStream()))
                assertThrows(SmbError::class.java) { session.upload("absent", "data".byteInputStream(), 4, false) }
                assertThrows(SmbError::class.java) { session.upload("absent", "data".byteInputStream(), 4, true) }
                assertThrows(SmbError::class.java) { session.mkdir("absent") }
                assertThrows(SmbError::class.java) { session.rename("known", "absent") }
                assertTrue(server.commands.none { it in setOf("MKD", "STOR", "RNFR", "RNTO") })
                assertEquals("good", file.readText())
            }
        }
    }

    @Test fun unsupportedDownload() = sync(SyncMode.DOWNLOAD, false)
    @Test fun unsupportedUpload() = sync(SyncMode.UPLOAD, false)
    @Test fun unsupportedBoth() = sync(SyncMode.BOTH, false)
    @Test fun unreadableDownload() = sync(SyncMode.DOWNLOAD, true)
    @Test fun unreadableUpload() = sync(SyncMode.UPLOAD, true)
    @Test fun unreadableBoth() = sync(SyncMode.BOTH, true)
    private fun sync(mode: SyncMode, unreadable: Boolean) {
        FtpStorageServer(null, unixList = true).use { server ->
            val local = MemoryFolder(mutableMapOf())
            val shared = server.root.put("shared")
            val missing = server.root.put("missing", "prior")
            server.open().use { remote ->
                val initial = SyncEngine(remote, local, SyncMode.DOWNLOAD, null)
                assertEquals(2, initial.run("").downloaded)
                val seed = initial.state()
                val oldReference = seed.substringAfter("\"missing\":").substringBefore(']')
                assertTrue(missing.delete())
                local.files["missing"] = "changed locally".toByteArray()
                val onlyRemote = server.root.put("remoteOnly")
                val blocked = if (unreadable) {
                    server.extraRows = "unparseable entry"
                    null
                } else {
                    local.files["a:b.txt"] = "local copy".toByteArray()
                    server.root.put("a:b.txt", "remote copy")
                }
                if (mode == SyncMode.UPLOAD) local.files["shared"] = "updated".toByteArray()
                else shared.writeText("updated")
                var state = seed
                repeat(2) { attempt ->
                    val engine = SyncEngine(remote, local, mode, state)
                    val report = engine.run("")
                    state = engine.state()
                    println("mode=$mode unreadable=$unreadable run=$attempt report=$report state=$state")
                    assertTrue(report.errors.isNotEmpty())
                    assertEquals(ErrorKind.FTP_SYNC_INCOMPLETE, report.integrityFailure)
                    assertTrue(report.skippedUnverified)
                    assertEquals("updated", shared.readText())
                    assertEquals("updated", local.files.getValue("shared").decodeToString())
                    assertEquals("changed locally", local.files.getValue("missing").decodeToString())
                    if (unreadable) {
                        assertEquals(1 - attempt, report.downloaded + report.uploaded)
                        assertTrue(state.contains("\"missing\":$oldReference]"))
                        assertFalse(missing.exists())
                        assertFalse("remoteOnly" in local.files)
                        assertFalse(state.contains("\"remoteOnly\""))
                        assertTrue(onlyRemote.isFile)
                    } else {
                        assertEquals("local copy", local.files.getValue("a:b.txt").decodeToString())
                        assertEquals("remote copy", requireNotNull(blocked).readText())
                        assertFalse(state.contains("\"a:b.txt\""))
                        assertFalse(server.root.resolve("a_b.txt").exists())
                        if (mode != SyncMode.UPLOAD) assertEquals("good", local.files.getValue("remoteOnly").decodeToString())
                        if (mode != SyncMode.DOWNLOAD) assertEquals("changed locally", missing.readText())
                    }
                }
            }
        }
    }

    @Test fun mixedTimestampPrecisionPreservesLocalEditAndDetectsRemoteChange() {
        val stamp = java.util.concurrent.atomic.AtomicReference("20261214170037")
        FtpStorageServer(null, unixList = true, mlst = { "type=file;size=4;modify=${stamp.get()}; $it" }).use { server ->
            val file = server.root.put("file")
            val local = MemoryFolder(mutableMapOf())
            server.open().use { remote ->
                val seed = SyncEngine(remote, local, SyncMode.DOWNLOAD, null)
                assertEquals(1, seed.run("").downloaded)
                local.files["file"] = "local edit".toByteArray()
                val before = java.security.MessageDigest.getInstance("SHA-256").digest(local.files.getValue("file"))
                val second = SyncEngine(remote, local, SyncMode.DOWNLOAD, seed.state())
                val report = second.run("")
                val after = java.security.MessageDigest.getInstance("SHA-256").digest(local.files.getValue("file"))
                println("unchanged=$report commands=${server.commands} sameDigest=${before.contentEquals(after)}")
                assertEquals(0, report.downloaded)
                assertArrayEquals(before, after)
                assertEquals(1, server.commands.count { it == "RETR" })
                file.writeText("next")
                stamp.set("20261214170053")
                val third = SyncEngine(remote, local, SyncMode.DOWNLOAD, second.state())
                val changed = third.run("")
                assertEquals(0, changed.downloaded)
                assertEquals(listOf("file"), changed.conflicts)
                assertEquals("local edit", local.files.getValue("file").decodeToString())
                assertEquals("next", file.readText())
            }
        }
    }

    @Test fun previousUnsupportedKeyRemainsInertInEveryMode() {
        for (mode in SyncMode.entries) {
            FtpStorageServer(null, unixList = true).use { server ->
                val good = server.root.put("previous")
                val local = MemoryFolder(mutableMapOf())
                server.open().use { remote ->
                    val initial = SyncEngine(remote, local, SyncMode.DOWNLOAD, null)
                    assertEquals(1, initial.run("").downloaded)
                    // Synthetic previously saved key. Preserve it as data, never as a usable path.
                    val seed = initial.state().replace("\"previous\"", "\"a:b.txt\"")
                    val bad = server.root.resolve("a:b.txt")
                    assertTrue(good.renameTo(bad))
                    local.files.clear()
                    local.files["a:b.txt"] = "untouched".toByteArray()
                    server.requests.clear()
                    var state = seed
                    repeat(2) {
                        val engine = SyncEngine(remote, local, mode, state)
                        val report = engine.run("")
                        assertEquals(0, report.downloaded + report.uploaded)
                        assertTrue(report.errors.isNotEmpty())
                        state = engine.state()
                        assertEquals(seed, state)
                        assertEquals("untouched", local.files.getValue("a:b.txt").decodeToString())
                        assertEquals("good", bad.readText())
                        assertTrue(server.requests.none { it.contains("a:b.txt") || it.contains("a_b.txt") })
                    }
                }
            }
        }
    }

    @Test fun targetBecomingAmbiguousDuringSizeIsNotReplaced() {
        lateinit var server: FtpStorageServer
        server = FtpStorageServer(null, unixList = true, onSize = { name ->
            if (name.startsWith("shareon-ftp-")) server.extraRows = "lrwxrwxrwx 1 user group 4 Dec 14 17:00 old -> real"
        })
        server.use {
            val previous = it.root.put("old", "keep")
            it.open().use { remote ->
                assertThrows(SmbError::class.java) { remote.upload("old", "data".byteInputStream(), 4, true) }
                assertEquals("keep", previous.readText())
                assertFalse("RNTO" in server.commands)
            }
        }
    }
}
