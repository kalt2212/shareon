package app.shareon

import app.shareon.core.SmbError
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

@RunWith(Parameterized::class)
class FtpIntegrityTest(private val source: Int, private val stored: Int, private val version: String?, private val slow: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{2} {0} to {1} slow={3}")
        fun cases() = listOf(
            arrayOf<Any?>(200000, 0, "TLSv1.3", false),
            arrayOf<Any?>(200000, 16384, "TLSv1.3", false),
            arrayOf<Any?>(16384, 0, "TLSv1.3", false),
            arrayOf<Any?>(0, 0, "TLSv1.3", false),
            arrayOf<Any?>(41943040, 41582592, "TLSv1.3", false),
            arrayOf<Any?>(41943040, 41943040, "TLSv1.2", true),
            arrayOf<Any?>(41943040, 41943040, null, true),
            arrayOf<Any?>(41943040, 41943040, "TLSv1.3", true),
            arrayOf<Any?>(200000, 16384, null, false),
        )
    }

    @Test fun uploadChecksStoredBytesBeforeReplacement() {
        FtpStorageServer(version, listOf(stored), slow = slow).use { server ->
            val previous = File(server.root, "NAME_MARK").apply { writeText("contenido previo del servidor\n") }
            val hash = previous.digest()
            val original = ByteArray(source) { it.toByte() }
            val result = server.open().use {
                runCatching { it.upload("PATH_MARK/NAME_MARK", original.inputStream(), source.toLong(), true) }
            }
            println("outcome=$result previous=$hash final=${previous.digest()}")
            assertEquals(listOf(stored.toLong()), server.transfers)
            if (source != stored) {
                assertEquals("SIZE_MISMATCH", (result.exceptionOrNull() as? SmbError)?.kind?.name)
                assertEquals(hash, previous.digest())
            } else {
                assertEquals(source.toLong(), result.getOrThrow())
                assertArrayEquals(original, previous.readBytes())
            }
            assertEquals(listOf(previous), server.root.listFiles()!!.toList())
        }
    }
}

class FtpLimitsTest {
    @Test fun tls13MustWaitForPeerCloseEvenWhen226ArrivesFirst() {
        FtpStorageServer(holdOpen = true).use { server ->
            server.open().use { session ->
                val start = System.nanoTime()
                assertThrows(SmbError::class.java) { session.upload("test", byteArrayOf(1).inputStream(), 1, true) }
                assertTrue((System.nanoTime() - start) / 1000000 in 800..5000)
                assertFalse(File(server.root, "test").exists())
            }
        }
    }

    @Test fun malformedSizeIsNotAValidEmptyFile() {
        FtpStorageServer(malformedSize = true).use { server ->
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.upload("test", byteArrayOf().inputStream(), 0, true) }
                assertEquals("SIZE_UNAVAILABLE", error.kind.name)
                assertFalse(File(server.root, "test").exists())
            }
        }
    }

    @Test fun refusedRenameDoesNotDeleteThePreviousFile() {
        FtpStorageServer(denyRename = true).use { server ->
            val old = File(server.root, "test").apply { writeText("old") }
            server.open().use { session ->
                assertThrows(SmbError::class.java) { session.upload("test", byteArrayOf(1).inputStream(), 1, true) }
                assertEquals("old", old.readText())
                assertEquals(listOf(old), server.root.listFiles()!!.toList())
            }
        }
    }

    @Test fun prematureSourceEofCannotPublishEvenIfSizeMatchesBytesRead() {
        FtpStorageServer().use { server ->
            server.open().use { session ->
                val error = assertThrows(SmbError::class.java) { session.upload("test", byteArrayOf(1).inputStream(), 2, true) }
                assertEquals("SIZE_MISMATCH", error.kind.name)
                assertFalse(File(server.root, "test").exists())
            }
        }
    }
}
