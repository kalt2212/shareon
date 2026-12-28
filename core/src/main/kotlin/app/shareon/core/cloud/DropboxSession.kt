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
import kotlinx.serialization.json.booleanOrNull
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
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.CancellationException

/** Dropbox API v2. [SmbConnection.share] = optional root folder inside the Dropbox. */
class DropboxSession(
    override val conn: SmbConnection,
    tokens: AccessTokens,
    private val api: String = "https://api.dropboxapi.com/2",
    private val content: String = "https://content.dropboxapi.com/2",
) : RemoteSession {

    private val http = CloudHttp(tokens, ::classify)
    override val protocolInfo get() = "Dropbox API v2 · HTTPS"
    override val isEncrypted get() = true
    override val isConnected get() = true

    companion object {
        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val SINGLE_LIMIT = 150L * 1024 * 1024
        private const val CHUNK = 8 * 1024 * 1024

        /** Dropbox-API-Arg is an HTTP header: non-ASCII must be sent as \\uXXXX escapes. */
        fun headerJson(o: JsonObject): String = buildString {
            for (c in o.toString()) if (c.code in 0x20..0x7e) append(c) else append("\\u%04x".format(c.code))
        }

        fun classify(code: Int, body: String): ErrorKind = when {
            code == 409 && "not_found" in body -> ErrorKind.NOT_FOUND
            code == 409 && "conflict" in body -> ErrorKind.ALREADY_EXISTS
            code == 409 && ("disallowed_name" in body || "no_write_permission" in body || "restricted_content" in body) -> ErrorKind.ACCESS_DENIED
            code == 409 && "not_folder" in body -> ErrorKind.NOT_FOUND
            else -> CloudHttp.defaultKind(code)
        }
    }

    /** Dropbox paths: "" is the root, otherwise "/a/b". */
    private fun dbx(path: String): String {
        val p = Paths.join(conn.share, path)
        return if (p.isEmpty()) "" else "/$p"
    }

    private fun obj(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) ->
        k to when (v) { is String -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); is Number -> JsonPrimitive(v); is JsonObject -> v; else -> JsonPrimitive(v.toString()) }
    })

    private fun rpc(endpoint: String, args: JsonObject): JsonObject =
        http.json(Request.Builder().url("$api/$endpoint").post(args.toString().toRequestBody(JSON)).build(), endpoint)

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { throw SmbErrors.map(e) }
    }

    private fun entry(o: JsonObject, dir: String): RemoteEntry? {
        val tag = o[".tag"]?.jsonPrimitive?.contentOrNull
        if (tag == "deleted") return null
        val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!Paths.isValidName(name)) return null
        val isDir = tag == "folder"
        val t = o["server_modified"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
        return RemoteEntry(name, Paths.join(dir, name), isDir, if (isDir) 0 else o["size"]?.jsonPrimitive?.longOrNull ?: 0, t)
    }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val out = mutableListOf<RemoteEntry>()
        var r = rpc("files/list_folder", obj("path" to dbx(dir), "limit" to 2000))
        while (true) {
            r["entries"]?.jsonArray?.forEach { e -> entry(e.jsonObject, dir)?.let(out::add) }
            if (r["has_more"]?.jsonPrimitive?.booleanOrNull != true) break
            r = rpc("files/list_folder/continue", obj("cursor" to r["cursor"]!!.jsonPrimitive.content))
        }
        out
    }

    override fun stat(path: String): RemoteEntry = io {
        val p = Paths.normalize(path)
        if (dbx(p).isEmpty()) return@io RemoteEntry("", "", true, 0, 0)
        entry(rpc("files/get_metadata", obj("path" to dbx(p))), Paths.parent(p)) ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, p)
    }

    override fun exists(path: String): Boolean = io {
        try { stat(path); true } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) false else throw e }
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        val req = Request.Builder().url("$content/files/download")
            .header("Dropbox-API-Arg", headerJson(obj("path" to dbx(path)))).post(ByteArray(0).toRequestBody()).build()
        http.exec(req, "download").use { r ->
            val size = runCatching { CloudHttp.parse(r.header("Dropbox-API-Result") ?: "{}").jsonObject["size"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: -1
            r.body!!.byteStream().use { Remote.copy(it, out, size, progress) }
        }
    }

    private fun streamBody(input: InputStream, size: Long, progress: Progress?, sent: (Long) -> Unit) = object : RequestBody() {
        override fun contentType() = OCTET
        override fun contentLength() = size
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sent(Remote.copy(input, sink.outputStream(), size, progress)) }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        val commit = obj("path" to dbx(path), "mode" to if (overwrite) "overwrite" else "add", "autorename" to false, "mute" to true)
        if (size in 0..SINGLE_LIMIT) {
            var sent = 0L
            val req = Request.Builder().url("$content/files/upload").header("Dropbox-API-Arg", headerJson(commit))
                .post(streamBody(input, size, progress) { sent = it }).build()
            http.exec(req, "upload").close()
            return@io sent
        }
        // Upload session: unknown or large size, sent in 8 MB pieces; the last piece goes with the commit.
        val buf = ByteArray(CHUNK)
        var offset = 0L
        var session: String? = null
        while (true) {
            var n = 0
            while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            val last = n < buf.size
            val body = buf.copyOf(n).toRequestBody(OCTET)
            when {
                session == null && last -> {   // small file of unknown size: one plain upload
                    http.exec(Request.Builder().url("$content/files/upload").header("Dropbox-API-Arg", headerJson(commit)).post(body).build(), "upload").close()
                }
                session == null -> session = http.exec(Request.Builder().url("$content/files/upload_session/start")
                    .header("Dropbox-API-Arg", headerJson(obj("close" to false))).post(body).build(), "upload_session/start")
                    .use { CloudHttp.parse(it)["session_id"]!!.jsonPrimitive.content }
                !last -> http.exec(Request.Builder().url("$content/files/upload_session/append_v2")
                    .header("Dropbox-API-Arg", headerJson(obj("cursor" to obj("session_id" to session, "offset" to offset), "close" to false)))
                    .post(body).build(), "upload_session/append").close()
                else -> http.exec(Request.Builder().url("$content/files/upload_session/finish")
                    .header("Dropbox-API-Arg", headerJson(obj("cursor" to obj("session_id" to session, "offset" to offset), "commit" to commit)))
                    .post(body).build(), "upload_session/finish").close()
            }
            offset += n
            if (progress != null && !progress(offset, size)) throw CancellationException("cancelado")
            if (last) return@io offset
        }
        @Suppress("UNREACHABLE_CODE") offset
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        rpc("files/create_folder_v2", obj("path" to dbx(path), "autorename" to false)); Unit
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        rpc("files/move_v2", obj("from_path" to dbx(from), "to_path" to dbx(target), "autorename" to false))
        target
    }

    override fun delete(entry: RemoteEntry) = io { rpc("files/delete_v2", obj("path" to dbx(entry.path))); Unit }

    override fun close() = http.close()
}
