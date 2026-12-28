package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(Parameterized::class)
class FtpFinalReplyTest(private val code: Int, private val usable: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "final={0} reusable={1}")
        fun cases() = listOf(450, 451, 452, 550, 551, 552, 553).map { arrayOf<Any>(it, true) } +
            listOf(421, 425, 426, 449, 500, 554).map { arrayOf<Any>(it, false) }
    }

    @Test fun upload() = transfer(true)
    @Test fun download() = transfer(false)
    private fun transfer(upload: Boolean) {
        FtpStorageServer(null, finalNegative = code).use { server ->
            val old = server.root.resolve("previous").apply { writeText("keep") }
            val hash = old.digest()
            server.open().use { remote ->
                val result = runCatching {
                    if (upload) remote.upload("previous", "data".byteInputStream(), 4, true)
                    else remote.download("previous", ByteArrayOutputStream())
                }
                val connected = remote.isConnected
                println("code=$code upload=$upload result=$result connected=$connected requests=${server.requests}")
                assertTrue(result.exceptionOrNull() is SmbError)
                assertEquals(listOf(4L), server.transfers)
                assertEquals(hash, old.digest())
                assertFalse("RNTO" in server.commands)
                assertEquals(usable, connected)
                if (usable) {
                    assertEquals(4L, remote.upload("independent", "next".byteInputStream(), 4))
                    assertEquals("next", server.root.resolve("independent").readText())
                } else {
                    assertFalse("DELE" in server.commands)
                    assertFalse("NOOP" in server.commands)
                }
            }
        }
    }
}

class FtpBoundaryTest {
    @Test fun cleanOnlyOwnStageAfter552() = cleanup(false, false)
    @Test fun deniedCleanupAfter552AllowsIndependentWork() = cleanup(true, false)
    @Test fun doubtfulStageAfter552IsNeverDeleted() = cleanup(false, true)
    private fun cleanup(deny: Boolean, doubtful: Boolean) {
        FtpStorageServer(null, finalNegative = 552, rejectDelete = deny, changedStage = doubtful).use { server ->
            val other = server.root.resolve("shareon-ftp-${UUID.randomUUID()}.part").apply { writeText("keep") }
            val old = server.root.resolve("previous").apply { writeText("old") }
            server.open().use { remote ->
                assertThrows(SmbError::class.java) { remote.upload("previous", "data".byteInputStream(), 4, true) }
                val stage = server.requests.single { it.startsWith("STOR ") }.removePrefix("STOR /")
                val deletes = server.requests.filter { it.startsWith("DELE ") }
                println("deny=$deny doubtful=$doubtful stage=$stage deletes=$deletes")
                assertTrue(stage.startsWith("shareon-ftp-") && stage.endsWith(".part"))
                assertEquals(if (doubtful) emptyList() else listOf("DELE /$stage"), deletes)
                assertEquals(deny || doubtful, server.root.resolve(stage).exists())
                assertEquals("keep", other.readText())
                assertEquals("old", old.readText())
                assertFalse("RNTO" in server.commands)
                assertTrue(remote.isConnected)
                assertEquals(3L, remote.download("previous", ByteArrayOutputStream()))
                if (!doubtful) assertEquals(4L, remote.upload("independent", "next".byteInputStream(), 4))
            }
        }
    }

    @Test fun parentCannotBeListed() = trustedBase(false)
    @Test fun configuredBaseIsALink() = trustedBase(true)
    private fun trustedBase(link: Boolean) {
        FtpStorageServer(null, unixList = true, base = "private/team", directoryListing = { path ->
            when (path) {
                "/private/team" -> "-rw-r--r-- 1 user group 4 Dec 14 17:00 file"
                "/" -> "drwxr-xr-x 1 user group 0 Dec 14 17:00 private"
                "/private" -> if (link) "lrwxrwxrwx 1 user group 4 Dec 14 17:00 team -> real" else null
                else -> null
            }
        }).use { server ->
            server.root.resolve("file").writeText("good")
            server.open().use { remote ->
                assertEquals("file", remote.list("").single().name)
                assertEquals(4L, remote.download("file", ByteArrayOutputStream()))
                assertFalse(server.requests.any {
                    it.substringBefore(' ') in setOf("CWD", "LIST", "MLSD", "MLST") &&
                        it.substringAfter(' ').removePrefix("-a ") in setOf("/", "/private") || it == "MLST /private/team"
                })
            }
        }
    }

    @Test fun configuredBaseCannotBeDeletedOrRenamed() {
        FtpStorageServer(null, base = "team", mlst = { "type=dir; $it" }).use { server ->
            server.root.resolve("team").mkdir()
            server.open().use { remote ->
                for (path in listOf("", "/", ".")) {
                    assertTrue(runCatching { remote.rename(path, "renamed") }.isFailure)
                    assertTrue(runCatching { remote.delete(RemoteEntry("team", path, true, 0, 0)) }.isFailure)
                }
                assertTrue(server.commands.none { it in setOf("RNFR", "RNTO", "DELE", "RMD") })
                assertTrue(server.root.resolve("team").isDirectory)
            }
        }
    }

    @Test fun inaccessibleBaseNeverMeansEmpty() {
        FtpStorageServer(null, unixList = true, base = "team", directoryListing = {
            if (it == "/") "drwxr-xr-x 1 user group 0 Dec 14 17:00 team" else null
        }).use { server ->
            server.open().use { remote ->
                assertThrows(SmbError::class.java) { remote.list("") }
                val local = MemoryFolder(mutableMapOf("source" to "keep".toByteArray()))
                for (mode in SyncMode.entries) {
                    val sync = SyncEngine(remote, local, mode, null)
                    val result = runCatching { sync.run("") }
                    assertTrue(result.exceptionOrNull() is SmbError || result.getOrThrow().errors.isNotEmpty())
                    assertFalse(sync.state().contains("\"source\""))
                }
                assertTrue(server.commands.none { it in setOf("STOR", "RETR", "DELE", "MKD", "RNFR") })
            }
        }
    }

    @Test fun linkBelowBaseRemainsBlocked() {
        FtpStorageServer(null, unixList = true, base = "team", directoryListing = {
            if (it == "/") "drwxr-xr-x 1 user group 0 Dec 14 17:00 team"
            else "lrwxrwxrwx 1 user group 4 Dec 14 17:00 shortcut -> real"
        }).use { server ->
            server.open().use { remote ->
                assertEquals(ErrorKind.FTP_LINK, remote.list("").single().typeProblem)
                assertThrows(SmbError::class.java) { remote.list("shortcut") }
                assertThrows(SmbError::class.java) { remote.download("shortcut/file", ByteArrayOutputStream()) }
                assertThrows(SmbError::class.java) { remote.upload("shortcut/file", "data".byteInputStream(), 4) }
                assertTrue(server.requests.none { it.contains("/shortcut/") || it == "LIST /team/shortcut" })
            }
        }
    }

    @Test fun cancelDuringDeletePreflight() = cancelDelete(false)
    @Test fun cancelAfterFirstDelete() = cancelDelete(true)
    private fun cancelDelete(afterFirst: Boolean) {
        lateinit var folder: File
        val owner = java.util.concurrent.atomic.AtomicReference<Thread>()
        val triggered = java.util.concurrent.atomic.AtomicBoolean()
        FtpStorageServer(null, hierarchy = true, unixList = true, beforeListing = { path ->
            if (path == "/folder" && (!afterFirst || !folder.resolve("a").exists()) && triggered.compareAndSet(false, true)) {
                owner.get().interrupt()
            }
        }).use { server ->
            folder = server.root.resolve("folder").apply { mkdir() }
            for (name in listOf("a", "b", "c")) folder.resolve(name).writeText("good")
            server.open().use { remote ->
                val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    val interrupted = executor.submit<Boolean> {
                        owner.set(Thread.currentThread())
                        runCatching { remote.delete(RemoteEntry("folder", "folder", true, 0, 0)) }.isFailure
                    }
                    val stopped = interrupted.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    assertTrue(triggered.get())
                    assertTrue(stopped)
                    assertEquals(if (afterFirst) 1 else 0, server.commands.count { it == "DELE" })
                    assertFalse("RMD" in server.commands)
                    assertEquals("good", folder.resolve("b").readText())
                    assertEquals("good", folder.resolve("c").readText())
                } finally { executor.shutdown() }
            }
        }
    }

    @Test fun measureUpload64() = measure(true)
    @Test fun measureDelete64() = measure(false)
    private fun measure(upload: Boolean) {
        FtpStorageServer(null, hierarchy = true, unixList = true, hideDot = true).use { server ->
            val folder = server.root.resolve("folder").apply { mkdir() }
            val local = MemoryFolder(mutableMapOf())
            repeat(64) {
                val name = "f$it"
                if (upload) local.files[name] = "data".toByteArray() else File(folder, name).writeText("data")
            }
            server.open().use { session ->
                val start = System.nanoTime()
                if (upload) {
                    val report = SyncEngine(session, local, SyncMode.UPLOAD, null).run("folder")
                    assertEquals(report.toString(), 64, report.uploaded)
                    assertEquals(64, folder.list()!!.size)
                    assertTrue(folder.listFiles()!!.all { it.readText() == "data" })
                } else {
                    session.delete(RemoteEntry("folder", "folder", true, 0, 0))
                    assertFalse(folder.exists())
                }
                val counts = server.commands.groupingBy { it }.eachCount()
                val byDir = server.requests.filter { it.startsWith("LIST ") }.groupingBy { it.substringAfter(' ').removePrefix("-a ") }.eachCount()
                println("operation=${if (upload) "upload" else "delete"} files=64 counts=$counts folders=$byDir elapsedMs=${(System.nanoTime() - start) / 1000000}")
                assertEquals(64, counts[if (upload) "RNTO" else "DELE"])
            }
        }
    }

    @Test fun unsupportedMlsdIsNotRetriedForEveryListing() {
        FtpStorageServer(null, unixList = true).use { server ->
            server.open().use { remote ->
                assertTrue(remote.list("").isEmpty())
                server.root.resolve("fresh").writeText("good")
                assertEquals("fresh", remote.list("").single().name)
                assertEquals(1, server.commands.count { it == "MLSD" })
                assertEquals(2, server.commands.count { it == "LIST" })
            }
        }
    }

    @Test fun stageChangingTypeDuringSizeIsNotPublishedOrDeleted() {
        lateinit var server: FtpStorageServer
        server = FtpStorageServer(null, unixList = true, onSize = { name ->
            if (name.startsWith("shareon-ftp-")) server.extraRows = "lrwxrwxrwx 1 user group 4 Dec 14 17:00 $name -> real"
        })
        server.use {
            val previous = it.root.resolve("old").apply { writeText("keep") }
            it.open().use { remote ->
                assertThrows(SmbError::class.java) { remote.upload("old", "data".byteInputStream(), 4, true) }
                assertEquals("keep", previous.readText())
                assertTrue(server.commands.none { it in setOf("DELE", "RNFR", "RNTO") })
            }
        }
    }
}
