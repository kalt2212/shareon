package app.shareon

import app.shareon.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.OutputStream

internal class MemoryFolder(val files: MutableMap<String, ByteArray>) : LocalTree {
    override val stateIdentity = "fixture"
    override fun list(path: String) = files.keys.mapNotNull { stat(it) }
    override fun stat(path: String) = files[path]?.let { LocalTree.Item(path, false, it.size.toLong(), 1) }
    override fun open(path: String) = files.getValue(path).inputStream()
    override fun create(path: String): OutputStream = error("Unexpected creation")
    override fun replace(path: String, write: (OutputStream) -> Unit) {
        files[path] = java.io.ByteArrayOutputStream().also(write).toByteArray()
    }
    override fun mkdir(path: String) = error("Unexpected mkdir")
}

class FtpLegacyTest {
    @Test fun createWithoutHiddenListing() = publish(false, false)
    @Test fun replaceWithoutHiddenListing() = publish(true, false)
    @Test fun cleanShortWithoutHiddenListing() = publish(true, true)
    private fun publish(previous: Boolean, short: Boolean) {
        FtpStorageServer(null, unixList = true, hideDot = true, limits = listOf(if (short) 1 else 4)).use { server ->
            val dest = File(server.root, "result")
            if (previous) dest.writeText("old")
            server.open().use { session ->
                val result = runCatching { session.upload("result", "data".byteInputStream(), 4, previous) }
                val leftovers = server.root.list()!!.filter { it != "result" }
                println("prior=$previous short=$short outcome=$result leftovers=$leftovers commands=${server.commands}")
                assertTrue("orphaned $leftovers", leftovers.isEmpty())
                if (short) assertEquals(ErrorKind.SIZE_MISMATCH, (result.exceptionOrNull() as SmbError).kind)
                else assertEquals(4L, result.getOrThrow())
                assertEquals(if (short) "old" else "data", dest.readText())
            }
        }
    }

    @Test fun hideOnlyExactUuids() {
        FtpStorageServer(null, unixList = true).use { server ->
            val visible = setOf(".shareon-ftp-family.part", "shareon-ftp-family.part", ".shareon-ftp-123.part")
            val uuid = java.util.UUID.randomUUID()
            val hidden = setOf(".shareon-ftp-$uuid.part", "shareon-ftp-$uuid.part")
            (visible + hidden).forEach { File(server.root, it).writeText("keep") }
            server.open().use { assertEquals(visible, it.list("").map { f -> f.name }.toSet()) }
            assertEquals(visible + hidden, server.root.list()!!.toSet())
        }
    }

    @Test fun oneListingPerUnchangedFolder() {
        FtpStorageServer(null, unixList = true, hideDot = true).use { server ->
            val local = MemoryFolder(mutableMapOf())
            repeat(64) { File(server.root, "file$it").writeText("data") }
            server.open().use { session ->
                val first = SyncEngine(session, local, SyncMode.DOWNLOAD, null)
                assertEquals(64, first.run("").downloaded)
                server.commands.clear()
                val start = System.nanoTime()
                val second = SyncEngine(session, local, SyncMode.DOWNLOAD, first.state())
                val report = second.run("")
                val counts = server.commands.groupingBy { it }.eachCount()
                println("unchanged=64 folders=1 counts=$counts elapsedMs=${(System.nanoTime() - start) / 1000000}")
                assertEquals(SyncReport(), report)
                assertEquals(1, counts["LIST"])
                assertEquals(64, counts["SIZE"])
            }
        }
    }
}
