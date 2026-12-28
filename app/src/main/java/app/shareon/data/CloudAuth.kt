package app.shareon.data

import android.accounts.Account
import android.content.Context
import app.shareon.BuildConfig
import app.shareon.core.ErrorKind
import app.shareon.core.Policy
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import app.shareon.core.SmbErrors
import app.shareon.core.TokenStore
import app.shareon.core.cloud.AccessTokens
import app.shareon.core.cloud.OAuthApp
import app.shareon.core.cloud.OAuthProvider
import app.shareon.core.cloud.OAuthTokens
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** One connection's tokens, encrypted in the Keystore-backed [SecretStore]. */
class SecretTokenStore(private val secrets: SecretStore, private val id: String) : TokenStore {
    override fun get(): String? = secrets.get(key(id))
    override fun put(value: String?) { if (value == null) secrets.remove(key(id)) else secrets.put(key(id), value) }
    companion object { fun key(connId: String) = "$connId#oauth" }
}

/** Which cloud providers can be used here, and the tokens for each connection. */
class CloudAuth(
    private val context: Context, private val secrets: SecretStore, private val policy: () -> Policy,
    private val storeFactory: (String) -> TokenStore = { SecretTokenStore(secrets, it) },
) {

    /** The company's app (managed configuration) wins over the one built into Shareon. */
    fun oauthApp(p: Protocol): OAuthApp? = policy().oauthApps[p] ?: when (p) {
        Protocol.DROPBOX -> BuildConfig.DROPBOX_APP_KEY.takeIf { it.isNotBlank() }?.let { OAuthApp(it) }
        Protocol.ONEDRIVE -> BuildConfig.ONEDRIVE_CLIENT_ID.takeIf { it.isNotBlank() }?.let { OAuthApp(it) }
        Protocol.BOX -> BuildConfig.BOX_CLIENT_ID.takeIf { it.isNotBlank() }?.let { OAuthApp(it, BuildConfig.BOX_CLIENT_SECRET) }
        else -> null
    }

    fun isAvailable(p: Protocol): Boolean = when {
        !p.isCloud -> true
        // Needs the Android OAuth client registered in Google Cloud for this package and signing certificate.
        p == Protocol.GDRIVE -> BuildConfig.GDRIVE_ENABLED &&
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        else -> oauthApp(p) != null
    }

    fun store(connId: String): TokenStore = storeFactory(connId)
    /** Binds authorization/refresh writes to the captured app, profile, policy and credential lifetime.
     * The config monitor serializes this commit with reload; app generation checks protect retirement.
     * Existing editor drafts may differ from the saved profile, but that saved baseline must not change.
     */
    class AuthorizationContext(val app: OAuthApp?, val store: TokenStore)

    fun boundStore(c: SmbConnection, isActive: () -> Boolean = { true }) = authorization(c, isActive).store

    fun authorization(c: SmbConnection, isActive: () -> Boolean = { true }): AuthorizationContext {
        val owner = context.applicationContext as app.shareon.ShareonApp
        return synchronized(owner.config) {
            val configured = oauthApp(c.protocol)
            val saved = owner.connectionById(c.id)
            val epoch = owner.credentialGeneration(c.id)
            val delegate = store(c.id)
            fun <T> current(operation: () -> T): T = synchronized(owner.config) {
                owner.withCurrentCredential(c.id, epoch) {
                    if (!isActive() || oauthApp(c.protocol) != configured || owner.connectionById(c.id) != saved ||
                        owner.connectionRejection(c, requireCurrent = false) != null) {
                        throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth context no longer active")
                    }
                    operation()
                }
            }
            val guarded = object : TokenStore {
                override fun get(): String? = current { delegate.get() }
                override fun put(value: String?) { current { delegate.put(value) } }
            }
            AuthorizationContext(configured, guarded)
        }
    }
    fun isSignedIn(connId: String) = secrets.has(SecretTokenStore.key(connId))
    fun signOut(connId: String) = secrets.remove(SecretTokenStore.key(connId))

    fun tokensFor(c: SmbConnection): AccessTokens? = when {
        !c.protocol.isCloud -> null
        c.protocol == Protocol.GDRIVE -> GoogleTokens(context, boundStore(c), c.username)
        else -> {
            val captured = authorization(c)
            val app = captured.app ?: return null
            OAuthTokens(captured.store, OAuthProvider.of(c.protocol)!!, app)
        }
    }
}

/**
 * Google Drive access through Play services (Google's supported way for Android apps; no client secret in
 * the app). Tokens last about an hour; a new one is asked for silently, which only needs the user again if
 * they revoked access.
 */
class GoogleTokens(private val context: Context, private val store: TokenStore, private val email: String) : AccessTokens {
    companion object {
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive"
        private const val LIFETIME_MS = 50 * 60 * 1000L

        fun request(email: String?): AuthorizationRequest = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_SCOPE)))
            .apply { if (!email.isNullOrBlank()) setAccount(Account(email, "com.google")) }
            .build()

        fun save(store: TokenStore, token: String) =
            store.put(JSONObject().put("access_token", token).put("expires_at", System.currentTimeMillis() + LIFETIME_MS).toString())
    }

    @Synchronized
    override fun get(): String {
        val o = store.get()?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (o != null && o.optLong("expires_at") > System.currentTimeMillis() + 60_000) return o.getString("access_token")
        if (o == null) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "google: not signed in")
        val r: AuthorizationResult = try {
            Tasks.await(Identity.getAuthorizationClient(context).authorize(request(email)), 30, TimeUnit.SECONDS)
        } catch (e: Exception) { throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "google authorize: ${e.javaClass.simpleName}", e) }
        val token = r.accessToken
        if (r.hasResolution() || token == null) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "google: consent needed")
        save(store, token)
        return token
    }

    @Synchronized
    override fun invalidate() {
        val o = store.get()?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        store.put(o.put("expires_at", 0).toString())
    }
}

/** One-shot RFC 8252 receiver. Invalid/unrelated requests never consume a pending attempt. */
class LoopbackRedirect(
    requestedPort: Int = OAuthProvider.REDIRECT_PORT,
    socketFactory: () -> ServerSocket = { ServerSocket() },
) : AutoCloseable {
    private val monitor = java.lang.Object()
    private val accepted = mutableSetOf<java.net.Socket>()
    private var closed = false
    private var started = false
    private var claimed = false
    private var result: Map<String, String>? = null
    private val sockets = buildList {
        var actual = requestedPort
        for (host in listOf("127.0.0.1", "::1")) {
            val s = socketFactory()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByName(host), actual))
                actual = s.localPort
                add(s)
            } catch (_: Exception) { runCatching { s.close() } }
        }
    }.also { if (it.isEmpty()) throw SmbErrors.of(ErrorKind.UNKNOWN, "OAuth loopback unavailable") }
    val port: Int get() = sockets.first().localPort
    val redirectUri: String get() = "http://localhost:$port/"

    /** [isActive] lets blocking IO observe its coroutine's cancellation without taking a token result. */
    fun await(timeoutMs: Long, expectedState: String, isActive: () -> Boolean = { true }, page: (Boolean) -> String): Map<String, String> {
        require(expectedState.isNotEmpty())
        synchronized(monitor) { check(!started) { "OAuth receiver already awaited" }; started = true }
        val threads = sockets.map { s -> Thread { serve(s, expectedState, page) }.apply { isDaemon = true; start() } }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        try {
            synchronized(monitor) {
                while (true) {
                    if (closed || !isActive()) throw java.util.concurrent.CancellationException("OAuth attempt cancelled")
                    result?.let { return it }
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "sign-in timed out")
                    TimeUnit.NANOSECONDS.timedWait(monitor, minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)))
                }
            }
        } finally {
            close()
            threads.forEach { it.join(1000) }
        }
    }

    private class BadRequest(val status: Int = 400) : Exception()
    private fun line(input: java.io.InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= 8192) {
            val c = input.read()
            if (c < 0) throw BadRequest()
            if (c == 10) return bytes.toString("US-ASCII").removeSuffix("\r")
            if (c > 127 || c == 0) throw BadRequest()
            bytes.write(c)
        }
        throw BadRequest()
    }
    private fun decode(value: String): String {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            when (val c = value[i]) {
                '%' -> {
                    if (i + 2 >= value.length) throw BadRequest()
                    val a = value[i + 1].digitToIntOrNull(16) ?: throw BadRequest()
                    val b = value[i + 2].digitToIntOrNull(16) ?: throw BadRequest()
                    bytes.write(a * 16 + b); i += 2
                }
                '+' -> bytes.write(32)
                else -> { if (c.code > 127) throw BadRequest(); bytes.write(c.code) }
            }
            i++
        }
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
                .also { if (it.any(Char::isISOControl)) throw BadRequest() }
        } catch (_: java.nio.charset.CharacterCodingException) { throw BadRequest() }
    }
    private fun parse(input: java.io.InputStream, expectedState: String): Map<String, String> {
        val request = line(input).split(' ')
        var host: String? = null
        var size = 0
        while (true) {
            val h = line(input); size += h.length
            if (size > 16384) throw BadRequest()
            if (h.isEmpty()) break
            if (':' !in h) throw BadRequest()
            if (h.substringBefore(':').equals("Host", true)) {
                if (host != null) throw BadRequest()
                host = h.substringAfter(':').trim()
            }
        }
        if (request.size != 3 || request[2] !in setOf("HTTP/1.1", "HTTP/1.0")) throw BadRequest()
        if (request[0] != "GET") throw BadRequest(405)
        val target = request[1]
        val uri = try { java.net.URI(target) } catch (_: Exception) { throw BadRequest() }
        if (!target.startsWith('/') || target.startsWith("//") || uri.isAbsolute || uri.rawPath != "/" || uri.rawFragment != null) throw BadRequest(404)
        val authority = try { java.net.URI("http://${host ?: throw BadRequest()}") } catch (_: Exception) { throw BadRequest() }
        if (authority.host !in setOf("localhost", "127.0.0.1", "[::1]", "::1") || authority.port != port ||
            authority.rawUserInfo != null || authority.rawPath.orEmpty().isNotEmpty() || authority.rawQuery != null || authority.rawFragment != null) throw BadRequest()
        val params = linkedMapOf<String, String>()
        for (part in uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }) {
            if ('=' !in part) throw BadRequest()
            val key = decode(part.substringBefore('=')); val value = decode(part.substringAfter('='))
            if (params.put(key, value) != null) throw BadRequest()
        }
        if (params["state"] != expectedState || ("code" in params) == ("error" in params) ||
            (params["code"] ?: params["error"]).isNullOrBlank()) throw BadRequest()
        return params
    }
    private fun serve(s: ServerSocket, expectedState: String, page: (Boolean) -> String) {
        while (!s.isClosed) {
            val socket = try { s.accept() } catch (_: Exception) { return }
            synchronized(monitor) { if (closed || claimed) { socket.close(); return }; accepted += socket }
            try {
                socket.soTimeout = 5000
                var callback: Map<String, String>? = null
                val status = try {
                    val params = parse(socket.getInputStream(), expectedState)
                    synchronized(monitor) {
                        if (closed || claimed) 409 else { claimed = true; callback = params; 200 }
                    }
                } catch (e: BadRequest) { e.status } catch (_: Exception) { 400 }
                val body = page(status == 200 && callback?.containsKey("code") == true).toByteArray(Charsets.UTF_8)
                runCatching {
                    socket.getOutputStream().apply {
                        write(("HTTP/1.1 $status Result\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n").toByteArray() + body)
                        flush()
                    }
                }
                callback?.let { synchronized(monitor) { if (!closed) { result = it; monitor.notifyAll() } } }
            } finally {
                synchronized(monitor) { accepted -= socket }
                runCatching { socket.close() }
            }
        }
    }
    override fun close() {
        val active = synchronized(monitor) { closed = true; monitor.notifyAll(); accepted.toList() }
        (sockets + active).forEach { runCatching { it.close() } }
    }
}
