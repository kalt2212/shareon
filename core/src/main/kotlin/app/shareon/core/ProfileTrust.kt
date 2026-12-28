package app.shareon.core

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Consult the original restrictions, never the merged connection list (editable overrides look managed). */
fun ManagedState.allowsProfileCa(c: SmbConnection): Boolean {
    if (!isManaged || !c.managed || c.id in removedIds || c.port !in 1..65535) return false
    val original = connections.singleOrNull { it.id == c.id } ?: return false
    if (!original.managed || original.protocol != c.protocol || !original.isSecure || !c.isSecure ||
        original.host != c.host || original.port != c.port) return false
    return when (c.protocol) {
        Protocol.WEBDAVS, Protocol.FTPS -> true
        Protocol.S3 -> {
            // Canonicalize IDN dots and case just as the HTTP client does. Reject malformed authorities.
            val host = runCatching { HttpUrl.Builder().scheme("https").host(c.host).build().host.trimEnd('.') }
                .getOrNull() ?: return false
            listOf("amazonaws.com", "amazonaws.com.cn", "amazonaws.eu", "aws", "amazonwebservices.com")
                .none { host == it || host.endsWith(".$it") }
        }
        else -> false
    }
}

internal fun androidProfileStore(): KeyStore = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }

internal fun platformTrust(store: KeyStore): X509TrustManager {
    // Some providers defer an empty-anchor failure until handshake and report a generic SSLException.
    check(store.size() > 0) { "Empty profile trust store" }
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()
}

internal fun X509TrustManager.socketFactory() =
    SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@socketFactory), null) }.socketFactory

/**
 * One SSLContext per new socket. Even a resumed handshake must not bypass a profile store change.
 * Keep platform certificate validation and the client's normal endpoint checks. Never fall back to
 * system trust on a read error. A socket already carrying a transfer can finish that transfer.
 */
internal class ProfileSocketFactory(private val current: () -> X509TrustManager) : SSLSocketFactory() {
    private fun fresh() = try {
        current().socketFactory()
    } catch (e: Exception) {
        throw SSLHandshakeException("Profile trust unavailable").apply { initCause(e) }
    }

    override fun getDefaultCipherSuites() = fresh().defaultCipherSuites
    override fun getSupportedCipherSuites() = fresh().supportedCipherSuites
    override fun createSocket() = fresh().createSocket()
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean) =
        fresh().createSocket(s, host, port, autoClose)
    override fun createSocket(host: String, port: Int) = fresh().createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int) = fresh().createSocket(host, port)
    override fun createSocket(host: String, port: Int, local: InetAddress?, localPort: Int) =
        fresh().createSocket(host, port, local, localPort)
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress?, localPort: Int) =
        fresh().createSocket(host, port, local, localPort)
}

internal fun OkHttpClient.Builder.useProfileTrust(trust: ProfileTrust?, conn: SmbConnection) = apply {
    // OkHttp also requires a platform manager for chain cleaning. Socket validation is independent.
    val manager = trust?.managerFor(conn) ?: return@apply
    sslSocketFactory(ProfileSocketFactory { checkNotNull(trust.managerFor(conn)) }, manager)
}

/** A credential copy cannot transfer the exception to a different endpoint. */
class ProfileTrust internal constructor(c: SmbConnection, private val store: () -> KeyStore) {
    private val id = c.id
    private val protocol = c.protocol
    private val host = c.host
    private val port = c.port

    internal fun matches(c: SmbConnection) =
        c.managed && c.isSecure && c.id == id && c.protocol == protocol && c.host == host && c.port == port

    // Resolve only in the protocol client, after the policy check and inside diagnostics' error handling.
    internal fun managerFor(c: SmbConnection): X509TrustManager? {
        if (!matches(c)) return null
        return try {
            platformTrust(store())
        } catch (e: Exception) {
            throw SmbErrors.of(ErrorKind.CERTIFICATE, "Profile trust unavailable", e)
        }
    }
}

fun ManagedState.profileTrustFor(c: SmbConnection): ProfileTrust? = profileTrustFor(c, ::androidProfileStore)

internal fun ManagedState.profileTrustFor(c: SmbConnection, store: () -> KeyStore): ProfileTrust? =
    if (allowsProfileCa(c)) ProfileTrust(c, store) else null
