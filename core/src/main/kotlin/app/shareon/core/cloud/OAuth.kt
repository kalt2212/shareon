package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.Protocol
import app.shareon.core.SmbErrors
import app.shareon.core.TokenStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** An OAuth app registered with a provider (by the developer, or by a company through the MDM). */
data class OAuthApp(val clientId: String, val clientSecret: String? = null)

/** Fixed per-provider OAuth endpoints and scopes. Google Drive is handled by the platform (Play services) instead. */
data class OAuthProvider(
    val protocol: Protocol,
    val authorizeUrl: String,
    val tokenUrl: String,
    val scopes: String,
    val usesPkce: Boolean,
    val extraAuthParams: Map<String, String> = emptyMap(),
) {
    companion object {
        /** RFC 8252 loopback redirect: registered as-is in each provider's console. */
        const val REDIRECT_PORT = 53682
        const val REDIRECT_URI = "http://localhost:$REDIRECT_PORT/"

        val DROPBOX = OAuthProvider(
            Protocol.DROPBOX, "https://www.dropbox.com/oauth2/authorize", "https://api.dropboxapi.com/oauth2/token",
            "files.metadata.read files.content.read files.content.write account_info.read", usesPkce = true,
            extraAuthParams = mapOf("token_access_type" to "offline"),
        )
        val ONEDRIVE = OAuthProvider(
            Protocol.ONEDRIVE, "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
            "https://login.microsoftonline.com/common/oauth2/v2.0/token", "Files.ReadWrite offline_access User.Read", usesPkce = true,
            extraAuthParams = mapOf("prompt" to "select_account"),
        )
        /** This Box flow uses a client secret; a supported public-client PKCE registration is not verified here. */
        val BOX = OAuthProvider(
            Protocol.BOX, "https://account.box.com/api/oauth2/authorize", "https://api.box.com/oauth2/token",
            "root_readwrite", usesPkce = false,
        )

        fun of(p: Protocol): OAuthProvider? = when (p) {
            Protocol.DROPBOX -> DROPBOX
            Protocol.ONEDRIVE -> ONEDRIVE
            Protocol.BOX -> BOX
            else -> null
        }
    }
}

/** One browser sign-in in progress: what to open, and what to check when the redirect comes back. */
class OAuthRequest internal constructor(
    val url: String, val state: String, val verifier: String?, val redirectUri: String,
    private val provider: OAuthProvider, private val app: OAuthApp,
) {
    private var claimed = false
    private var cancelled = false

    @Synchronized internal fun claim(p: OAuthProvider, configured: OAuthApp, returnedState: String?) {
        if (returnedState != state) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth state mismatch")
        if (p != provider || configured != app) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth attempt configuration changed")
        if (claimed || cancelled) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth attempt no longer active")
        claimed = true
    }
    @Synchronized fun cancel() { cancelled = true }
    @Synchronized internal fun persist(store: TokenStore, value: String?) {
        if (cancelled) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth attempt cancelled")
        store.put(value)
    }
}

object OAuthFlow {
    private val random = SecureRandom()
    private fun token(bytes: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

    fun start(p: OAuthProvider, app: OAuthApp, redirectUri: String = OAuthProvider.REDIRECT_URI): OAuthRequest {
        val redirect = redirectUri.toHttpUrl()
        require(redirect.scheme == "http" && redirect.host in setOf("localhost", "127.0.0.1", "::1") &&
            redirect.username.isEmpty() && redirect.password.isEmpty() && redirect.encodedPath == "/" &&
            redirect.query == null && redirect.fragment == null) { "OAuth redirect must be the loopback callback" }
        require(app.clientId.isNotBlank()) { "OAuth client configuration required" }
        val state = token(16)
        val verifier = if (p.usesPkce) token(48) else null
        val authorize = p.authorizeUrl.toHttpUrl()
        require(authorize.isHttps) { "OAuth authorization requires HTTPS" }
        val u = authorize.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", app.clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("state", state)
        if (p.scopes.isNotEmpty() && p.protocol != Protocol.BOX) u.addQueryParameter("scope", p.scopes)
        verifier?.let {
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
            u.addQueryParameter("code_challenge", challenge).addQueryParameter("code_challenge_method", "S256")
        }
        p.extraAuthParams.forEach { (k, v) -> u.addQueryParameter(k, v) }
        return OAuthRequest(u.build().toString(), state, verifier, redirectUri,
            p.copy(extraAuthParams = p.extraAuthParams.toMap()), app.copy())
    }

    /** Exchanges the code from the redirect for tokens and saves them. */
    fun finish(p: OAuthProvider, app: OAuthApp, req: OAuthRequest, code: String, state: String?, store: TokenStore, http: OkHttpClient = OkHttpClient()) {
        if (code.isBlank()) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth code missing")
        req.claim(p, app, state)
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code").add("code", code)
            .add("redirect_uri", req.redirectUri).add("client_id", app.clientId)
        req.verifier?.let { form.add("code_verifier", it) }
        app.clientSecret?.takeIf { it.isNotEmpty() }?.let { form.add("client_secret", it) }
        val guarded = object : TokenStore {
            override fun get() = store.get()
            override fun put(value: String?) = req.persist(store, value)
        }
        OAuthTokens.save(guarded, OAuthTokens.post(http, p.tokenUrl, form.build()), previousRefresh = null)
    }
}

/**
 * Access tokens for one connection. [OAuthTokens] refreshes them with the stored refresh token;
 * the Android app provides another implementation for Google (Play services).
 */
interface AccessTokens {
    /** A valid access token (refreshing it when needed). Throws [app.shareon.core.SmbError] NEEDS_SIGN_IN. */
    fun get(): String
    /** The server refused the token: the next [get] must obtain a new one. */
    fun invalidate()
}

class OAuthTokens(
    private val store: TokenStore,
    private val provider: OAuthProvider,
    private val app: OAuthApp,
    private val http: OkHttpClient = OkHttpClient(),
    private val now: () -> Long = System::currentTimeMillis,
) : AccessTokens {

    @Synchronized
    override fun get(): String {
        val t = read(store.get()) ?: throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "no tokens")
        if (t.access != null && (t.expiresAt == 0L || t.expiresAt - 60_000 > now())) return t.access
        val refresh = t.refresh ?: throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "expired, no refresh token")
        val form = FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh).add("client_id", app.clientId)
        app.clientSecret?.takeIf { it.isNotEmpty() }?.let { form.add("client_secret", it) }
        if (provider.protocol == Protocol.ONEDRIVE) form.add("scope", provider.scopes)
        val json = try { post(http, provider.tokenUrl, form.build()) } catch (e: app.shareon.core.SmbError) {
            // invalid_grant: revoked or expired refresh token -> sign in again.
            if (e.kind == ErrorKind.AUTH_FAILED) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, e.technical, e) else throw e
        }
        return save(store, json, previousRefresh = refresh, now = now)
    }

    @Synchronized
    override fun invalidate() {
        val t = read(store.get()) ?: return
        store.put(encode(Tok(null, t.refresh, 0)))
    }

    internal data class Tok(val access: String?, val refresh: String?, val expiresAt: Long)

    companion object {
        internal fun read(s: String?): Tok? = runCatching {
            val o = Json.parseToJsonElement(s!!).jsonObject
            Tok(o["access_token"]?.jsonPrimitive?.contentOrNull, o["refresh_token"]?.jsonPrimitive?.contentOrNull,
                o["expires_at"]?.jsonPrimitive?.longOrNull ?: 0)
        }.getOrNull()

        private fun encode(t: Tok) = JsonObject(buildMap {
            t.access?.let { put("access_token", JsonPrimitive(it)) }
            t.refresh?.let { put("refresh_token", JsonPrimitive(it)) }
            put("expires_at", JsonPrimitive(t.expiresAt))
        }).toString()

        /** Stores a token response; providers that rotate refresh tokens (Box, Microsoft) send a new one. @return the access token. */
        internal fun save(store: TokenStore, json: JsonObject, previousRefresh: String?, now: () -> Long = System::currentTimeMillis): String {
            fun invalid(): Nothing = throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "Invalid token response")
            fun token(name: String, required: Boolean): String? {
                val value = json[name]
                if (value == null || value == JsonNull) { if (required) invalid(); return null }
                val primitive = value as? JsonPrimitive ?: invalid()
                val text = primitive.contentOrNull
                if (!primitive.isString || text.isNullOrBlank() || text.any { it.isISOControl() } ||
                    (name == "access_token" && text.any { it.isWhitespace() })) invalid()
                return text
            }
            val access = token("access_token", true)!!
            json["token_type"]?.let {
                val type = it as? JsonPrimitive ?: invalid()
                if (!type.isString || !type.content.equals("Bearer", true)) invalid()
            }
            val expiresAt = json["expires_in"]?.let {
                val seconds = (it as? JsonPrimitive)?.longOrNull ?: invalid()
                if (seconds < 0) invalid()
                try { Math.addExact(now(), Math.multiplyExact(seconds, 1000L)) } catch (_: ArithmeticException) { invalid() }
            } ?: 0L // Unknown lifetime remains supported; an explicit zero is already expired.
            val refresh = token("refresh_token", false) ?: previousRefresh
            store.put(encode(Tok(access, refresh, expiresAt)))
            return access
        }

        internal fun post(http: OkHttpClient, url: String, body: FormBody): JsonObject {
            val endpoint = url.toHttpUrl()
            if (!endpoint.isHttps) throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "OAuth requires HTTPS")
            // A token form must never be forwarded to a redirect target, including 307/308.
            val transport = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
            try { transport.newCall(Request.Builder().url(endpoint).post(body).build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val err = runCatching { Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    val safeErrors = setOf("invalid_grant", "invalid_client", "unauthorized_client", "invalid_request", "unsupported_grant_type", "invalid_scope", "temporarily_unavailable", "server_error")
                    val safe = err?.takeIf { it in safeErrors }
                    val kind = if (r.code in 400..401 && safe in setOf("invalid_grant", "invalid_client", "unauthorized_client")) ErrorKind.AUTH_FAILED else ErrorKind.UNKNOWN
                    throw SmbErrors.of(kind, "token endpoint HTTP ${r.code}" + (safe?.let { " $it" } ?: ""))
                }
                return try { Json.parseToJsonElement(text).jsonObject } catch (_: Exception) {
                    // Parser exceptions can contain token-response excerpts: do not retain them as causes.
                    throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "Invalid token response")
                }
            } } catch (e: java.io.IOException) {
                val kind = if (e is javax.net.ssl.SSLHandshakeException || e is javax.net.ssl.SSLPeerUnverifiedException)
                    ErrorKind.CERTIFICATE else ErrorKind.DISCONNECTED
                throw SmbErrors.of(kind, "Token endpoint transport failed")
            }
        }
    }
}
