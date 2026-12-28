package app.shareon.core

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.EOFException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.net.SocketException
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * WebDAV (Nextcloud, ownCloud, Synology, IIS, Apache mod_dav...) over HTTPS or HTTP, Basic or Digest authentication.
 * [SmbConnection.share] is the base path on the server, e.g. "remote.php/dav/files/ana" for Nextcloud.
 * HTTPS uses the system CAs and host-name checks (OkHttp defaults). TLS versions, cipher suites and key-exchange
 * groups are deliberately left to OkHttp and the platform (no ConnectionSpec, curves or named groups are forced), so
 * hybrid post-quantum groups arrive with the OS TLS stack when it offers them (ADR-79).
 */
class WebDavSession private constructor(
    override val conn: SmbConnection,
    private val http: OkHttpClient,
    private val auth: HttpAuth? = null,
) : RemoteSession {

    override val protocolInfo: String get() =
        (if (conn.protocol == Protocol.WEBDAVS) "WebDAV · HTTPS" else L.t("WebDAV · HTTP (sin cifrar)", "WebDAV · HTTP (not encrypted)")) +
            (if (auth?.md5Only == true) L.t(" · aviso: autenticación Digest con MD5", " · warning: Digest authentication with MD5") else "")
    override val isEncrypted: Boolean get() = conn.protocol == Protocol.WEBDAVS
    override val isConnected: Boolean get() = true   // stateless: every call is its own request

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private const val PROPS = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop>""" +
            """<d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

        fun open(conn: SmbConnection, password: String?, timeoutSeconds: Long = 20, profileTrust: ProfileTrust? = null): WebDavSession {
            if (conn.username.isNotEmpty() && password.isNullOrEmpty()) throw SmbErrors.of(ErrorKind.NO_PASSWORD, "no password for ${conn.id}")
            val auth = if (conn.username.isEmpty()) null else HttpAuth(conn.username, password ?: "")
            val http = OkHttpClient.Builder()
                .useProfileTrust(profileTrust, conn)
                .apply { auth?.let { addInterceptor(it); authenticator(it) } }
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds * 3, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds * 3, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            val s = WebDavSession(conn, http, auth)
            try {
                s.propfind("", depth = 0)   // checks address, credentials and base path in one request
            } catch (e: Exception) {
                s.close(); throw if (e is SmbError) e else SmbErrors.map(e)
            }
            return s
        }

        private fun rfc1123(s: String?): Long =
            runCatching { ZonedDateTime.parse(s!!.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrDefault(0)
    }

    private fun url(path: String, dir: Boolean = false): HttpUrl {
        val b = HttpUrl.Builder()
            .scheme(if (conn.protocol == Protocol.WEBDAVS) "https" else "http")
            .host(conn.host)
            .port(conn.port)
        Paths.normalize(conn.share).split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        Paths.normalize(path).split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        if (dir) b.addPathSegment("")
        return b.build()
    }

    private fun req(u: HttpUrl) = Request.Builder().url(u)

    private fun check(r: Response, what: String, conflict: ErrorKind = ErrorKind.ALREADY_EXISTS): Response {
        if (r.isSuccessful) return r
        val code = r.code
        r.close()
        val kind = when (code) {
            401 -> ErrorKind.AUTH_FAILED
            403 -> ErrorKind.ACCESS_DENIED
            404, 409 -> ErrorKind.NOT_FOUND
            405, 412 -> conflict
            301, 302, 307, 308 -> ErrorKind.SHARE_NOT_FOUND   // usually a wrong base path or http vs https
            else -> ErrorKind.UNKNOWN
        }
        throw SmbErrors.of(kind, "$what -> HTTP $code")
    }

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { throw SmbErrors.map(e) }
    }

    private data class DavItem(val href: String, val isDir: Boolean, val size: Long, val modified: Long)

    private fun propfind(path: String, depth: Int): List<DavItem> {
        val r = http.newCall(
            req(url(path, dir = depth == 1)).method("PROPFIND", PROPS.toRequestBody(XML)).header("Depth", depth.toString()).build()
        ).execute()
        check(r, "PROPFIND /$path").use { ok -> return parse(ok.body?.byteStream() ?: return emptyList()) }
    }

    private fun parse(xml: InputStream): List<DavItem> {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = f.newDocumentBuilder().parse(xml)
        val responses = doc.getElementsByTagNameNS("DAV:", "response")
        return (0 until responses.length).mapNotNull { i ->
            val e = responses.item(i) as Element
            val href = e.text("href") ?: return@mapNotNull null
            val isDir = e.getElementsByTagNameNS("DAV:", "collection").length > 0
            DavItem(href, isDir, e.text("getcontentlength")?.toLongOrNull() ?: 0, rfc1123(e.text("getlastmodified")))
        }
    }

    private fun Element.text(local: String): String? = getElementsByTagNameNS("DAV:", local).item(0)?.textContent?.trim()

    /** Decoded path of an href, without trailing slash ("/remote.php/dav/files/ana/Docs"). */
    private fun hrefPath(href: String): String = runCatching { URI(href).path }.getOrDefault(href).trimEnd('/')

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val self = url(dir).encodedPath.let { hrefPath(it) }
        propfind(dir, depth = 1).asSequence()
            .filter { hrefPath(it.href) != self }
            .mapNotNull { item ->
                val name = hrefPath(item.href).substringAfterLast('/')
                if (!Paths.isValidName(name)) null
                else RemoteEntry(name, Paths.join(dir, name), item.isDir, if (item.isDir) 0 else item.size, item.modified)
            }.toList()
    }

    override fun stat(path: String): RemoteEntry = io {
        val it = propfind(path, depth = 0).firstOrNull() ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, "stat $path")
        RemoteEntry(Paths.name(path), Paths.normalize(path), it.isDir, if (it.isDir) 0 else it.size, it.modified)
    }

    override fun exists(path: String): Boolean = io {
        try { propfind(path, depth = 0); true } catch (e: SmbError) { if (e.kind == ErrorKind.NOT_FOUND) false else throw e }
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        check(http.newCall(req(url(path)).get().build()).execute(), "GET /$path").use { r ->
            val body = r.body ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "empty body")
            val length = body.contentLength()
            var delivered = 0L
            val observedProgress: Progress = { done, total ->
                delivered = done
                progress?.invoke(done, total) ?: true
            }
            val input = object : FilterInputStream(body.byteStream()) {
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int = try {
                    super.read(bytes, offset, count)
                } catch (failure: ProtocolException) {
                    // A short fixed-length GET is a lost response, eligible for the existing single retry.
                    // Limit this to source reads: output/progress failures must not reconnect the server.
                    if (length < 0) throw failure
                    // No new bytes arrive at EOF: observe cancellation/policy before allowing a reconnect.
                    if (!observedProgress(delivered, length)) throw CancellationException("cancelado")
                    throw SmbErrors.of(ErrorKind.DISCONNECTED, "Truncated WebDAV response body", failure)
                }
            }
            input.use { Remote.copy(it, out, length, observedProgress) }
        }
    }

    /** Tags only remote sink failures, keeping a local source SocketException out of reconnect handling. */
    private class UploadSocketFailure(cause: SocketException) : IOException("WebDAV upload socket disconnected", cause)

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        // Checked first: a server that answers 412 before reading the body can leave the connection unusable.
        if (!overwrite && runCatching { propfind(path, depth = 0) }.isSuccess) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $path")
        var sent = 0L
        var bodyComplete = false
        var responseReceived = false
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                bodyComplete = false
                val output = object : FilterOutputStream(sink.outputStream()) {
                    private fun networkWrite(action: () -> Unit) {
                        try { action() } catch (failure: SocketException) { throw UploadSocketFailure(failure) }
                    }
                    override fun write(value: Int) = networkWrite { out.write(value) }
                    override fun write(bytes: ByteArray, offset: Int, length: Int) = networkWrite { out.write(bytes, offset, length) }
                    override fun flush() = networkWrite { out.flush() }
                }
                sent = Remote.copy(input, output, size) { done, total ->
                    sent = done
                    progress?.invoke(done, total) ?: true
                }
                bodyComplete = size < 0 || sent == size
            }
        }
        val b = req(url(path)).put(body)
        if (!overwrite) b.header("If-None-Match", "*")   // the server refuses (412) instead of overwriting
        try {
            val response = http.newCall(b.build()).execute()
            responseReceived = true
            check(response, "PUT /$path").close()
        } catch (failure: IOException) {
            val error = if (failure is UploadSocketFailure)
                SmbErrors.of(ErrorKind.DISCONNECTED, "WebDAV upload socket disconnected", failure)
            else SmbErrors.map(failure)
            // A cancelled/policy-revoked attempt must not start a new connection after a socket failure.
            if (error.kind == ErrorKind.DISCONNECTED && progress?.invoke(sent, size) == false)
                throw CancellationException("cancelado")
            // Only OkHttp's response-header EOF after a normally completed source is uncertain.
            // A source read failure (even after its last byte) never marks the body complete.
            if (error.kind == ErrorKind.UNKNOWN && bodyComplete && !responseReceived && failure.cause is EOFException)
                throw SmbError(error.kind, L.t(
                    "No se recibió confirmación de esta subida. Comprueba el destino antes de volver a enviar el archivo.",
                    "No confirmation was received for this upload. Check the destination before sending the file again.",
                ), error.technical, error.cause)
            throw error
        }
        sent
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        check(http.newCall(req(url(path, dir = true)).method("MKCOL", null).build()).execute(), "MKCOL /$path").close()
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        val isDir = runCatching { propfind(from, depth = 0).firstOrNull()?.isDir }.getOrNull() ?: false
        check(
            http.newCall(
                req(url(from, isDir)).method("MOVE", null)
                    .header("Destination", url(target, isDir).toString()).header("Overwrite", "F").build()
            ).execute(), "MOVE /$from",
        ).close()
        target
    }

    override fun delete(entry: RemoteEntry) = io {
        check(http.newCall(req(url(entry.path, entry.isDirectory)).delete().build()).execute(), "DELETE /${entry.path}").close()
    }

    override fun close() {
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
    }
}
