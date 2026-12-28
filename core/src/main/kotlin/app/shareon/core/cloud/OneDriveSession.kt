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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.CancellationException

/** OneDrive (personal and business) through Microsoft Graph. [SmbConnection.share] = optional root folder. */
class OneDriveSession(
    override val conn: SmbConnection,
    tokens: AccessTokens,
    private val graph: String = "https://graph.microsoft.com/v1.0",
) : RemoteSession {

    private val http = CloudHttp(tokens, { code, _ -> CloudHttp.defaultKind(code) })
    override val protocolInfo get() = "Microsoft Graph · HTTPS"
    override val isEncrypted get() = true
    override val isConnected get() = true

    companion object {
        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val SIMPLE_LIMIT = 4L * 1024 * 1024
        /** Upload pieces must be multiples of 320 KiB. */
        private const val CHUNK = 320 * 1024 * 32

        fun enc(seg: String): String = URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
    }

    private fun full(path: String) = Paths.join(conn.share, path)

    /** Item address: ".../root" or ".../root:/a/b:" (append "/children", "/content"... after it). */
    private fun item(path: String): String {
        val p = full(path)
        return if (p.isEmpty()) "$graph/me/drive/root" else "$graph/me/drive/root:/" + p.split('/').joinToString("/") { enc(it) } + ":"
    }

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { throw SmbErrors.map(e) }
    }

    private fun entry(o: JsonObject, dir: String): RemoteEntry? {
        val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!Paths.isValidName(name)) return null
        val isDir = o["folder"] != null || o["package"] != null
        val t = o["lastModifiedDateTime"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
        return RemoteEntry(name, Paths.join(dir, name), isDir, if (isDir) 0 else o["size"]?.jsonPrimitive?.longOrNull ?: 0, t)
    }

    private fun json(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) { is JsonObject -> v; is String -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
    }).toString().toRequestBody(JSON)

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val out = mutableListOf<RemoteEntry>()
        var url: String? = item(dir) + "/children?\$top=1000&\$select=name,size,lastModifiedDateTime,folder,package,file"
        while (url != null) {
            val r = http.json(Request.Builder().url(url).get().build(), "children")
            r["value"]?.jsonArray?.forEach { e -> entry(e.jsonObject, dir)?.let(out::add) }
            url = r["@odata.nextLink"]?.jsonPrimitive?.contentOrNull
        }
        out
    }

    override fun stat(path: String): RemoteEntry = io {
        val p = Paths.normalize(path)
        val o = http.json(Request.Builder().url(item(p)).get().build(), "item")
        if (p.isEmpty()) RemoteEntry("", "", true, 0, 0) else entry(o, Paths.parent(p)) ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
    }

    override fun exists(path: String): Boolean = io {
        try { stat(path); true } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) false else throw e }
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        http.execRedirectPlain(Request.Builder().url(item(path) + "/content").get().build(), "content").use { r ->
            r.body!!.let { b -> b.byteStream().use { Remote.copy(it, out, b.contentLength(), progress) } }
        }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        val conflict = if (overwrite) "replace" else "fail"
        if (size in 0..SIMPLE_LIMIT) {
            var sent = 0L
            val body = object : RequestBody() {
                override fun contentType() = OCTET
                override fun contentLength() = size
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sent = Remote.copy(input, sink.outputStream(), size, progress) }
            }
            http.exec(Request.Builder().url(item(path) + "/content?@microsoft.graph.conflictBehavior=$conflict").put(body).build(), "upload").close()
            return@io sent
        }
        // Upload sessions need the total size up front: spool an unknown-size stream first.
        var spool: File? = null
        val (src, total) = if (size >= 0) input to size else {
            spool = File.createTempFile("shareon-up", ".part")
            spool.outputStream().use { input.copyTo(it) }
            spool.inputStream() to spool.length()
        }
        try {
            val uploadUrl = http.json(Request.Builder().url(item(path) + "/createUploadSession")
                .post(json("item" to JsonObject(mapOf("@microsoft.graph.conflictBehavior" to JsonPrimitive(conflict))))).build(), "createUploadSession")
                .get("uploadUrl")?.jsonPrimitive?.contentOrNull ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "no uploadUrl")
            val buf = ByteArray(CHUNK)
            var offset = 0L
            src.use {
                while (offset < total || total == 0L) {
                    var n = 0
                    while (n < buf.size) { val r = src.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                    if (n == 0 && total > 0) break
                    // The pre-authenticated URL must not receive the bearer token.
                    http.execPlain(Request.Builder().url(uploadUrl)
                        .header("Content-Range", "bytes $offset-${offset + n - 1}/$total")
                        .put(buf.copyOf(n).toRequestBody(OCTET)).build(), "upload piece").close()
                    offset += n
                    if (progress != null && !progress(offset, total)) throw CancellationException("cancelado")
                    if (total == 0L) break
                }
            }
            offset
        } finally { spool?.delete() }
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        http.exec(Request.Builder().url(item(Paths.parent(path)) + "/children").post(json(
            "name" to Paths.name(path), "folder" to JsonObject(emptyMap()), "@microsoft.graph.conflictBehavior" to "fail",
        )).build(), "mkdir").close()
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        http.exec(Request.Builder().url(item(from) + "?@microsoft.graph.conflictBehavior=fail").patch(json("name" to Paths.name(target))).build(), "rename").close()
        target
    }

    /** Goes to the OneDrive recycle bin. */
    override fun delete(entry: RemoteEntry) = io { http.exec(Request.Builder().url(item(entry.path)).delete().build(), "delete").close() }

    override fun close() = http.close()
}
