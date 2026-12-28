package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.L
import app.shareon.core.Protocol
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.core.SmbError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.time.Instant

// ---------------------------------------------------------------- in-memory storage shared by the fakes

class Node(val id: String, var name: String, var parent: Node?, val isDir: Boolean, var data: ByteArray = ByteArray(0), var native: String? = null) {
    var mtime: Long = System.currentTimeMillis()
}

class FakeFs(rootId: String) {
    private var next = 100
    val root = Node(rootId, "", null, true)
    val byId = HashMap<String, Node>().apply { put(rootId, root) }
    fun kids(n: Node) = byId.values.filter { it.parent === n }.sortedBy { it.name }
    fun child(n: Node, name: String) = kids(n).firstOrNull { it.name == name }
    fun find(path: String): Node? {
        var cur = root
        for (seg in path.trim('/').split('/').filter { it.isNotEmpty() }) cur = child(cur, seg) ?: return null
        return cur
    }
    fun create(parent: Node, name: String, dir: Boolean, data: ByteArray = ByteArray(0), native: String? = null) =
        Node("id${next++}", name, parent, dir, data, native).also { byId[it.id] = it }
    fun remove(n: Node) { kids(n).forEach(::remove); byId.remove(n.id) }
    fun pathOf(n: Node): String = if (n.parent == null) "" else pathOf(n.parent!!).let { if (it.isEmpty()) n.name else "$it/${n.name}" }
    fun seed() {
        val docs = create(root, "docs", true)
        create(docs, "leeme.txt", false, "hola desde la nube".toByteArray())
    }
}

private fun j(vararg p: Pair<String, Any?>): String = JsonObject(p.associate { (k, v) -> k to el(v) }).toString()
private fun el(v: Any?): JsonElement = when (v) {
    null -> JsonNull; is JsonElement -> v; is String -> JsonPrimitive(v); is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map { el(it) }); is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to el(x) })
    else -> JsonPrimitive(v.toString())
}
private fun ok(body: String) = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)
private fun err(code: Int, body: String = "{}") = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body.readUtf8().ifEmpty { "{}" }).jsonObject
private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()

/** Tokens: hands out "expired" first; the servers only accept "good", so every session exercises the 401 retry. */
class FakeTokens : AccessTokens {
    var current = "expired"; var invalidations = 0
    override fun get() = current
    override fun invalidate() { invalidations++; current = "good" }
}

private fun authorized(r: RecordedRequest) = r.getHeader("Authorization") == "Bearer good"

// ---------------------------------------------------------------- Dropbox

class DropboxFake(val fs: FakeFs) : Dispatcher() {
    private val sessions = HashMap<String, java.io.ByteArrayOutputStream>()
    private fun meta(n: Node) = mapOf(".tag" to if (n.isDir) "folder" else "file", "name" to n.name, "path_display" to "/" + fs.pathOf(n),
        "size" to n.data.size, "server_modified" to iso(n.mtime))
    private fun conflict(what: String) = err(409, j("error_summary" to "path/conflict/$what/.."))
    private val notFound = err(409, j("error_summary" to "path/not_found/.."))

    override fun dispatch(request: RecordedRequest): MockResponse {
        if (!authorized(request)) return err(401, j("error_summary" to "expired_access_token/"))
        val p = request.requestUrl!!.encodedPath
        val arg = request.getHeader("Dropbox-API-Arg")?.let { Json.parseToJsonElement(it).jsonObject }
        when (p) {
            "/2/files/list_folder", "/2/files/list_folder/continue" -> {
                val b = request.json()
                val (path, offset) = b.s("cursor")?.split("|")?.let { it[0] to it[1].toInt() } ?: (b.s("path")!! to 0)
                val dir = fs.find(path) ?: return notFound
                val kids = fs.kids(dir)
                val page = kids.drop(offset).take(2)   // tiny pages: exercises has_more
                val more = offset + 2 < kids.size
                return ok(j("entries" to page.map(::meta), "has_more" to more, "cursor" to "$path|${offset + 2}"))
            }
            "/2/files/get_metadata" -> return fs.find(request.json().s("path")!!)?.let { ok(j(*meta(it).toList().toTypedArray())) } ?: notFound
            "/2/files/create_folder_v2" -> {
                val path = request.json().s("path")!!
                if (fs.find(path) != null) return conflict("folder")
                val parent = fs.find(path.substringBeforeLast('/')) ?: return notFound
                return ok(j("metadata" to meta(fs.create(parent, path.substringAfterLast('/'), true))))
            }
            "/2/files/move_v2" -> {
                val b = request.json(); val n = fs.find(b.s("from_path")!!) ?: return notFound
                val to = b.s("to_path")!!
                if (fs.find(to) != null) return conflict("folder")
                n.name = to.substringAfterLast('/'); n.parent = fs.find(to.substringBeforeLast('/'))
                return ok(j("metadata" to meta(n)))
            }
            "/2/files/delete_v2" -> { val n = fs.find(request.json().s("path")!!) ?: return notFound; fs.remove(n); return ok("{}") }
            "/2/files/download" -> {
                val n = fs.find(arg!!.s("path")!!) ?: return notFound
                return MockResponse().setResponseCode(200).setHeader("Dropbox-API-Result", j("size" to n.data.size)).setBody(okio.Buffer().write(n.data))
            }
            "/2/files/upload" -> return commit(arg!!, request.body.readByteArray())
            "/2/files/upload_session/start" -> {
                val id = "s${sessions.size}"; sessions[id] = java.io.ByteArrayOutputStream().apply { write(request.body.readByteArray()) }
                return ok(j("session_id" to id))
            }
            "/2/files/upload_session/append_v2" -> {
                val c = arg!!["cursor"]!!.jsonObject; val buf = sessions.getValue(c.s("session_id")!!)
                if (c["offset"]!!.jsonPrimitive.longOrNull != buf.size().toLong()) return err(409, j("error_summary" to "incorrect_offset/"))
                buf.write(request.body.readByteArray()); return ok("null")
            }
            "/2/files/upload_session/finish" -> {
                val c = arg!!["cursor"]!!.jsonObject; val buf = sessions.getValue(c.s("session_id")!!)
                if (c["offset"]!!.jsonPrimitive.longOrNull != buf.size().toLong()) return err(409, j("error_summary" to "incorrect_offset/"))
                buf.write(request.body.readByteArray())
                return commit(arg["commit"]!!.jsonObject, buf.toByteArray())
            }
        }
        return err(404)
    }

    private fun commit(c: JsonObject, data: ByteArray): MockResponse {
        val path = c.s("path")!!
        val existing = fs.find(path)
        if (existing != null && c.s("mode") != "overwrite") return conflict("file")
        val parent = fs.find(path.substringBeforeLast('/')) ?: return notFound
        val n = existing ?: fs.create(parent, path.substringAfterLast('/'), false)
        n.data = data; n.mtime = System.currentTimeMillis()
        return ok(j(*meta(n).toList().toTypedArray()))
    }
}

// ---------------------------------------------------------------- OneDrive (Graph)

class GraphFake(val fs: FakeFs, val server: () -> MockWebServer) : Dispatcher() {
    private val uploads = HashMap<String, Pair<String, java.io.ByteArrayOutputStream>>()
    private fun meta(n: Node) = buildMap<String, Any?> {
        put("id", n.id); put("name", n.name); put("size", n.data.size); put("lastModifiedDateTime", iso(n.mtime))
        if (n.isDir) put("folder", mapOf("childCount" to fs.kids(n).size)) else put("file", mapOf<String, Any>())
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        if (url.encodedPath.startsWith("/dl/")) {   // pre-authenticated download: must come without the token
            if (request.getHeader("Authorization") != null) return err(400)
            return MockResponse().setBody(okio.Buffer().write(fs.byId.getValue(url.encodedPath.removePrefix("/dl/")).data))
        }
        if (url.encodedPath.startsWith("/up/")) {
            if (request.getHeader("Authorization") != null) return err(400)
            val (path, buf) = uploads.getValue(url.encodedPath.removePrefix("/up/"))
            val range = Regex("""bytes (\d+)-(\d+)/(\d+)""").find(request.getHeader("Content-Range")!!)!!.groupValues
            if (range[1].toLong() != buf.size().toLong()) return err(416)
            buf.write(request.body.readByteArray())
            if (buf.size().toLong() < range[3].toLong()) return MockResponse().setResponseCode(202).setBody(j("nextExpectedRanges" to listOf("${buf.size()}-")))
            val parent = fs.find(path.substringBeforeLast('/', "")) ?: return err(404)
            val n = fs.find(path) ?: fs.create(parent, path.substringAfterLast('/'), false)
            n.data = buf.toByteArray(); return MockResponse().setResponseCode(201).setBody(j(*meta(n).toList().toTypedArray()))
        }
        if (!authorized(request)) return err(401)
        val raw = url.encodedPath.removePrefix("/v1.0/me/drive/root")
        val (path, suffix) = if (raw.startsWith(":")) {
            val end = raw.indexOf(':', 1)
            URLDecoder.decode(raw.substring(2, end).replace("+", "%2B"), "UTF-8") to raw.substring(end + 1)
        } else "" to raw
        val conflict = url.queryParameter("@microsoft.graph.conflictBehavior")
        val node = fs.find(path)
        return when {
            suffix == "/children" && request.method == "GET" -> {
                val n = node ?: return err(404)
                val skip = url.queryParameter("skip")?.toInt() ?: 0
                val kids = fs.kids(n)
                val next = if (skip + 2 < kids.size) server().url("/v1.0/me/drive/root" + raw.substringBefore("/children") + "/children?skip=${skip + 2}").toString() else null
                ok(j("value" to kids.drop(skip).take(2).map(::meta), "@odata.nextLink" to next))
            }
            suffix == "/children" && request.method == "POST" -> {
                val b = request.json(); val n = node ?: return err(404)
                if (fs.child(n, b.s("name")!!) != null) return err(409, j("error" to mapOf("code" to "nameAlreadyExists")))
                MockResponse().setResponseCode(201).setBody(j(*meta(fs.create(n, b.s("name")!!, true)).toList().toTypedArray()))
            }
            suffix == "/content" && request.method == "GET" -> node?.let { MockResponse().setResponseCode(302).setHeader("Location", server().url("/dl/${it.id}")) } ?: err(404)
            suffix == "/content" && request.method == "PUT" -> {
                if (node != null && conflict == "fail") return err(409, j("error" to mapOf("code" to "nameAlreadyExists")))
                val parent = fs.find(path.substringBeforeLast('/', "")) ?: return err(404)
                val n = node ?: fs.create(parent, path.substringAfterLast('/'), false)
                n.data = request.body.readByteArray(); MockResponse().setResponseCode(201).setBody(j(*meta(n).toList().toTypedArray()))
            }
            suffix == "/createUploadSession" -> {
                val c = request.json()["item"]?.jsonObject?.s("@microsoft.graph.conflictBehavior")
                if (node != null && c == "fail") return err(409, j("error" to mapOf("code" to "nameAlreadyExists")))
                val id = "u${uploads.size}"; uploads[id] = path to java.io.ByteArrayOutputStream()
                ok(j("uploadUrl" to server().url("/up/$id").toString()))
            }
            suffix.isEmpty() && request.method == "GET" -> node?.let { ok(j(*meta(it).toList().toTypedArray())) } ?: err(404)
            suffix.isEmpty() && request.method == "PATCH" -> {
                val n = node ?: return err(404); val name = request.json().s("name")!!
                if (fs.child(n.parent!!, name) != null) return err(409)
                n.name = name; ok(j(*meta(n).toList().toTypedArray()))
            }
            suffix.isEmpty() && request.method == "DELETE" -> { fs.remove(node ?: return err(404)); MockResponse().setResponseCode(204) }
            else -> err(400)
        }
    }
}

// ---------------------------------------------------------------- Box

class BoxFake(val fs: FakeFs) : Dispatcher() {
    private fun meta(n: Node) = mapOf("type" to if (n.isDir) "folder" else "file", "id" to n.id, "name" to n.name, "size" to n.data.size,
        "modified_at" to "2026-10-26T10:00:00-07:00")

    override fun dispatch(request: RecordedRequest): MockResponse {
        if (!authorized(request)) return err(401)
        val url = request.requestUrl!!
        val p = url.encodedPath
        Regex("^/2.0/folders/(\\w+)/items$").find(p)?.let { m ->
            val n = fs.byId[m.groupValues[1]] ?: return err(404)
            val offset = url.queryParameter("offset")!!.toInt()
            val kids = fs.kids(n)
            return ok(j("entries" to kids.drop(offset).take(2).map(::meta), "total_count" to kids.size, "offset" to offset))
        }
        Regex("^/2.0/files/(\\w+)/content$").find(p)?.let { m ->
            return MockResponse().setBody(okio.Buffer().write((fs.byId[m.groupValues[1]] ?: return err(404)).data))
        }
        if (p == "/api/2.0/files/content" || Regex("^/api/2.0/files/(\\w+)/content$").matches(p)) {
            val (attrs, data) = multipart(request)
            val n = if (p == "/api/2.0/files/content") {
                val parent = fs.byId[attrs["parent"]!!.jsonObject.s("id")!!] ?: return err(404)
                if (fs.child(parent, attrs.s("name")!!) != null) return err(409, j("code" to "item_name_in_use"))
                fs.create(parent, attrs.s("name")!!, false)
            } else fs.byId[p.split('/')[4]] ?: return err(404)
            n.data = data
            return MockResponse().setResponseCode(201).setBody(j("entries" to listOf(meta(n))))
        }
        if (p == "/2.0/folders" && request.method == "POST") {
            val b = request.json(); val parent = fs.byId[b["parent"]!!.jsonObject.s("id")!!] ?: return err(404)
            if (fs.child(parent, b.s("name")!!) != null) return err(409, j("code" to "item_name_in_use"))
            return MockResponse().setResponseCode(201).setBody(j(*meta(fs.create(parent, b.s("name")!!, true)).toList().toTypedArray()))
        }
        Regex("^/2.0/(files|folders)/(\\w+)$").find(p)?.let { m ->
            val n = fs.byId[m.groupValues[2]] ?: return err(404)
            return when (request.method) {
                "PUT" -> { val name = request.json().s("name")!!; if (fs.child(n.parent!!, name) != null) err(409) else { n.name = name; ok(j(*meta(n).toList().toTypedArray())) } }
                "DELETE" -> { if (n.isDir && fs.kids(n).isNotEmpty() && url.queryParameter("recursive") != "true") err(400) else { fs.remove(n); MockResponse().setResponseCode(204) } }
                else -> err(405)
            }
        }
        return err(404)
    }

    /** Minimal multipart/form-data reader: (attributes JSON, file bytes). */
    private fun multipart(r: RecordedRequest): Pair<JsonObject, ByteArray> {
        val boundary = r.getHeader("Content-Type")!!.substringAfter("boundary=")
        val raw = r.body.readByteArray()
        val text = String(raw, Charsets.ISO_8859_1)
        val parts = text.split("--$boundary").filter { it.contains("Content-Disposition") }
        fun bodyOf(part: String) = part.substringAfter("\r\n\r\n").removeSuffix("\r\n")
        val attrs = Json.parseToJsonElement(String(bodyOf(parts.first { "name=\"attributes\"" in it }).toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)).jsonObject
        val file = bodyOf(parts.first { "name=\"file\"" in it }).toByteArray(Charsets.ISO_8859_1)
        return attrs to file
    }
}

// ---------------------------------------------------------------- Google Drive

class DriveFake(val fs: FakeFs, val server: () -> MockWebServer) : Dispatcher() {
    private val sessions = HashMap<String, Pair<String?, Pair<String, String>?>>()   // id -> (existing id, (name, parent))
    private fun meta(n: Node) = buildMap<String, Any?> {
        put("id", n.id); put("name", n.name); put("modifiedTime", iso(n.mtime))
        put("mimeType", if (n.isDir) GoogleDriveSession.FOLDER else n.native ?: "application/octet-stream")
        if (!n.isDir && n.native == null) put("size", n.data.size.toString())
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val p = url.encodedPath
        if (!authorized(request)) return err(401)
        if (p.startsWith("/session/")) {
            val (existing, create) = sessions.remove(p.removePrefix("/session/")) ?: return err(404)
            val data = request.body.readByteArray()
            if (request.getHeader("Content-Length")?.toLong() != data.size.toLong()) return err(400)
            val n = existing?.let { fs.byId.getValue(it) } ?: fs.create(fs.byId.getValue(create!!.second), create.first, false)
            n.data = data; return ok(j(*meta(n).toList().toTypedArray()))
        }
        if (p == "/drive/v3/files" && request.method == "GET") {
            val parent = Regex("'(.*)' in parents").find(url.queryParameter("q")!!)!!.groupValues[1]
            val kids = fs.kids(fs.byId[parent] ?: return err(404))
            val start = url.queryParameter("pageToken")?.toInt() ?: 0
            return ok(j("files" to kids.drop(start).take(2).map(::meta), "nextPageToken" to if (start + 2 < kids.size) "${start + 2}" else null))
        }
        if (p == "/drive/v3/files" && request.method == "POST") {
            val b = request.json()
            val parent = fs.byId.getValue(b["parents"]!!.jsonArray[0].jsonPrimitive.content)
            return ok(j(*meta(fs.create(parent, b.s("name")!!, b.s("mimeType") == GoogleDriveSession.FOLDER)).toList().toTypedArray()))
        }
        if (p == "/upload/drive/v3/files" && request.method == "POST") {
            val b = request.json(); val id = "n${sessions.size}${System.nanoTime()}"
            sessions[id] = null to (b.s("name")!! to b["parents"]!!.jsonArray[0].jsonPrimitive.content)
            return MockResponse().setResponseCode(200).setHeader("Location", server().url("/session/$id"))
        }
        Regex("^/upload/drive/v3/files/(\\w+)$").find(p)?.let { m ->
            val id = "e${System.nanoTime()}"; sessions[id] = m.groupValues[1] to null
            return MockResponse().setResponseCode(200).setHeader("Location", server().url("/session/$id"))
        }
        Regex("^/drive/v3/files/(\\w+)(/export)?$").find(p)?.let { m ->
            val n = fs.byId[m.groupValues[1]] ?: return err(404)
            if (m.groupValues[2] == "/export") return MockResponse().setBody("EXPORT:${url.queryParameter("mimeType")}")
            if (request.method == "GET" && url.queryParameter("alt") == "media") {
                if (n.native != null) return err(403, j("error" to mapOf("message" to "fileNotDownloadable")))
                return MockResponse().setBody(okio.Buffer().write(n.data))
            }
            if (request.method == "PATCH") {
                val b = request.json()
                if (b["trashed"]?.jsonPrimitive?.booleanOrNull == true) fs.remove(n) else n.name = b.s("name")!!
                return ok(j(*meta(n).toList().toTypedArray()))
            }
        }
        return err(404)
    }
}

// ---------------------------------------------------------------- the tests

class CloudProvidersTest : CloudTlsTest() {
    private lateinit var server: MockWebServer
    private val tokens = FakeTokens()

    @Before fun setUp() { L.es = true; server = tlsServer() }
    @After fun tearDown() { server.shutdown() }

    private fun base() = server.url("").toString().trimEnd('/')
    private fun conn(p: Protocol) = SmbConnection("c", p.label, "", "", protocol = p)

    /** The same operations the app performs, against each fake. */
    private fun exercise(s: RemoteSession) {
        // 401 on the first call, then a fresh token.
        assertTrue(s.list("").any { it.name == "docs" && it.isDirectory })
        assertTrue(tokens.invalidations >= 1)
        assertTrue(s.list("docs").any { it.name == "leeme.txt" && it.size > 0 })
        val out = ByteArrayOutputStream(); s.download("docs/leeme.txt", out)
        assertEquals("hola desde la nube", out.toString(Charsets.UTF_8))

        s.mkdir("prueba ñ")
        try { s.mkdir("prueba ñ"); fail("mkdir twice") } catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        // Several files so listings need more than one page.
        for (i in 1..5) s.upload("prueba ñ/f$i.txt", ByteArrayInputStream("$i".toByteArray()), 1)
        assertEquals((1..5).map { "f$it.txt" }.toSet(), s.list("prueba ñ").map { it.name }.toSet())
        try { s.upload("prueba ñ/f1.txt", ByteArrayInputStream("x".toByteArray()), 1); fail("no overwrite") }
        catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        s.upload("prueba ñ/f1.txt", ByteArrayInputStream("nuevo".toByteArray()), 5, overwrite = true)
        assertEquals("nuevo", ByteArrayOutputStream().also { s.download("prueba ñ/f1.txt", it) }.toString(Charsets.UTF_8))

        // Big file of unknown size: chunked/session upload paths.
        val big = ByteArray(9 * 1024 * 1024 + 77) { (it % 13).toByte() }
        var last = 0L
        assertEquals(big.size.toLong(), s.upload("prueba ñ/grande.bin", ByteArrayInputStream(big), -1, progress = { d, _ -> last = d; true }))
        assertEquals(big.size.toLong(), last)
        assertTrue(big.contentEquals(ByteArrayOutputStream().also { s.download("prueba ñ/grande.bin", it) }.toByteArray()))

        val renamed = s.rename("prueba ñ/f2.txt", "dos.txt")
        assertFalse(s.exists("prueba ñ/f2.txt")); assertTrue(s.exists(renamed))
        try { s.rename("prueba ñ/f3.txt", "dos.txt"); fail("rename onto existing") } catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        s.delete(s.stat("prueba ñ/f4.txt"))
        assertFalse(s.exists("prueba ñ/f4.txt"))
        s.delete(s.stat("prueba ñ"))
        assertFalse(s.exists("prueba ñ"))
        try { s.list("no existe"); fail("missing") } catch (e: SmbError) { assertEquals(ErrorKind.NOT_FOUND, e.kind) }
        s.close()
    }

    @Test fun dropbox() {
        val fs = FakeFs("dbroot").apply { seed() }
        server.dispatcher = DropboxFake(fs); server.start()
        exercise(DropboxSession(conn(Protocol.DROPBOX), tokens, "${base()}/2", "${base()}/2"))
        // Non-ASCII arguments travel escaped in the Dropbox-API-Arg header.
        assertEquals("{\"path\":\"/caf\\u00e9\"}", DropboxSession.headerJson(JsonObject(mapOf("path" to JsonPrimitive("/caf\u00e9")))))
    }

    @Test fun oneDrive() {
        val fs = FakeFs("odroot").apply { seed() }
        server.dispatcher = GraphFake(fs) { server }; server.start()
        exercise(OneDriveSession(conn(Protocol.ONEDRIVE), tokens, "${base()}/v1.0"))
    }

    @Test fun box() {
        val fs = FakeFs("0").apply { seed() }
        server.dispatcher = BoxFake(fs); server.start()
        exercise(BoxSession(conn(Protocol.BOX), tokens, "${base()}/2.0", "${base()}/api/2.0"))
    }

    @Test fun googleDrive() {
        val fs = FakeFs("root").apply { seed() }
        val doc = fs.create(fs.root, "Informe", false, native = "application/vnd.google-apps.document")
        server.dispatcher = DriveFake(fs) { server }; server.start()
        val s = GoogleDriveSession(conn(Protocol.GDRIVE), tokens, "${base()}/drive/v3", "${base()}/upload/drive/v3")
        // Google Docs appear with an Office extension and download as an export.
        assertTrue(s.list("").any { it.name == "Informe.docx" })
        val out = ByteArrayOutputStream(); s.download("Informe.docx", out)
        assertEquals("EXPORT:application/vnd.openxmlformats-officedocument.wordprocessingml.document", out.toString())
        s.rename("Informe.docx", "Memoria.docx")
        assertEquals("Memoria", doc.name)
        exercise(s)
    }

    @Test fun oauthTokensRefreshAndRotate() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val form = request.body.readUtf8()
                return if ("refresh_token=r1" in form && "client_id=app" in form) ok(j("access_token" to "a2", "expires_in" to 3600, "refresh_token" to "r2"))
                else err(400, j("error" to "invalid_grant"))
            }
        }
        server.start()
        val provider = OAuthProvider.DROPBOX.copy(tokenUrl = server.url("/token").toString())
        val store = app.shareon.core.TokenStore.Memory(j("access_token" to "a1", "refresh_token" to "r1", "expires_at" to 1))
        var now = 10_000L
        val t = OAuthTokens(store, provider, OAuthApp("app"), now = { now })
        assertEquals("a2", t.get())                       // expired -> refreshed
        assertTrue("r2" in store.get()!!)                  // rotated refresh token kept
        assertEquals("a2", t.get())                       // still valid: no request
        assertEquals(1, server.requestCount)
        now += 4_000_000                                  // expired again, refresh token r2 is rejected -> sign in again
        try { t.get(); fail() } catch (e: SmbError) { assertEquals(ErrorKind.NEEDS_SIGN_IN, e.kind) }
    }

    @Test fun authorizeUrlHasPkceAndState() {
        val r = OAuthFlow.start(OAuthProvider.DROPBOX, OAuthApp("key123"))
        val u = okhttp3.HttpUrl.Builder().scheme("https").host("x").build().resolve(r.url)!!
        assertEquals("key123", u.queryParameter("client_id"))
        assertEquals(OAuthProvider.REDIRECT_URI, u.queryParameter("redirect_uri"))
        assertEquals("S256", u.queryParameter("code_challenge_method"))
        assertEquals("offline", u.queryParameter("token_access_type"))
        assertEquals(r.state, u.queryParameter("state"))
        try { OAuthFlow.finish(OAuthProvider.DROPBOX, OAuthApp("key123"), r, "code", "otro-state", app.shareon.core.TokenStore.Memory()); fail() }
        catch (e: SmbError) { assertEquals(ErrorKind.NEEDS_SIGN_IN, e.kind) }
        // Box has no PKCE and sends the secret instead.
        assertTrue("code_challenge" !in OAuthFlow.start(OAuthProvider.BOX, OAuthApp("id", "secret")).url)
    }
}
