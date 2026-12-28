package app.shareon.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Amazon S3 and S3-compatible storage (MinIO, Wasabi, Backblaze B2, Cloudflare R2, Ceph...), signed with AWS
 * Signature V4. Mapping: host = endpoint, username = access key id, password = secret key, [SmbConnection.domain] =
 * region (guessed from s3.REGION.amazonaws.com, else us-east-1), [SmbConnection.share] = bucket (empty = the
 * root lists the buckets), [SmbConnection.encrypt] = HTTPS. Folders are key prefixes; "Nueva carpeta" writes
 * the usual zero-byte "name/" marker.
 */
class S3Session private constructor(
    override val conn: SmbConnection,
    private val http: OkHttpClient,
    private val accessKey: String,
    private val secretKey: String,
    private val region: String,
) : RemoteSession {

    override val protocolInfo: String get() = "S3 · ${if (conn.encrypt) "HTTPS" else L.t("HTTP (sin cifrar)", "HTTP (not encrypted)")} · " + L.t("región", "region") + " $region"
    override val isEncrypted: Boolean get() = conn.encrypt
    override val isConnected: Boolean get() = true

    companion object {
        private const val MULTIPART_THRESHOLD = 64L * 1024 * 1024
        private const val PART_SIZE = 16 * 1024 * 1024
        private val AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val ISO = DateTimeFormatter.ISO_INSTANT

        fun open(conn: SmbConnection, password: String?, timeoutSeconds: Long = 20, profileTrust: ProfileTrust? = null): S3Session {
            if (conn.username.isEmpty()) throw SmbErrors.of(ErrorKind.AUTH_FAILED, "S3 needs an access key id")
            if (password.isNullOrEmpty()) throw SmbErrors.of(ErrorKind.NO_PASSWORD, "no secret key for ${conn.id}")
            val region = conn.domain.ifBlank { regionOf(conn.host) }
            val http = OkHttpClient.Builder()
                .useProfileTrust(profileTrust, conn)
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds * 3, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds * 3, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
            val s = S3Session(conn, http, conn.username, password, region)
            try {
                // Checks endpoint, keys and bucket in one cheap request.
                if (conn.share.isEmpty()) s.listBuckets() else s.listPage(Paths.normalize(conn.share), "", null, 1)
            } catch (e: Exception) {
                s.close(); throw if (e is SmbError) e else SmbErrors.map(e)
            }
            return s
        }

        fun regionOf(host: String): String =
            Regex("""(?:^|\.)s3[.-]([a-z0-9-]+)\.amazonaws\.com$""").find(host.lowercase())?.groupValues?.get(1)
                ?.takeIf { it != "external-1" } ?: "us-east-1"

        /** RFC 3986 encoding as AWS wants it ('/' kept only in paths). */
        fun awsEncode(s: String, keepSlash: Boolean): String = buildString {
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt().toChar()
                when {
                    c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~' -> append(c)
                    c == '/' && keepSlash -> append(c)
                    else -> append('%').append("%02X".format(b.toInt() and 0xff))
                }
            }
        }

        private fun hex(b: ByteArray) = SigV4.hex(b)
        private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private val EMPTY_SHA = hex(sha256(ByteArray(0)))
    }

    // ---- addressing -------------------------------------------------------------------------

    /** (bucket, key) for a path relative to the connection root (the bucket, or the account when no bucket is set). */
    private fun locate(path: String): Pair<String, String> {
        val n = Paths.normalize(path)
        return if (conn.share.isNotEmpty()) Paths.normalize(conn.share) to n else n.substringBefore('/') to n.substringAfter('/', "")
    }

    private val scheme get() = if (conn.encrypt) "https" else "http"
    private val defaultPort get() = if (conn.encrypt) 443 else 80
    private val hostPort get() = if (conn.port == defaultPort || conn.port <= 0) conn.host else "${conn.host}:${conn.port}"

    /** Path-style addressing works with every S3-compatible server and with AWS. */
    private fun canonicalPath(bucket: String, key: String): String =
        if (bucket.isEmpty()) "/" else "/" + awsEncode(bucket, false) + "/" + awsEncode(key, true)

    private fun request(
        method: String, bucket: String, key: String, query: Map<String, String> = emptyMap(),
        body: RequestBody? = null, payloadHash: String = EMPTY_SHA, extra: Map<String, String> = emptyMap(),
    ): Request {
        val path = canonicalPath(bucket, key)
        val q = query.entries.sortedBy { it.key }.joinToString("&") { awsEncode(it.key, false) + "=" + awsEncode(it.value, false) }
        val amzDate = AMZ_DATE.format(Instant.now())
        val headers = sortedMapOf("host" to hostPort, "x-amz-content-sha256" to payloadHash, "x-amz-date" to amzDate)
            .apply { extra.forEach { (k, v) -> put(k.lowercase(), v.trim()) } }
        val auth = SigV4.authorization(method, path, q, headers, payloadHash, accessKey, secretKey, region, amzDate)
        val b = Request.Builder().url("$scheme://$hostPort$path" + if (q.isEmpty()) "" else "?$q")
            .header("Authorization", auth)
        headers.forEach { (k, v) -> if (k != "host") b.header(k, v) }
        return b.method(method, body ?: if (method == "PUT" || method == "POST") ByteArray(0).toRequestBody() else null).build()
    }

    private fun exec(r: Request, what: String, notFound: ErrorKind = ErrorKind.NOT_FOUND): Response =
        check(http.newCall(r).execute(), what, notFound)

    private fun check(resp: Response, what: String, notFound: ErrorKind = ErrorKind.NOT_FOUND): Response {
        if (resp.isSuccessful) return resp
        val code = resp.code
        val err = runCatching { resp.body?.string() }.getOrNull().orEmpty()
        resp.close()
        val s3code = Regex("<Code>([^<]+)</Code>").find(err)?.groupValues?.get(1).orEmpty()
        val expected = resp.header("x-amz-bucket-region")?.takeIf { it.isNotBlank() }
            ?: Regex("<Region>([^<]+)</Region>").find(err)?.groupValues?.get(1)
        if (isRegionMismatch(code, s3code, expected?.trim())) {
            val name = SmbErrors.s3Region(expected)
            throw SmbError(ErrorKind.S3_REGION_MISMATCH, SmbErrors.s3RegionMessage(name), "$what -> HTTP $code $s3code", s3Region = name)
        }
        val kind = when {
            s3code in setOf("InvalidAccessKeyId", "SignatureDoesNotMatch", "AuthorizationHeaderMalformed", "InvalidToken", "ExpiredToken") -> ErrorKind.AUTH_FAILED
            s3code == "NoSuchBucket" -> ErrorKind.SHARE_NOT_FOUND
            s3code == "AccessDenied" || code == 403 -> ErrorKind.ACCESS_DENIED
            code == 404 -> notFound
            code == 301 || code == 307 -> ErrorKind.SHARE_NOT_FOUND   // a redirect that is not about regions
            else -> ErrorKind.UNKNOWN
        }
        throw SmbErrors.of(kind, "$what -> HTTP $code $s3code")
    }

    /**
     * Only with evidence from S3 itself: a proxy can also redirect, and other malformed headers are credential problems.
     * The app reports it and stops: it never changes region nor sends signed requests to another server.
     */
    private fun isRegionMismatch(code: Int, s3code: String, expected: String?): Boolean = when {
        code == 301 || code == 307 -> expected != null || s3code in setOf("PermanentRedirect", "TemporaryRedirect", "Redirect")
        s3code == "AuthorizationHeaderMalformed" -> expected != null && expected != region
        // The answer to a HEAD has no body, so no error code either.
        code == 400 && s3code.isEmpty() -> expected != null && expected != region
        else -> false
    }

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { throw SmbErrors.map(e) }
    }

    // ---- XML --------------------------------------------------------------------------------

    private fun xml(r: Response): Element = r.use {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false; isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        f.newDocumentBuilder().parse(it.body!!.byteStream()).documentElement
    }

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    private fun Element.text(tag: String): String? = children(tag).firstOrNull()?.textContent

    private fun time(s: String?): Long = runCatching { Instant.from(ISO.parse(s!!.trim())).toEpochMilli() }
        .recoverCatching { java.time.OffsetDateTime.parse(s!!.trim()).toInstant().toEpochMilli() }.getOrDefault(0)

    private fun listBuckets(): List<RemoteEntry> {
        val root = xml(exec(request("GET", "", ""), "ListBuckets"))
        return root.children("Buckets").flatMap { it.children("Bucket") }.mapNotNull { b ->
            val name = b.text("Name") ?: return@mapNotNull null
            RemoteEntry(name, name, true, 0, time(b.text("CreationDate")))
        }
    }

    private data class Page(val dirs: List<String>, val files: List<Triple<String, Long, Long>>, val next: String?)

    private fun listPage(bucket: String, prefix: String, token: String?, max: Int = 1000, delimiter: Boolean = true): Page {
        val q = mutableMapOf("list-type" to "2", "prefix" to prefix, "max-keys" to max.toString())
        if (delimiter) q["delimiter"] = "/"
        token?.let { q["continuation-token"] = it }
        val root = xml(exec(request("GET", bucket, "", q), "List $bucket/$prefix", ErrorKind.SHARE_NOT_FOUND))
        val dirs = root.children("CommonPrefixes").mapNotNull { it.text("Prefix") }
        val files = root.children("Contents").mapNotNull { c ->
            Triple(c.text("Key") ?: return@mapNotNull null, c.text("Size")?.toLongOrNull() ?: 0, time(c.text("LastModified")))
        }
        val next = if (root.text("IsTruncated") == "true") root.text("NextContinuationToken") else null
        return Page(dirs, files, next)
    }

    private fun allKeys(bucket: String, prefix: String): List<Triple<String, Long, Long>> {
        val out = mutableListOf<Triple<String, Long, Long>>()
        var token: String? = null
        do { val p = listPage(bucket, prefix, token, delimiter = false); out += p.files; token = p.next } while (token != null)
        return out
    }

    // ---- RemoteSession ---------------------------------------------------------------------

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        val (bucket, key) = locate(dir)
        if (bucket.isEmpty()) return@io listBuckets()
        val prefix = if (key.isEmpty()) "" else "$key/"
        val out = mutableListOf<RemoteEntry>()
        var token: String? = null
        do {
            val p = listPage(bucket, prefix, token)
            p.dirs.forEach { d ->
                val name = d.removePrefix(prefix).trimEnd('/')
                if (Paths.isValidName(name)) out += RemoteEntry(name, Paths.join(dir, name), true, 0, 0)
            }
            p.files.forEach { (k, size, t) ->
                val name = k.removePrefix(prefix)
                if (name.isNotEmpty() && Paths.isValidName(name)) out += RemoteEntry(name, Paths.join(dir, name), false, size, t)
            }
            token = p.next
        } while (token != null)
        // An empty listing of a folder that has no marker means the folder does not exist.
        if (out.isEmpty() && key.isNotEmpty() && !folderExists(bucket, key)) throw SmbErrors.of(ErrorKind.NOT_FOUND, "no prefix $key")
        out
    }

    private fun folderExists(bucket: String, key: String): Boolean = listPage(bucket, "$key/", null, 1, delimiter = false).files.isNotEmpty()

    /** The open HEAD response, or null when the object does not exist. */
    private fun head(bucket: String, key: String): Response? {
        val r = http.newCall(request("HEAD", bucket, key)).execute()
        if (r.code == 404) { r.close(); return null }
        return check(r, "HEAD $key")
    }

    override fun stat(path: String): RemoteEntry = io {
        val (bucket, key) = locate(path)
        if (key.isEmpty()) return@io RemoteEntry(Paths.name(path), Paths.normalize(path), true, 0, 0)
        head(bucket, key)?.use { r ->
            return@io RemoteEntry(Paths.name(path), Paths.normalize(path), false, r.header("Content-Length")?.toLongOrNull() ?: 0,
                r.headers.getDate("Last-Modified")?.time ?: 0)
        }
        if (folderExists(bucket, key)) RemoteEntry(Paths.name(path), Paths.normalize(path), true, 0, 0)
        else throw SmbErrors.of(ErrorKind.NOT_FOUND, "stat $key")
    }

    override fun exists(path: String): Boolean = io {
        val (bucket, key) = locate(path)
        key.isEmpty() || head(bucket, key)?.close() != null || folderExists(bucket, key)
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        val (bucket, key) = locate(path)
        exec(request("GET", bucket, key), "GET $key").use { r ->
            val body = r.body ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "empty body")
            body.byteStream().use { Remote.copy(it, out, body.contentLength(), progress) }
        }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        val (bucket, key) = locate(path)
        if (bucket.isEmpty() || key.isEmpty()) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "no bucket")
        if (!overwrite && head(bucket, key)?.close() != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $key")
        if (size in 0..MULTIPART_THRESHOLD) putSingle(bucket, key, input, size, progress) else putMultipart(bucket, key, input, size, progress)
    }

    /** Streams the body without hashing it first (UNSIGNED-PAYLOAD); TLS protects it in transit. */
    private fun putSingle(bucket: String, key: String, input: InputStream, size: Long, progress: Progress?): Long {
        var sent = 0L
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sent = Remote.copy(input, sink.outputStream(), size, progress) }
        }
        exec(request("PUT", bucket, key, body = body, payloadHash = "UNSIGNED-PAYLOAD"), "PUT $key").close()
        return sent
    }

    private fun putMultipart(bucket: String, key: String, input: InputStream, size: Long, progress: Progress?): Long {
        val init = xml(exec(request("POST", bucket, key, mapOf("uploads" to "")), "CreateMultipartUpload $key"))
        val uploadId = init.text("UploadId") ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "no UploadId")
        val etags = mutableListOf<String>()
        var done = 0L
        try {
            val buf = ByteArray(PART_SIZE)
            while (true) {
                var n = 0
                while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                if (n == 0 && etags.isNotEmpty()) break
                val part = etags.size + 1
                val chunk = buf.copyOf(n)
                val r = exec(request("PUT", bucket, key, mapOf("partNumber" to part.toString(), "uploadId" to uploadId),
                    body = chunk.toRequestBody(), payloadHash = hex(sha256(chunk))), "UploadPart $part")
                etags += r.header("ETag") ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "no ETag")
                r.close()
                done += n
                if (progress != null && !progress(done, size)) throw CancellationException("cancelado")
                if (n < buf.size) break
            }
            val xmlBody = buildString {
                append("<CompleteMultipartUpload>")
                etags.forEachIndexed { i, e -> append("<Part><PartNumber>${i + 1}</PartNumber><ETag>").append(e.replace("&", "&amp;").replace("\"", "&quot;")).append("</ETag></Part>") }
                append("</CompleteMultipartUpload>")
            }.toByteArray(Charsets.UTF_8)
            exec(request("POST", bucket, key, mapOf("uploadId" to uploadId), xmlBody.toRequestBody("application/xml".toMediaType()), hex(sha256(xmlBody))),
                "CompleteMultipartUpload").close()
            return done
        } catch (e: Throwable) {
            runCatching { http.newCall(request("DELETE", bucket, key, mapOf("uploadId" to uploadId))).execute().close() }
            throw e
        }
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        val (bucket, key) = locate(path)
        if (key.isEmpty()) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "buckets are created in the provider console")
        if (head(bucket, key)?.close() != null || folderExists(bucket, key)) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $key")
        exec(request("PUT", bucket, "$key/"), "PUT $key/").close()
    }

    private fun copy(bucket: String, from: String, to: String) {
        val src = "/" + awsEncode(bucket, false) + "/" + awsEncode(from, true)
        exec(request("PUT", bucket, to, extra = mapOf("x-amz-copy-source" to src)), "Copy $from").close()
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        val (bucket, src) = locate(from)
        val (_, dst) = locate(target)
        if (src.isEmpty()) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "buckets cannot be renamed")
        if (head(bucket, dst)?.close() != null || folderExists(bucket, dst)) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $dst")
        if (head(bucket, src)?.close() != null) {
            copy(bucket, src, dst); exec(request("DELETE", bucket, src), "DELETE $src").close()
        } else {
            // A "folder" is every key under the prefix: copy them all, then remove the originals.
            val keys = allKeys(bucket, "$src/")
            if (keys.isEmpty()) throw SmbErrors.of(ErrorKind.NOT_FOUND, "no $src")
            keys.forEach { (k, _, _) -> copy(bucket, k, dst + "/" + k.removePrefix("$src/")) }
            keys.forEach { (k, _, _) -> exec(request("DELETE", bucket, k), "DELETE $k").close() }
        }
        target
    }

    override fun delete(entry: RemoteEntry) = io {
        val (bucket, key) = locate(entry.path)
        if (key.isEmpty()) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "buckets are deleted in the provider console")
        if (entry.isDirectory) allKeys(bucket, "$key/").forEach { (k, _, _) -> exec(request("DELETE", bucket, k), "DELETE $k").close() }
        else exec(request("DELETE", bucket, key), "DELETE $key").close()
    }

    override fun close() {
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
    }
}

/** AWS Signature Version 4 for S3 (pure function, checked against the AWS documentation examples). */
object SigV4 {
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hmac(key: ByteArray, data: String): ByteArray =
        javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256")) }
            .doFinal(data.toByteArray(Charsets.UTF_8))

    /**
     * @param path already URI-encoded canonical path; @param query canonical query string (sorted, encoded);
     * @param headers lower-case names -> trimmed values, every one of them is signed.
     */
    fun authorization(
        method: String, path: String, query: String, headers: Map<String, String>, payloadHash: String,
        accessKey: String, secretKey: String, region: String, amzDate: String, service: String = "s3",
    ): String {
        val sorted = headers.toSortedMap()
        val signed = sorted.keys.joinToString(";")
        val canonical = listOf(method, path, query, sorted.entries.joinToString("") { "${it.key}:${it.value}\n" }, signed, payloadHash).joinToString("\n")
        val date = amzDate.substring(0, 8)
        val scope = "$date/$region/$service/aws4_request"
        val toSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" + hex(sha256(canonical.toByteArray(Charsets.UTF_8)))
        val key = hmac(hmac(hmac(hmac("AWS4$secretKey".toByteArray(Charsets.UTF_8), date), region), service), "aws4_request")
        return "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$signed, Signature=${hex(hmac(key, toSign))}"
    }
}
