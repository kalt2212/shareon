package app.shareon.core

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** An unreadable row prevents drawing conclusions about names missing from this listing. */
class IncompleteListing internal constructor(private val entries: List<RemoteEntry>) : AbstractList<RemoteEntry>() {
    override val size get() = entries.size
    override fun get(index: Int) = entries[index]
}

/**
 * An open, authenticated session to one connection, whatever the protocol.
 * All paths are relative to the connection root (SMB share, WebDAV base path or "/" for SFTP/FTP), '/' separated.
 * Implementations translate every failure into [SmbError] and are thread-safe (calls are serialised).
 */
interface RemoteSession : Closeable {
    val conn: SmbConnection
    /** Short technical description for Diagnostics: dialect, TLS version, cipher... */
    val protocolInfo: String
    val isEncrypted: Boolean
    val isConnected: Boolean

    fun list(path: String): List<RemoteEntry>
    fun stat(path: String): RemoteEntry
    /** Refresh a file from this sync pass without re-listing its entire parent for each sibling. */
    fun statListed(entry: RemoteEntry): RemoteEntry = stat(entry.path)
    fun exists(path: String): Boolean
    fun download(path: String, out: OutputStream, progress: Progress? = null): Long
    fun upload(path: String, input: InputStream, size: Long = -1, overwrite: Boolean = false, progress: Progress? = null): Long
    fun mkdir(path: String)
    /** @return the new path. */
    fun rename(from: String, toName: String): String
    fun delete(entry: RemoteEntry)
    /** FTP preflight and recursive deletion check this before each mutation. */
    fun deleteTree(entry: RemoteEntry, proceed: () -> Boolean) = delete(entry)
    /** Network I/O: call it off the main thread. Never throws. */
    override fun close()
}

/** Persistent, secret storage for one connection's OAuth tokens (JSON). */
interface TokenStore {
    fun get(): String?
    fun put(value: String?)

    class Memory(private var v: String? = null) : TokenStore {
        override fun get() = v
        override fun put(value: String?) { v = value }
    }
}

/** What a session may need besides the connection itself. [password] is also the SSH key passphrase. */
data class Credentials(
    val password: String? = null,
    val privateKey: String? = null,
    val tokens: TokenStore? = null,
    /** Cloud providers (Dropbox, Google Drive, OneDrive, Box): signed-in account tokens. */
    val accessTokens: app.shareon.core.cloud.AccessTokens? = null,
    val profileTrust: ProfileTrust? = null,
)

/** Remembers SSH host keys (trust on first use). */
interface KnownHosts {
    fun get(hostPort: String): String?
    fun put(hostPort: String, fingerprint: String)

    /** In-memory store, for tests and Diagnostics. */
    class Memory : KnownHosts {
        private val m = HashMap<String, String>()
        override fun get(hostPort: String) = synchronized(m) { m[hostPort] }
        override fun put(hostPort: String, fingerprint: String) { synchronized(m) { m[hostPort] = fingerprint } }
    }
}

object Remote {
    fun open(conn: SmbConnection, password: String?, knownHosts: KnownHosts, timeoutSeconds: Long = 20): RemoteSession =
        open(conn, Credentials(password), knownHosts, timeoutSeconds)

    /** Opens a session with the right client for [conn]'s protocol. Throws [SmbError]. */
    fun open(conn: SmbConnection, creds: Credentials, knownHosts: KnownHosts, timeoutSeconds: Long = 20): RemoteSession {
        val password = creds.password
        return when (conn.protocol) {
            Protocol.SMB -> SmbSession.open(conn, password)
            Protocol.SFTP -> SftpSession.open(conn, password, knownHosts, timeoutSeconds, creds.privateKey ?: conn.privateKey)
            Protocol.FTP, Protocol.FTPS -> FtpSession.open(conn, password, timeoutSeconds, creds.profileTrust)
            Protocol.WEBDAV, Protocol.WEBDAVS -> WebDavSession.open(conn, password, timeoutSeconds, creds.profileTrust)
            Protocol.S3 -> S3Session.open(conn, password, timeoutSeconds, creds.profileTrust)
            Protocol.DROPBOX, Protocol.GDRIVE, Protocol.ONEDRIVE, Protocol.BOX -> {
                val t = creds.accessTokens ?: throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "no account for ${conn.id}")
                app.shareon.core.cloud.Cloud.open(conn, t)
            }
        }
    }

    /** Copies with progress; shared by every protocol. Returns the bytes copied. */
    internal fun copy(input: InputStream, out: OutputStream, total: Long, progress: Progress?): Long {
        val buf = ByteArray(256 * 1024)
        var done = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            if (progress != null && !progress(done, total)) throw java.util.concurrent.CancellationException("cancelado")
        }
        out.flush()
        return done
    }
}
