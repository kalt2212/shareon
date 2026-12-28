package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.Paths
import app.shareon.core.Progress
import app.shareon.core.Remote
import app.shareon.core.RemoteEntry
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.core.SmbError
import app.shareon.core.SmbErrors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.InputStream
import java.io.OutputStream
import java.time.OffsetDateTime
import java.util.concurrent.CancellationException

/**
 * Box. Items are addressed by id, so paths are resolved folder by folder (and cached for the session).
 * [SmbConnection.share] = optional root folder. Deleted items go to the Box trash.
 */
class BoxSession(
    override val conn: SmbConnection,
    tokens: AccessTokens,
    private val api: String = "https://api.box.com/2.0",
    private val uploadApi: String = "https://upload.box.com/api/2.0",
) : RemoteSession {

    private val http = CloudHttp(tokens, { code, _ -> CloudHttp.defaultKind(code) })
    override val protocolInfo get() = "Box API 2.0 · HTTPS"
    override val isEncrypted get() = true
    override val isConnected get() = true

    private data class Item(val id: String, val isDir: Boolean, val entry: RemoteEntry)
    /** Full path from the Box root ("" = root) -> item. */
    private val cache = HashMap<String, Item>()

    companion object {
        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val FIELDS = "id,type,name,size,modified_at"
    }

    private fun full(path: String) = Paths.join(conn.share, path)

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { throw SmbErrors.map(e) }
    }

    private fun toItem(o: JsonObject, parentFull: String, parentRel: String): Item? {
        val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val type = o["type"]?.jsonPrimitive?.contentOrNull
        if (type == "web_link" || !Paths.isValidName(name)) return null
        val isDir = type == "folder"
        val t = o["modified_at"]?.jsonPrimitive?.contentOrNull?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: 0
        val e = RemoteEntry(name, Paths.join(parentRel, name), isDir, if (isDir) 0 else o["size"]?.jsonPrimitive?.longOrNull ?: 0, t)
        return Item(o["id"]!!.jsonPrimitive.content, isDir, e).also { cache[Paths.join(parentFull, name)] = it }
    }

    private fun children(folderId: String, parentFull: String, parentRel: String): List<Item> {
        val out = mutableListOf<Item>()
        var offset = 0
        while (true) {
            val r = http.json(Request.Builder().url("$api/folders/$folderId/items?fields=$FIELDS&limit=1000&offset=$offset").get().build(), "items")
            val entries = r["entries"]?.jsonArray.orEmpty()
            entries.forEach { e -> toItem(e.jsonObject, parentFull, parentRel)?.let(out::add) }
            offset += entries.size
            val total = r["total_count"]?.jsonPrimitive?.intOrNull ?: offset
            if (entries.isEmpty() || offset >= total) break
        }
        return out
    }

    /** Resolves a full path (from the Box root) to an item, walking and caching folder listings. */
    private fun resolve(fullPath: String): Item {
        val p = Paths.normalize(fullPath)
        if (p.isEmpty()) return Item("0", true, RemoteEntry("", "", true, 0, 0))
        cache[p]?.let { return it }
        val parent = resolve(Paths.parent(p))
        if (!parent.isDir) throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
        children(parent.id, Paths.parent(p), "")
        return cache[p] ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
    }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val folder = resolve(full(dir))
        if (!folder.isDir) throw SmbErrors.of(ErrorKind.NOT_FOUND, dir)
        children(folder.id, full(dir), dir).map { it.entry }
    }

    override fun stat(path: String): RemoteEntry = io {
        val p = Paths.normalize(path)
        val it = resolve(full(p))
        it.entry.copy(name = Paths.name(p), path = p)
    }

    override fun exists(path: String): Boolean = io {
        try { resolve(full(path)); true } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) false else throw e }
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        val it = resolve(full(path))
        http.execRedirectPlain(Request.Builder().url("$api/files/${it.id}/content").get().build(), "content").use { r ->
            r.body!!.byteStream().use { s -> Remote.copy(s, out, it.entry.size, progress) }
        }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        val p = full(path)
        val parent = resolve(Paths.parent(p))
        val existing = try { resolve(p) } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) null else throw e }
        if (existing != null && (!overwrite || existing.isDir)) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $p")
        var sent = 0L
        val file = object : RequestBody() {
            override fun contentType() = OCTET
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sent = Remote.copy(input, sink.outputStream(), size, progress) }
        }
        val attrs = if (existing != null) "{}" else JsonObject(mapOf(
            "name" to JsonPrimitive(Paths.name(p)), "parent" to JsonObject(mapOf("id" to JsonPrimitive(parent.id))),
        )).toString()
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("attributes", attrs)
            .addFormDataPart("file", Paths.name(p), file).build()
        val url = if (existing != null) "$uploadApi/files/${existing.id}/content" else "$uploadApi/files/content"
        http.exec(Request.Builder().url(url).post(body).build(), "upload").use { r ->
            CloudHttp.parse(r)["entries"]?.jsonArray?.firstOrNull()?.jsonObject?.let { toItem(it, Paths.parent(p), Paths.parent(path)) }
        }
        sent
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        val p = full(path)
        val parent = resolve(Paths.parent(p))
        val o = http.json(Request.Builder().url("$api/folders?fields=$FIELDS").post(JsonObject(mapOf(
            "name" to JsonPrimitive(Paths.name(p)), "parent" to JsonObject(mapOf("id" to JsonPrimitive(parent.id))),
        )).toString().toRequestBody(JSON)).build(), "mkdir")
        toItem(o, Paths.parent(p), Paths.parent(path)); Unit
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        val it = resolve(full(from))
        http.exec(Request.Builder().url("$api/${if (it.isDir) "folders" else "files"}/${it.id}")
            .put(JsonObject(mapOf("name" to JsonPrimitive(Paths.name(target)))).toString().toRequestBody(JSON)).build(), "rename").close()
        forget(full(from))
        target
    }

    override fun delete(entry: RemoteEntry) = io {
        val it = resolve(full(entry.path))
        val url = if (it.isDir) "$api/folders/${it.id}?recursive=true" else "$api/files/${it.id}"
        http.exec(Request.Builder().url(url).delete().build(), "delete").close()
        forget(full(entry.path))
    }

    /** Drops a path and everything under it from the cache. */
    private fun forget(fullPath: String) {
        val p = Paths.normalize(fullPath)
        cache.keys.removeAll { it == p || it.startsWith("$p/") }
    }

    override fun close() = http.close()
}
