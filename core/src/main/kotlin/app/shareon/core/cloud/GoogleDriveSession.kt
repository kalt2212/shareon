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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.CancellationException

/**
 * Google Drive API v3 ("My Drive"). Items are addressed by id: paths are resolved folder by folder and cached.
 * Google Docs/Sheets/Slides/Drawings are shown with an Office/PDF extension and downloaded as an export.
 * Deleting moves to the Drive trash. [SmbConnection.share] = optional root folder.
 */
class GoogleDriveSession(
    override val conn: SmbConnection,
    tokens: AccessTokens,
    private val api: String = "https://www.googleapis.com/drive/v3",
    private val uploadApi: String = "https://www.googleapis.com/upload/drive/v3",
) : RemoteSession {

    private val http = CloudHttp(tokens, ::classify)
    override val protocolInfo get() = "Google Drive API v3 · HTTPS"
    override val isEncrypted get() = true
    override val isConnected get() = true

    private data class Item(val id: String, val isDir: Boolean, val exportMime: String?, val driveName: String, val entry: RemoteEntry)
    private val cache = HashMap<String, Item>()

    companion object {
        private val JSON = "application/json; charset=UTF-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        const val FOLDER = "application/vnd.google-apps.folder"
        private const val FIELDS = "nextPageToken,files(id,name,mimeType,size,modifiedTime)"

        /** Google-native type -> (export MIME type, extension shown). */
        val EXPORTS = mapOf(
            "application/vnd.google-apps.document" to ("application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx"),
            "application/vnd.google-apps.spreadsheet" to ("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx"),
            "application/vnd.google-apps.presentation" to ("application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx"),
            "application/vnd.google-apps.drawing" to ("application/pdf" to "pdf"),
        )

        fun classify(code: Int, body: String): ErrorKind = when {
            code == 403 && ("storageQuotaExceeded" in body || "insufficient" in body || "cannotModify" in body) -> ErrorKind.ACCESS_DENIED
            code == 403 && "rateLimitExceeded" in body -> ErrorKind.UNKNOWN
            else -> CloudHttp.defaultKind(code)
        }

        /** Escapes a value for a Drive search query ('...'). */
        fun q(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")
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
        val driveName = o["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val isDir = mime == FOLDER
        val export = EXPORTS[mime]
        if (!isDir && mime.startsWith("application/vnd.google-apps.") && export == null) return null   // forms, sites, shortcuts...
        val shown = if (export != null && !driveName.endsWith(".${export.second}", ignoreCase = true)) "$driveName.${export.second}" else driveName
        if (!Paths.isValidName(shown)) return null
        val t = o["modifiedTime"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
        val e = RemoteEntry(shown, Paths.join(parentRel, shown), isDir, if (isDir) 0 else o["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0, t)
        val full = Paths.join(parentFull, shown)
        // Drive allows duplicate names: the first one listed wins.
        return Item(o["id"]!!.jsonPrimitive.content, isDir, export?.first, driveName, e).also { cache.putIfAbsent(full, it) }
    }

    private fun children(folderId: String, parentFull: String, parentRel: String): List<Item> {
        val out = mutableListOf<Item>()
        val seen = HashSet<String>()
        var token: String? = null
        // Fresh listing: forget what we knew about this folder's children.
        val prefix = if (parentFull.isEmpty()) "" else "$parentFull/"
        cache.keys.removeAll { it.startsWith(prefix) && it.removePrefix(prefix).isNotEmpty() && '/' !in it.removePrefix(prefix) }
        do {
            val u = "$api/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", "'${q(folderId)}' in parents and trashed = false")
                .addQueryParameter("fields", FIELDS).addQueryParameter("pageSize", "1000").addQueryParameter("orderBy", "folder,name")
            token?.let { u.addQueryParameter("pageToken", it) }
            val r = http.json(Request.Builder().url(u.build()).get().build(), "files.list")
            r["files"]?.jsonArray?.forEach { f -> toItem(f.jsonObject, parentFull, parentRel)?.let { if (seen.add(it.entry.name)) out += it } }
            token = r["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (token != null)
        return out
    }

    private fun resolve(fullPath: String): Item {
        val p = Paths.normalize(fullPath)
        if (p.isEmpty()) return Item("root", true, null, "", RemoteEntry("", "", true, 0, 0))
        cache[p]?.let { return it }
        val parent = resolve(Paths.parent(p))
        if (!parent.isDir) throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
        children(parent.id, Paths.parent(p), "")
        return cache[p] ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
    }

    private fun find(fullPath: String): Item? = try { resolve(fullPath) } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) null else throw e }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val folder = resolve(full(dir))
        if (!folder.isDir) throw SmbErrors.of(ErrorKind.NOT_FOUND, dir)
        children(folder.id, full(dir), dir).map { it.entry }
    }

    override fun stat(path: String): RemoteEntry = io {
        val p = Paths.normalize(path)
        resolve(full(p)).entry.copy(name = Paths.name(p), path = p)
    }

    override fun exists(path: String): Boolean = io { find(full(path)) != null }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        val it = resolve(full(path))
        val url = if (it.exportMime != null) "$api/files/${it.id}/export".toHttpUrl().newBuilder().addQueryParameter("mimeType", it.exportMime).build().toString()
        else "$api/files/${it.id}?alt=media"
        http.exec(Request.Builder().url(url).get().build(), "download").use { r ->
            r.body!!.let { b -> b.byteStream().use { s -> Remote.copy(s, out, b.contentLength(), progress) } }
        }
    }

    private fun meta(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) { is List<*> -> JsonArray(v.map { JsonPrimitive(it.toString()) }); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
    }).toString().toRequestBody(JSON)

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        val p = full(path)
        val parent = resolve(Paths.parent(p))
        val existing = find(p)
        if (existing != null && (!overwrite || existing.isDir)) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $p")
        if (existing?.exportMime != null) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "Google-native file cannot be overwritten")
        // A resumable session takes the content in one request; it needs the length, so spool unknown sizes first.
        var spool: File? = null
        val (src, total) = if (size >= 0) input to size else {
            spool = File.createTempFile("shareon-up", ".part")
            spool.outputStream().use { input.copyTo(it) }
            spool.inputStream() to spool.length()
        }
        try {
            val start = if (existing != null) Request.Builder().url("$uploadApi/files/${existing.id}?uploadType=resumable").patch(meta())
            else Request.Builder().url("$uploadApi/files?uploadType=resumable").post(meta("name" to Paths.name(p), "parents" to listOf(parent.id)))
            val location = http.exec(start.header("X-Upload-Content-Length", total.toString()).build(), "upload start")
                .use { it.header("Location") } ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "no upload Location")
            var sent = 0L
            val body = object : RequestBody() {
                override fun contentType() = OCTET
                override fun contentLength() = total
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sent = Remote.copy(src, sink.outputStream(), total, progress) }
            }
            http.exec(Request.Builder().url(location).put(body).build(), "upload").use { r ->
                CloudHttp.parse(r).takeIf { it["id"] != null }?.let { o ->
                    cache.remove(p)
                    toItem(JsonObject(o + ("mimeType" to (o["mimeType"] ?: JsonPrimitive("application/octet-stream")))), Paths.parent(p), Paths.parent(path))
                }
            }
            sent
        } finally { src.close(); spool?.delete() }
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        val p = full(path)
        val parent = resolve(Paths.parent(p))
        // Drive would happily create a second folder with the same name.
        if (find(p) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $p")
        val o = http.json(Request.Builder().url("$api/files?fields=id,name,mimeType,modifiedTime")
            .post(meta("name" to Paths.name(p), "mimeType" to FOLDER, "parents" to listOf(parent.id))).build(), "mkdir")
        toItem(o, Paths.parent(p), Paths.parent(path)); Unit
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        val it = resolve(full(from))
        if (find(full(target)) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $target")
        // Google Docs keep their native name: drop the export extension we added for display.
        val ext = EXPORTS.values.firstOrNull { e -> e.first == it.exportMime }?.second
        val driveName = if (ext != null) Paths.name(target).removeSuffix(".$ext") else Paths.name(target)
        http.exec(Request.Builder().url("$api/files/${it.id}").patch(meta("name" to driveName)).build(), "rename").close()
        forget(full(from))
        target
    }

    override fun delete(entry: RemoteEntry) = io {
        val it = resolve(full(entry.path))
        http.exec(Request.Builder().url("$api/files/${it.id}").patch(meta("trashed" to true)).build(), "trash").close()
        forget(full(entry.path))
    }

    private fun forget(fullPath: String) {
        val p = Paths.normalize(fullPath)
        cache.keys.removeAll { it == p || it.startsWith("$p/") }
    }

    override fun close() = http.close()
}
