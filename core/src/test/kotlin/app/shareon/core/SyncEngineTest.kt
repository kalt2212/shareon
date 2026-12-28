package app.shareon.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** In-memory server with the same semantics the real sessions have. */
private class FakeRemote : RemoteSession {
    val files = sortedMapOf<String, ByteArray>()
    val dirs = sortedSetOf("")
    val times = HashMap<String, Long>()
    var clock = 1_000L
    var failDownload = false
    var cancelDownload = false
    var downloadCalls = 0
    override val conn = SmbConnection("f", "f", "h", "s")
    override val protocolInfo = "fake"
    override val isEncrypted = true
    override val isConnected = true
    override fun list(path: String): List<RemoteEntry> {
        val p = Paths.normalize(path)
        if (p !in dirs) throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
        val pre = if (p.isEmpty()) "" else "$p/"
        val d = dirs.filter { it.startsWith(pre) && it != p && !it.removePrefix(pre).contains('/') }
            .map { RemoteEntry(it.removePrefix(pre), it, true, 0, 0) }
        val f = files.filterKeys { it.startsWith(pre) && !it.removePrefix(pre).contains('/') }
            .map { (k, v) -> RemoteEntry(k.removePrefix(pre), k, false, v.size.toLong(), times.getValue(k)) }
        return d + f
    }
    override fun stat(path: String): RemoteEntry {
        val p = Paths.normalize(path)
        files[p]?.let { return RemoteEntry(Paths.name(p), p, false, it.size.toLong(), times.getValue(p)) }
        if (p in dirs) return RemoteEntry(Paths.name(p), p, true, 0, 0)
        throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
    }
    override fun exists(path: String) = Paths.normalize(path).let { it in files || it in dirs }
    override fun download(path: String, out: OutputStream, progress: Progress?): Long {
        downloadCalls++
        val b = files.getValue(Paths.normalize(path))
        if (failDownload || cancelDownload) {
            out.write(b, 0, 1)
            if (cancelDownload) throw CancellationException("synthetic cancellation")
            throw SmbErrors.of(ErrorKind.DISCONNECTED, "synthetic interruption")
        }
        out.write(b); return b.size.toLong()
    }
    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long {
        val p = Paths.normalize(path)
        if (!overwrite && p in files) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, p)
        files[p] = input.readBytes(); times[p] = ++clock; return files.getValue(p).size.toLong()
    }
    override fun mkdir(path: String) { dirs += Paths.normalize(path) }
    override fun rename(from: String, toName: String) = error("unused")
    override fun delete(entry: RemoteEntry) = error("unused")
    override fun close() {}
    fun put(p: String, s: String) { files[p] = s.toByteArray(); times[p] = ++clock }
}

private class DirTree(val root: File) : LocalTree {
    override val stateIdentity: String get() = root.canonicalPath
    private fun f(p: String) = if (p.isEmpty()) root else File(root, p)
    override fun list(path: String) = f(path).listFiles().orEmpty().map { LocalTree.Item(it.name, it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified()) }
    override fun open(path: String): InputStream = f(path).inputStream()
    override fun create(path: String): OutputStream = f(path).outputStream()
    override fun replace(path: String, write: (OutputStream) -> Unit) {
        val target = f(path)
        val staged = File.createTempFile("sync-", ".part", target.parentFile)
        try {
            staged.outputStream().use(write)
            Files.move(staged.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { staged.delete() }
    }
    override fun mkdir(path: String) { f(path).mkdirs() }
    override fun stat(path: String) = f(path).takeIf { it.exists() }?.let { LocalTree.Item(it.name, it.isDirectory, it.length(), it.lastModified()) }
}

class SyncEngineTest {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }
    private fun tmp() = Files.createTempDirectory("sync").toFile()

    private val legacy = """{"a.txt":[4,1001,4,2000]}"""
    private fun fixture(localText: String = "WXYZ"): Pair<FakeRemote, DirTree> {
        val remote = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp()
        File(dir, "a.txt").apply { writeText(localText); assertTrue(setLastModified(2000)) }
        return remote to DirTree(dir)
    }
    private fun assertNoAdoptedFiles(engine: SyncEngine) {
        assertTrue(Json.parseToJsonElement(engine.state()).jsonObject.getValue("files").jsonObject.isEmpty())
    }
    private fun assertProtected(remote: FakeRemote, tree: DirTree) {
        assertEquals("ABCD", String(remote.files.getValue("a.txt")))
        assertEquals("WXYZ", File(tree.root, "a.txt").readText())
    }
    private fun assertConflict(report: SyncReport) {
        assertEquals(listOf("a.txt"), report.conflicts)
        assertEquals(0, report.downloaded); assertEquals(0, report.uploaded)
    }

    @Test fun legacyConflictSurvivesSerializationInEveryDirection() {
        for (mode in SyncMode.entries) {
            val (remote, tree) = fixture()
            var saved = legacy
            repeat(3) {
                val engine = SyncEngine(remote, tree, mode, saved)
                assertConflict(engine.run("")); assertProtected(remote, tree)
                saved = engine.state()
            }
        }
    }

    @Test fun equalLegacyContentsAreReadThenAdoptedWithoutWriting() {
        for (mode in SyncMode.entries) {
            val (remote, tree) = fixture("ABCD")
            val engine = SyncEngine(remote, tree, mode, legacy)
            val report = engine.run("")
            assertTrue(report.conflicts.isEmpty()); assertTrue(report.errors.isEmpty())
            assertEquals(0, report.downloaded); assertEquals(0, report.uploaded)
            assertEquals(1, remote.downloadCalls)
            remote.failDownload = true // A verified baseline can be reused without rereading identical metadata.
            val next = SyncEngine(remote, tree, mode, engine.state()).run("")
            assertTrue(next.errors.isEmpty()); assertTrue(next.conflicts.isEmpty())
            assertEquals(1, remote.downloadCalls)
            assertEquals("ABCD", File(tree.root, "a.txt").readText())
        }
    }

    @Test fun freshDirectionalJobsPreserveConflictingCopies() {
        for (mode in listOf(SyncMode.DOWNLOAD, SyncMode.UPLOAD)) {
            val (remote, tree) = fixture()
            val engine = SyncEngine(remote, tree, mode, null)
            assertConflict(engine.run(""))
            assertProtected(remote, tree)
            assertConflict(SyncEngine(remote, tree, mode, engine.state()).run(""))
        }
    }

    @Test fun establishedDirectionalJobsPreserveBothEditedCopies() {
        for (mode in listOf(SyncMode.DOWNLOAD, SyncMode.UPLOAD)) {
            val (remote, tree) = fixture("ABCD")
            val initial = SyncEngine(remote, tree, mode, null)
            assertTrue(initial.run("").conflicts.isEmpty())
            remote.put("a.txt", "REMOTE")
            val local = File(tree.root, "a.txt").apply { writeText("LOCAL") }
            val next = SyncEngine(remote, tree, mode, initial.state()).run("")
            assertConflict(next)
            assertEquals("REMOTE", String(remote.files.getValue("a.txt")))
            assertEquals("LOCAL", local.readText())
        }
    }

    @Test fun legacyReadFailureRemainsUnverifiedAfterSaveAndRestart() {
        for (mode in SyncMode.entries) {
            val (remote, tree) = fixture()
            remote.failDownload = true
            var saved = legacy
            repeat(2) {
                val engine = SyncEngine(remote, tree, mode, saved)
                val report = engine.run("")
                assertEquals(1, report.errors.size)
                assertEquals(0, report.downloaded + report.uploaded)
                assertNoAdoptedFiles(engine); assertProtected(remote, tree)
                saved = engine.state()
            }
            remote.failDownload = false
            assertConflict(SyncEngine(remote, tree, mode, saved).run(""))
            assertProtected(remote, tree)
        }
    }

    @Test fun legacyCancellationNeverGrantsTrustOnRestart() {
        for (mode in SyncMode.entries) {
            val (remote, tree) = fixture()
            remote.cancelDownload = true
            val engine = SyncEngine(remote, tree, mode, legacy)
            try { engine.run(""); fail("Cancellation must propagate") } catch (_: CancellationException) { }
            assertNoAdoptedFiles(engine); assertProtected(remote, tree)
            remote.cancelDownload = false
            val next = SyncEngine(remote, tree, mode, engine.state())
            assertConflict(next.run("")); assertProtected(remote, tree)
            assertConflict(SyncEngine(remote, tree, mode, next.state()).run(""))
        }
    }

    @Test fun legacyLocalReadFailureClosesInputAndRemainsPendingAfterRestart() {
        for (mode in SyncMode.entries) {
            val (remote, tree) = fixture()
            var closed = false
            val broken = object : LocalTree by tree {
                override fun open(path: String): InputStream = object : FilterInputStream(tree.open(path)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("synthetic local read failure")
                    override fun close() { closed = true; super.close() }
                }
            }
            val engine = SyncEngine(remote, broken, mode, legacy)
            assertEquals(1, engine.run("").errors.size)
            assertTrue(closed); assertNoAdoptedFiles(engine); assertProtected(remote, tree)
            assertConflict(SyncEngine(remote, tree, mode, engine.state()).run(""))
            assertProtected(remote, tree)
        }
    }

    @Test fun initialConflictRemainsProtectedWhenTheModeChanges() {
        val (remote, tree) = fixture()
        val initial = SyncEngine(remote, tree, SyncMode.BOTH, null)
        assertConflict(initial.run(""))
        var saved = initial.state()
        for (mode in listOf(SyncMode.DOWNLOAD, SyncMode.UPLOAD, SyncMode.BOTH)) {
            val engine = SyncEngine(remote, tree, mode, saved)
            assertConflict(engine.run("")); assertProtected(remote, tree)
            saved = engine.state()
        }
    }

    @Test fun malformedAndFutureStatesNeverBecomeFreshDirectionalCopies() {
        val inputs = listOf("{", "null", "[]", " ", "{}",
            """{"version":99,"context":"unknown","revalidateUnknown":false,"files":{}}""")
        for (mode in SyncMode.entries) for (input in inputs) {
            val (remote, tree) = fixture()
            var saved = input
            repeat(2) {
                val engine = SyncEngine(remote, tree, mode, saved)
                assertConflict(engine.run("")); assertProtected(remote, tree)
                saved = engine.state()
            }
        }
    }

    @Test fun changedConnectionConfigurationRevalidatesBeforeDirectionalCopy() {
        val (remote, tree) = fixture("ABCD")
        val original = SyncEngine(remote, tree, SyncMode.BOTH, null).apply { run("") }.state()
        remote.files["a.txt"] = "WXYZ".toByteArray() // Preserve the metadata which a different target may share.
        val c = remote.conn
        val configurations = listOf(c.copy(id = "other"), c.copy(host = "other.invalid"), c.copy(port = 2222),
            c.copy(share = "other"), c.copy(path = "other"), c.copy(domain = "other"), c.copy(username = "other"),
            c.copy(protocol = Protocol.SFTP), c.copy(encrypt = !c.encrypt), c.copy(hostKey = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        for (mode in SyncMode.entries) for (configuration in configurations) {
            val target = object : RemoteSession by remote { override val conn = configuration }
            var saved = original
            repeat(2) {
                val engine = SyncEngine(target, tree, mode, saved)
                assertConflict(engine.run(""))
                assertEquals("WXYZ", String(remote.files.getValue("a.txt")))
                assertEquals("ABCD", File(tree.root, "a.txt").readText())
                saved = engine.state()
            }
        }
    }

    @Test fun changedLocalFolderRevalidatesBeforeDirectionalCopy() {
        val (remote, originalTree) = fixture("ABCD")
        val saved = SyncEngine(remote, originalTree, SyncMode.BOTH, null).apply { run("") }.state()
        val other = DirTree(tmp().apply { File(this, "a.txt").apply { writeText("WXYZ"); assertTrue(setLastModified(2000)) } })
        for (mode in SyncMode.entries) {
            val engine = SyncEngine(remote, other, mode, saved)
            assertConflict(engine.run("")); assertProtected(remote, other)
            assertConflict(SyncEngine(remote, other, mode, engine.state()).run(""))
        }
    }

    @Test fun changedRemoteRootRevalidatesBeforeDirectionalCopy() {
        val remote = FakeRemote().apply {
            dirs += listOf("one", "two"); put("one/a.txt", "ABCD"); put("two/a.txt", "WXYZ")
            times["two/a.txt"] = 1001L
        }
        val tree = DirTree(tmp().apply { File(this, "a.txt").apply { writeText("ABCD"); assertTrue(setLastModified(2000)) } })
        val saved = SyncEngine(remote, tree, SyncMode.BOTH, null).apply { run("one") }.state()
        for (mode in SyncMode.entries) {
            val engine = SyncEngine(remote, tree, mode, saved)
            assertConflict(engine.run("two"))
            assertConflict(SyncEngine(remote, tree, mode, engine.state()).run("two"))
            assertEquals("ABCD", File(tree.root, "a.txt").readText())
            assertEquals("WXYZ", String(remote.files.getValue("two/a.txt")))
        }
    }

    @Test fun adapterWithoutStableIdentityRevalidatesPersistedMetadata() {
        for (identity in listOf<String?>(null, "", " ")) {
            val (remote, tree) = fixture("ABCD")
            val anonymous = object : LocalTree by tree { override val stateIdentity = identity }
            val saved = SyncEngine(remote, anonymous, SyncMode.BOTH, null).apply { run("") }.state()
            remote.files["a.txt"] = "WXYZ".toByteArray()
            for (mode in SyncMode.entries) {
                val engine = SyncEngine(remote, anonymous, mode, saved)
                assertConflict(engine.run(""))
                assertConflict(SyncEngine(remote, anonymous, mode, engine.state()).run(""))
                assertEquals("ABCD", File(tree.root, "a.txt").readText())
            }
        }
    }

    @Test fun unseenLegacyFilesStayProtectedAfterPartialTraversalFailureOrCancellation() {
        for (cancel in listOf(false, true)) for (mode in SyncMode.entries) {
            val (remote, tree) = fixture("ABCD")
            remote.dirs += "z"; remote.put("z/pending.txt", "1234")
            File(tree.root, "z").mkdirs()
            File(tree.root, "z/pending.txt").apply { writeText("5678"); assertTrue(setLastModified(2000)) }
            val broken = object : RemoteSession by remote {
                override fun list(path: String): List<RemoteEntry> {
                    if (path == "z") {
                        if (cancel) throw CancellationException("synthetic directory cancellation")
                        throw IOException("synthetic directory unavailable")
                    }
                    return remote.list(path)
                }
            }
            val state = """{"a.txt":[4,1001,4,2000],"z/pending.txt":[4,1002,4,2000]}"""
            val first = SyncEngine(broken, tree, SyncMode.BOTH, state)
            if (cancel) {
                try { first.run(""); fail("Cancellation must propagate") } catch (_: CancellationException) { }
            } else assertEquals(1, first.run("").errors.size)
            val adopted = Json.parseToJsonElement(first.state()).jsonObject.getValue("files").jsonObject
            assertTrue("The earlier file really was verified", "a.txt" in adopted)
            assertFalse("Unvisited file must not gain trust", "z/pending.txt" in adopted)
            var saved = first.state()
            repeat(2) {
                val engine = SyncEngine(remote, tree, mode, saved)
                val report = engine.run("")
                assertEquals(listOf("z/pending.txt"), report.conflicts)
                assertEquals(0, report.downloaded + report.uploaded)
                assertEquals("1234", String(remote.files.getValue("z/pending.txt")))
                assertEquals("5678", File(tree.root, "z/pending.txt").readText())
                saved = engine.state()
            }
        }
    }

    @Test fun reusedEngineRevalidatesWhenItsBoundContextChanges() {
        for (mode in SyncMode.entries) for (change in listOf("connection", "local", "root")) {
            val (remote, tree) = fixture("ABCD")
            remote.dirs += listOf("one", "two")
            remote.put("one/a.txt", "ABCD"); remote.put("two/a.txt", "WXYZ")
            var configuration = remote.conn
            var localIdentity = tree.stateIdentity
            val target = object : RemoteSession by remote { override val conn get() = configuration }
            val local = object : LocalTree by tree { override val stateIdentity get() = localIdentity }
            val engine = SyncEngine(target, local, mode, null)
            engine.run(if (change == "root") "one" else "")
            remote.files["a.txt"] = "WXYZ".toByteArray()
            if (change == "connection") configuration = configuration.copy(host = "other.invalid")
            if (change == "local") localIdentity += "-other-folder"
            val root = if (change == "root") "two" else ""
            assertConflict(engine.run(root))
            assertConflict(SyncEngine(target, local, mode, engine.state()).run(root))
            assertEquals("ABCD", File(tree.root, "a.txt").readText())
        }
    }

    @Test fun mixedMigrationDoesNotGrantTrustToTheRemainingConflict() {
        val (remote, tree) = fixture()
        remote.put("server-only.txt", "SERVER")
        File(tree.root, "local-only.txt").writeText("LOCAL")
        val engine = SyncEngine(remote, tree, SyncMode.BOTH, legacy)
        val report = engine.run("")
        assertEquals(listOf("a.txt"), report.conflicts)
        assertEquals(1, report.downloaded); assertEquals(1, report.uploaded)
        assertProtected(remote, tree)
        var saved = engine.state()
        for (mode in SyncMode.entries) {
            val next = SyncEngine(remote, tree, mode, saved)
            assertConflict(next.run("")); assertProtected(remote, tree)
            assertEquals("SERVER", File(tree.root, "server-only.txt").readText())
            assertEquals("LOCAL", String(remote.files.getValue("local-only.txt")))
            saved = next.state()
        }
    }

    @Test fun malformedVersionedEnvelopeCannotPartiallyTrustItsValidEntries() {
        val (remote, tree) = fixture("ABCD")
        val valid = SyncEngine(remote, tree, SyncMode.BOTH, null).apply { run("") }.state()
        val base = Json.parseToJsonElement(valid).jsonObject
        val brokenFiles = JsonObject(base.getValue("files").jsonObject + ("broken.txt" to JsonArray(listOf(JsonPrimitive(4)))))
        val bad = listOf(JsonObject(base + ("version" to JsonPrimitive(99))),
            JsonObject(base + ("version" to JsonPrimitive("1"))),
            JsonObject(base + ("revalidateUnknown" to JsonPrimitive("false"))),
            JsonObject(base - "revalidateUnknown"), JsonObject(base - "context"),
            JsonObject(base + ("files" to brokenFiles)))
        remote.files["a.txt"] = "WXYZ".toByteArray()
        for (mode in SyncMode.entries) for (input in bad) {
            val engine = SyncEngine(remote, tree, mode, input.toString())
            assertConflict(engine.run(""))
            assertConflict(SyncEngine(remote, tree, mode, engine.state()).run(""))
            assertEquals("ABCD", File(tree.root, "a.txt").readText())
            assertEquals("WXYZ", String(remote.files.getValue("a.txt")))
        }
    }

    @Test fun legacyBaselineDoesNotAcceptDivergentContentWithUnchangedMetadata() {
        val remote = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp()
        val file = File(dir, "a.txt").apply { writeText("WXYZ"); assertTrue(setLastModified(2000)) }
        assertEquals(1001L, remote.stat("a.txt").modifiedMillis)
        assertEquals(2000L, file.lastModified())
        val legacy = """{"a.txt":[4,1001,4,2000]}"""
        val report = SyncEngine(remote, DirTree(dir), SyncMode.BOTH, legacy).run("")
        assertEquals("Legacy metadata is not proof that these bytes ever matched", listOf("a.txt"), report.conflicts)
        assertEquals("ABCD", String(remote.files.getValue("a.txt")))
        assertEquals("WXYZ", file.readText())
    }

    @Test fun downloadMirrorsNewAndChangedFilesOnly() {
        val r = FakeRemote().apply { dirs += "fotos"; dirs += "fotos/2024"; put("fotos/a.txt", "A"); put("fotos/2024/b.txt", "BB") }
        val dir = tmp()
        val e1 = SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, null)
        val rep1 = e1.run("fotos")
        assertEquals(2, rep1.downloaded)
        assertEquals("BB", File(dir, "2024/b.txt").readText())
        // Nothing changed: nothing is copied again.
        val e2 = SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, e1.state())
        assertEquals(0, e2.run("fotos").downloaded)
        r.put("fotos/a.txt", "A2")
        val e3 = SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, e2.state())
        assertEquals(1, e3.run("fotos").downloaded)
        assertEquals("A2", File(dir, "a.txt").readText())
    }

    @Test fun uploadCreatesFoldersAndNeverDeletes() {
        val r = FakeRemote().apply { put("viejo.txt", "x") }
        val dir = tmp().apply { File(this, "docs").mkdirs(); File(this, "docs/n.txt").writeText("nuevo") }
        val rep = SyncEngine(r, DirTree(dir), SyncMode.UPLOAD, null).run("")
        assertEquals(1, rep.uploaded); assertEquals(1, rep.folders)
        assertEquals("nuevo", String(r.files.getValue("docs/n.txt")))
        assertTrue("viejo.txt" in r.files)
    }

    @Test fun bothWaysCopiesEachSideAndReportsConflicts() {
        val r = FakeRemote().apply { put("solo-servidor.txt", "s"); put("comun.txt", "c") }
        val dir = tmp().apply { File(this, "solo-movil.txt").writeText("m"); File(this, "comun.txt").writeText("c") }
        val e1 = SyncEngine(r, DirTree(dir), SyncMode.BOTH, null)
        val rep1 = e1.run("")
        assertEquals(1, rep1.downloaded); assertEquals(1, rep1.uploaded); assertTrue(rep1.conflicts.isEmpty())
        // Both sides edit the same file: left alone and reported.
        r.put("comun.txt", "servidor")
        File(dir, "comun.txt").apply { writeText("movil-cambiado"); setLastModified(lastModified() + 5000) }
        val rep2 = SyncEngine(r, DirTree(dir), SyncMode.BOTH, e1.state()).run("")
        assertEquals(listOf("comun.txt"), rep2.conflicts)
        assertEquals("servidor", String(r.files.getValue("comun.txt")))
        assertEquals("movil-cambiado", File(dir, "comun.txt").readText())
    }

    @Test fun corruptStateStartsAfresh() {
        val r = FakeRemote().apply { put("a.txt", "A") }
        val dir = tmp()
        assertEquals(1, SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, "{basura").run("").downloaded)
    }

    @Test fun interruptedDownloadPreservesThePreviousLocalFileAndBaseline() {
        val r = FakeRemote().apply { put("a.txt", "ABCD"); failDownload = true }
        val dir = tmp().apply { File(this, "a.txt").writeText("WXYZ") }
        repeat(2) {
            val engine = SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, null)
            val report = engine.run("")
            assertEquals(1, report.errors.size); assertEquals(0, report.downloaded)
            assertEquals("WXYZ", File(dir, "a.txt").readText())
            assertNoAdoptedFiles(engine)
            assertEquals(listOf("a.txt"), dir.listFiles()!!.map { it.name })
        }
    }

    @Test fun cancelledDownloadPreservesThePreviousLocalFile() {
        val r = FakeRemote().apply { put("a.txt", "ABCD"); cancelDownload = true }
        val dir = tmp().apply { File(this, "a.txt").writeText("WXYZ") }
        val engine = SyncEngine(r, DirTree(dir), SyncMode.DOWNLOAD, null)
        try { engine.run(""); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertEquals("WXYZ", File(dir, "a.txt").readText())
        assertNoAdoptedFiles(engine)
        assertEquals(listOf("a.txt"), dir.listFiles()!!.map { it.name })
    }

    @Test fun initialEqualSizeDifferentContentRemainsAConflictOnEveryRun() {
        val r = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp().apply { File(this, "a.txt").writeText("WXYZ") }
        var state: String? = null
        repeat(2) {
            val engine = SyncEngine(r, DirTree(dir), SyncMode.BOTH, state)
            val report = engine.run("")
            assertEquals(listOf("a.txt"), report.conflicts)
            assertEquals(0, report.downloaded); assertEquals(0, report.uploaded)
            assertNoAdoptedFiles(engine)
            assertEquals("ABCD", String(r.files.getValue("a.txt")))
            assertEquals("WXYZ", File(dir, "a.txt").readText())
            state = engine.state()
        }
    }

    @Test fun initialIdenticalContentIsReadAndAdoptedWithoutWritingDespiteDifferentDates() {
        val r = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp().apply { File(this, "a.txt").writeText("ABCD"); File(this, "a.txt").setLastModified(50_000) }
        var remoteReads = 0; var localReads = 0; var localClosed = false
        val remote = object : RemoteSession by r {
            override fun download(path: String, out: OutputStream, progress: Progress?): Long {
                remoteReads++; return r.download(path, out, progress)
            }
            override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Must not write remote")
        }
        val tree = DirTree(dir)
        val local = object : LocalTree by tree {
            override fun open(path: String): InputStream {
                localReads++
                return object : FilterInputStream(tree.open(path)) { override fun close() { localClosed = true; super.close() } }
            }
            override fun create(path: String): OutputStream = error("Must not write local")
        }
        val engine = SyncEngine(remote, local, SyncMode.BOTH, null)
        val report = engine.run("")
        assertTrue(report.conflicts.isEmpty()); assertTrue(report.errors.isEmpty())
        assertEquals(1, remoteReads); assertEquals(1, localReads); assertTrue(localClosed)
        assertTrue(engine.state().contains("a.txt"))
        SyncEngine(remote, local, SyncMode.BOTH, engine.state()).run("")
        assertEquals(1, remoteReads); assertEquals(1, localReads)
    }

    @Test fun failedInitialRemoteComparisonNeverAdoptsOrChangesEitherCopy() {
        val r = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp().apply { File(this, "a.txt").writeText("ABCD") }
        val remote = object : RemoteSession by r {
            override fun download(path: String, out: OutputStream, progress: Progress?): Long {
                out.write('A'.code); throw SmbErrors.of(ErrorKind.DISCONNECTED, "synthetic comparison failure")
            }
        }
        repeat(2) {
            val engine = SyncEngine(remote, DirTree(dir), SyncMode.BOTH, null)
            assertEquals(1, engine.run("").errors.size)
            assertNoAdoptedFiles(engine)
            assertEquals("ABCD", String(r.files.getValue("a.txt")))
            assertEquals("ABCD", File(dir, "a.txt").readText())
        }
    }

    @Test fun failedInitialLocalComparisonClosesItsInputAndDoesNotAdopt() {
        val r = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp().apply { File(this, "a.txt").writeText("ABCD") }
        val tree = DirTree(dir)
        var closed = false
        val local = object : LocalTree by tree {
            override fun open(path: String) = object : FilterInputStream(tree.open(path)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int { super.read(b, off, 1); error("synthetic local read failure") }
                override fun close() { closed = true; super.close() }
            }
        }
        val engine = SyncEngine(r, local, SyncMode.BOTH, null)
        assertEquals(1, engine.run("").errors.size)
        assertTrue(closed); assertNoAdoptedFiles(engine)
        assertEquals("ABCD", File(dir, "a.txt").readText())
    }

    @Test fun cancelledInitialLocalComparisonClosesItsInputAndDoesNotAdopt() {
        val r = FakeRemote().apply { put("a.txt", "ABCD") }
        val dir = tmp().apply { File(this, "a.txt").writeText("ABCD") }
        val tree = DirTree(dir)
        var cancel = false; var closed = false
        val local = object : LocalTree by tree {
            override fun open(path: String) = object : FilterInputStream(tree.open(path)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 2)).also { cancel = true }
                override fun close() { closed = true; super.close() }
            }
        }
        val engine = SyncEngine(r, local, SyncMode.BOTH, null) { !cancel }
        try { engine.run(""); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertTrue(closed); assertNoAdoptedFiles(engine)
        assertEquals("ABCD", File(dir, "a.txt").readText())
        assertFalse(r.files.isEmpty())
    }
}

/** Persist a damaged pre-fix baseline, then simulate the user repairing the two copies. */
class FtpBaselineRepairTest {
    @Test fun uploadRepairsOnlyIdenticalContent() = repair(SyncMode.UPLOAD)
    @Test fun downloadRepairsOnlyIdenticalContent() = repair(SyncMode.DOWNLOAD)
    @Test fun bothRepairsOnlyIdenticalContent() = repair(SyncMode.BOTH)

    @Test fun uncertainRenameMustVerifyBeforeRetry() {
        val dir = Files.createTempDirectory("ftp-uncertain").toFile()
        try {
            val tree = DirTree(dir)
            val storage = FakeRemote()
            var writes = 0
            val remote = object : RemoteSession by storage {
                override val conn = storage.conn.copy(protocol = Protocol.FTPS)
                override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long {
                    writes++
                    storage.upload(path, input, size, overwrite, progress)
                    throw SmbErrors.of(ErrorKind.FTP_RENAME_UNCERTAIN, "RNTO")
                }
            }
            File(dir, "file").writeText("good")
            val first = SyncEngine(remote, tree, SyncMode.UPLOAD, null)
            assertEquals(1, first.run("").errors.size)
            assertTrue(Json.parseToJsonElement(first.state()).jsonObject.getValue("files").jsonObject.isEmpty())
            storage.put("file", "evil")
            val second = SyncEngine(remote, tree, SyncMode.UPLOAD, first.state())
            assertEquals(listOf("file"), second.run("").conflicts)
            assertEquals("evil", String(storage.files.getValue("file")))
            storage.put("file", "good")
            val third = SyncEngine(remote, tree, SyncMode.UPLOAD, second.state())
            val report = third.run("")
            assertEquals(0, report.errors.size + report.conflicts.size + report.uploaded + report.downloaded)
            assertTrue(Json.parseToJsonElement(third.state()).jsonObject.getValue("files").jsonObject.containsKey("file"))
            assertEquals(1, writes)
        } finally { dir.deleteRecursively() }
    }

    private fun repair(mode: SyncMode) {
        val dir = Files.createTempDirectory("ftp-repair").toFile()
        try {
            val tree = DirTree(dir)
            val storage = FakeRemote()
            val remote = object : RemoteSession by storage {
                override val conn = storage.conn.copy(protocol = Protocol.FTPS)
            }
            val seed = SyncEngine(remote, tree, mode, null)
            seed.run("")
            val bad = JsonArray(listOf(2, 1001, 4, 2000).map { JsonPrimitive(it) })
            val names = listOf("different", "localOnly", "remoteOnly", "repaired")
            val initial = Json.parseToJsonElement(seed.state()).jsonObject
            var saved = JsonObject(initial + ("files" to JsonObject(names.associateWith { bad }))).toString()
            for (name in names) {
                if (name != "remoteOnly") File(dir, name).apply { writeText("good"); check(setLastModified(2000)) }
                if (name != "localOnly") storage.put(name, if (name == "different") "evil" else "good")
            }
            val originalLocal = dir.listFiles()!!.associate { it.name to it.readText() }
            val originalRemote = storage.files.mapValues { String(it.value) }
            repeat(2) {
                val engine = SyncEngine(remote, tree, mode, saved)
                val report = engine.run("")
                saved = engine.state()
                println("$mode run=$it ${report.summary} state=$saved")
                assertEquals(names.dropLast(1), report.conflicts)
                assertTrue(report.errors.isEmpty())
                assertEquals(0, report.uploaded + report.downloaded)
                val files = Json.parseToJsonElement(saved).jsonObject.getValue("files").jsonObject
                for (name in names.dropLast(1)) assertEquals(bad, files[name])
                assertEquals("[4,${storage.times.getValue("repaired")},4,2000]", files["repaired"].toString())
                assertEquals(originalLocal, dir.listFiles()!!.associate { it.name to it.readText() })
                assertEquals(originalRemote, storage.files.mapValues { String(it.value) })
            }
        } finally { dir.deleteRecursively() }
    }
}
