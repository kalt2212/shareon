package app.shareon.core

import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * HTTP Basic and Digest (RFC 7616: MD5, SHA-256 and their -sess variants, qop=auth) for WebDAV.
 *
 * The first 401 tells which scheme the server wants; from then on every request is signed up front, so
 * streamed uploads (which OkHttp cannot replay) go out already authenticated. A stale Digest nonce is
 * refreshed transparently for replayable requests.
 *
 * When the server offers several Digest challenges, a compatible SHA-256 one wins over MD5. MD5 still works, but
 * [md5Only] is raised so Diagnostics can warn the admin (no credentials, URL or user name).
 */
class HttpAuth(private val user: String, private val password: String) : Interceptor, Authenticator {

    private sealed interface Scheme
    private data object Basic : Scheme
    /** One challenge: its client nonce is fixed (RFC 7616 §3.4.2, the -sess A1), nc counts the requests. */
    private class Digest(val params: Map<String, String>, val cnonce: String) : Scheme {
        var nc = 0
    }

    @Volatile private var scheme: Scheme? = null
    private val random = SecureRandom()

    /** True while requests are signed with Digest MD5 (the chosen challenge, not a claim about the server's offer). */
    @Volatile var md5Only: Boolean = false
        private set

    override fun intercept(chain: Interceptor.Chain): Response {
        val r = chain.request()
        if (r.header("Authorization") != null) return chain.proceed(r)
        val h = synchronized(this) { header(r) }
        return chain.proceed(if (h == null) r else r.newBuilder().header("Authorization", h).build())
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        // OkHttp splits every challenge, also several in one WWW-Authenticate field (RFC 9110 §11.6.1).
        val challenges = response.challenges()
        val fields = response.headers("WWW-Authenticate")
        val digests = challenges.filter { it.scheme.equals("Digest", ignoreCase = true) }.map { it.authParams.toParams() }
        val previous = response.request.header("Authorization")
        // A Digest request refused for a stale nonce: refresh the same context (realm and algorithm) first.
        val current = scheme as? Digest
        val refresh = if (current == null || previous?.trim()?.startsWith("Digest", ignoreCase = true) != true) emptyList() else digests.filter {
            it["stale"].equals("true", ignoreCase = true) && it["realm"] == current.params["realm"] &&
                (it["algorithm"] ?: "MD5").equals(current.params["algorithm"] ?: "MD5", ignoreCase = true)
        }
        val digest = strongestDigest(refresh) ?: strongestDigest(digests)
        synchronized(this) {
            val next: Scheme = when {
                digest != null -> Digest(digest, cnonce())
                // A Digest offer this client cannot answer never downgrades to Basic (password in clear encoding).
                // As before this parser, any field starting with "Digest" also vetoes Basic, and Basic is used only
                // when a WWW-Authenticate field starts with it, never when found later in a field.
                digests.isNotEmpty() || fields.any { it.trim().startsWith("Digest", ignoreCase = true) } -> return null
                fields.any { it.trim().startsWith("Basic", ignoreCase = true) } -> Basic
                else -> return null
            }
            // Signed request refused (and not just for a stale nonce): wrong credentials, the 401 reaches the caller.
            // Only a stale challenge of the current context counts as a refresh (see `refresh` above).
            val stale = digest != null && digest in refresh
            if (previous != null && (!stale || responseCount(response) > 2)) return null
            scheme = next
            md5Only = next is Digest && hashOf(next.params) == "MD5"
            val h = header(response.request) ?: return null
            return response.request.newBuilder().header("Authorization", h).build()
        }
    }

    private fun responseCount(r: Response): Int {
        var n = 1; var p = r.priorResponse
        while (p != null) { n++; p = p.priorResponse }
        return n
    }

    private fun header(r: Request): String? = when (val s = scheme) {
        null -> null
        Basic -> okhttp3.Credentials.basic(user, password, Charsets.UTF_8)
        is Digest -> digest(s, r.method, r.url.encodedPath + (r.url.encodedQuery?.let { "?$it" } ?: ""))
    }

    private fun digest(d: Digest, method: String, uri: String): String {
        val p = d.params
        val realm = p["realm"].orEmpty()
        val nonce = p["nonce"].orEmpty()
        val algorithm = p["algorithm"] ?: "MD5"
        val sess = algorithm.endsWith("-sess", ignoreCase = true)
        val hashName = checkNotNull(hashOf(p)) { "unsupported Digest algorithm" }   // strongestDigest() filtered these out
        fun h(s: String) = MessageDigest.getInstance(hashName).digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it.equals("auth", ignoreCase = true) }
        val cnonce = d.cnonce
        val nc = "%08x".format(++d.nc)
        var ha1 = h("$user:$realm:$password")
        if (sess) ha1 = h("$ha1:$nonce:$cnonce")
        val ha2 = h("$method:$uri")
        val response = if (qop != null) h("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else h("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"").append(quote(user)).append("\", realm=\"").append(quote(realm))
            append("\", nonce=\"").append(quote(nonce)).append("\", uri=\"").append(quote(uri))
            append("\", algorithm=").append(algorithm).append(", response=\"").append(response).append('"')
            p["opaque"]?.let { append(", opaque=\"").append(quote(it)).append('"') }
            if (qop != null) append(", qop=").append(qop).append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"')
        }
    }

    private fun cnonce() = ByteArray(12).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun quote(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        /**
         * The Digest challenge to answer, from each challenge's parameters: SHA-256 (or SHA-256-sess) whenever offered,
         * MD5 only as a last resort. Challenges this client cannot answer correctly are skipped instead of signed
         * wrongly: unsupported algorithms (e.g. SHA-512-256), a qop list without "auth" (e.g. only auth-int) and a
         * -sess algorithm without qop (the server could not receive the cnonce its HA1 needs), and a challenge without
         * the realm or nonce it requires.
         */
        internal fun strongestDigest(challenges: List<Map<String, String>>): Map<String, String>? =
            challenges
                .filter { hashOf(it) != null && !it["nonce"].isNullOrEmpty() && it["realm"] != null }
                .filter { c ->
                    val qop = c["qop"]
                    if (qop == null) !(c["algorithm"] ?: "").endsWith("-sess", ignoreCase = true)
                    else qop.split(',').any { it.trim().equals("auth", ignoreCase = true) }
                }
                .minByOrNull { if (hashOf(it) == "SHA-256") 0 else 1 }

        /** OkHttp's challenge parameters with lower-case names; the realm is kept and the token68 form ignored. */
        private fun Map<String?, String>.toParams(): Map<String, String> =
            entries.mapNotNull { (k, v) -> k?.let { it.lowercase() to v } }.toMap()

        /** JCA hash for a challenge's algorithm (absent = MD5, RFC 7616 §3.3), or null when unsupported. */
        private fun hashOf(params: Map<String, String>): String? = when ((params["algorithm"] ?: "MD5").uppercase()) {
            "SHA-256", "SHA-256-SESS" -> "SHA-256"
            "MD5", "MD5-SESS" -> "MD5"
            else -> null
        }

        /** key="quoted, value", key=token, ... */
        fun parseParams(s: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            val re = Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^,\s]*))""")
            re.findAll(s).forEach { m ->
                out[m.groupValues[1].lowercase()] = if (m.groups[2] != null) m.groupValues[2].replace(Regex("""\\(.)"""), "$1") else m.groupValues[3]
            }
            return out
        }
    }
}
