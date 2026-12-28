package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.SmbError
import app.shareon.core.SmbErrors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Authorised HTTP for the cloud providers: adds the bearer token, retries once with a fresh token after a 401
 * (replayable requests only) and turns HTTP failures into [SmbError] through [classify].
 */
class CloudHttp(
    private val tokens: AccessTokens,
    private val classify: (code: Int, body: String) -> ErrorKind,
    timeoutSeconds: Long = 30,
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds * 2, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds * 2, TimeUnit.SECONDS)
        .build()

    private fun withAuth(r: Request): Request {
        requireHttps(r)
        return r.newBuilder().header("Authorization", "Bearer ${tokens.get()}").build()
    }

    private fun requireHttps(request: Request) {
        if (!request.url.isHttps) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "Cloud requires HTTPS")
    }

    /** Executes [r] with the token; the caller closes the response. */
    fun exec(r: Request, what: String, replayable: Boolean = r.body?.isOneShot() != true): Response {
        var resp = client.newCall(withAuth(r)).execute()
        if (resp.code == 401 && replayable) {
            resp.close(); tokens.invalidate()
            resp = client.newCall(withAuth(r)).execute()
        }
        return check(resp, what)
    }

    // Only unsigned requests may follow further storage redirects, always within HTTPS.
    private val storage by lazy { client.newBuilder().followRedirects(true).build() }

    /**
     * For downloads answered with a redirect to a pre-signed URL: the token is sent only to the API, never to
     * the storage host the redirect points to (even if it happens to be the same host).
     */
    fun execRedirectPlain(r: Request, what: String): Response {
        var resp = client.newCall(withAuth(r)).execute()
        if (resp.code == 401) { resp.close(); tokens.invalidate(); resp = client.newCall(withAuth(r)).execute() }
        if (resp.code in 300..399) {
            val loc = resp.header("Location"); resp.close()
            val target = loc?.let { r.url.resolve(it) }
                ?: throw SmbErrors.of(ErrorKind.UNKNOWN, "Invalid cloud redirect")
            return execPlain(Request.Builder().url(target).get().build(), what)
        }
        return check(resp, what)
    }

    /** Executes without the token (pre-signed upload URLs). */
    fun execPlain(r: Request, what: String): Response {
        requireHttps(r)
        return check(storage.newCall(r).execute(), what)
    }

    fun check(resp: Response, what: String): Response {
        if (resp.isSuccessful) return resp
        val code = resp.code
        if (code in 300..399) {
            resp.close()
            throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "Cloud redirect rejected")
        }
        val body = runCatching { resp.body?.string() }.getOrNull().orEmpty().take(2000)
        resp.close()
        val kind = if (code == 401) ErrorKind.NEEDS_SIGN_IN else classify(code, body)
        // Provider bodies can echo credentials or arbitrary private server data.
        // Use the body only for classification, never for display/audit detail.
        throw SmbErrors.of(kind, "$what -> HTTP $code")
    }

    fun json(r: Request, what: String): JsonObject = exec(r, what).use { parse(it) }

    fun close() {
        runCatching { client.connectionPool.evictAll() }
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    companion object {
        fun parse(r: Response): JsonObject = Json.parseToJsonElement(r.body?.string().orEmpty().ifEmpty { "{}" }).jsonObject
        fun parse(s: String): JsonElement = Json.parseToJsonElement(s)

        /** Common HTTP meaning for REST storage APIs. */
        fun defaultKind(code: Int): ErrorKind = when (code) {
            403 -> ErrorKind.ACCESS_DENIED
            404 -> ErrorKind.NOT_FOUND
            409, 412 -> ErrorKind.ALREADY_EXISTS
            else -> ErrorKind.UNKNOWN
        }
    }
}
