package app.shareon.data

import app.shareon.core.ErrorKind
import app.shareon.core.SmbConnection
import app.shareon.core.SmbError
import app.shareon.core.Credentials
import app.shareon.core.KnownHosts
import app.shareon.core.Remote
import app.shareon.core.RemoteSession
import app.shareon.core.RemoteEntry
import app.shareon.core.Progress
import app.shareon.core.SmbErrors
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps one open session (SMB, SFTP, FTP or WebDAV) per connection and reconnects once if the server dropped it.
 *
 * Closing a session sends LOGOFF / TREE_DISCONNECT over the socket, which is network I/O: on the main
 * thread Android throws NetworkOnMainThreadException and the socket would leak. Every close therefore
 * runs on [closer] (a single background thread), whoever calls it.
 */
class SessionManager(
    private val credentialsFor: (SmbConnection) -> Credentials,
    private val knownHosts: KnownHosts,
    private val closer: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "smb-closer").apply { isDaemon = true } },
    private val rejection: (SmbConnection) -> String? = { null },
    private val allowsProfileCa: (SmbConnection) -> Boolean = { false },
) {
    private val trustGeneration = AtomicLong()
    private class ProfileSession(session: RemoteSession, val generation: Long) : RemoteSession by session

    private val sessions = ConcurrentHashMap<String, RemoteSession>()

    @Synchronized
    fun get(conn: SmbConnection): RemoteSession {
        checkAllowed(conn)
        sessions[conn.id]?.let { s ->
            if (s.conn == conn && (s !is ProfileSession || (s.generation == trustGeneration.get() && allowsProfileCa(conn))) && s.isConnected) return guarded(s)
            sessions.remove(conn.id)
            closeAsync(s)
        }
        val generation = trustGeneration.get()
        val credentials = credentialsFor(conn)
        val session = Remote.open(conn, credentials, knownHosts)
        val opened = if (credentials.profileTrust != null) ProfileSession(session, generation) else session
        sessions[conn.id] = opened
        checkCurrentTrust(opened)
        checkAllowed(conn, opened)
        return guarded(opened)
    }

    // A broadcast must not wait on get() while it does network I/O. The generation also covers
    // sessions opening concurrently and handles already returned to a caller.
    fun invalidateProfileTrust() {
        val generation = trustGeneration.incrementAndGet()
        sessions.values.forEach { session ->
            if (session is ProfileSession && session.generation < generation &&
                sessions.remove(session.conn.id, session)) closeAsync(session)
        }
    }

    private fun checkCurrentTrust(session: RemoteSession) {
        if (session is ProfileSession && session.generation != trustGeneration.get()) {
            if (sessions.remove(session.conn.id, session)) closeAsync(session)
            throw SmbErrors.of(ErrorKind.CERTIFICATE, "Profile trust changed")
        }
    }

    private fun checkAllowed(conn: SmbConnection, session: RemoteSession? = null) {
        if (session is ProfileSession && !allowsProfileCa(conn)) {
            if (sessions.remove(conn.id, session)) closeAsync(session)
            throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "TLS policy changed")
        }
        rejection(conn)?.let { reason -> close(conn.id); throw SmbErrors.of(ErrorKind.ACCESS_DENIED, reason) }
    }

    /** Re-check cached sessions as soon as restrictions change; each operation also checks independently. */
    fun revalidate() { sessions.values.toList().forEach { runCatching { checkAllowed(it.conn, it) } } }

    private fun guarded(session: RemoteSession): RemoteSession = object : RemoteSession by session {
        override val isConnected: Boolean get() = allowed { session.isConnected }
        private fun <T> allowed(block: () -> T): T {
            checkCurrentTrust(session)
            checkAllowed(conn, session)
            val value = block()
            checkAllowed(conn, session)
            return value
        }
        private fun guardProgress(callback: Progress?): Progress = { done, total ->
            checkAllowed(conn, session)
            if (callback?.invoke(done, total) == false) throw java.util.concurrent.CancellationException("cancelado")
            true
        }
        override fun list(path: String) = allowed { session.list(path) }
        override fun stat(path: String) = allowed { session.stat(path) }
        override fun statListed(entry: RemoteEntry) = allowed { session.statListed(entry) }
        override fun exists(path: String) = allowed { session.exists(path) }
        override fun download(path: String, out: OutputStream, progress: Progress?) = allowed { session.download(path, out, guardProgress(progress)) }
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?) = allowed { session.upload(path, input, size, overwrite, guardProgress(progress)) }
        override fun mkdir(path: String) = allowed { session.mkdir(path) }
        override fun rename(from: String, toName: String) = allowed { session.rename(from, toName) }
        override fun delete(entry: RemoteEntry) = allowed { session.delete(entry) }
        override fun deleteTree(entry: RemoteEntry, proceed: () -> Boolean) = allowed {
            session.deleteTree(entry) { checkAllowed(conn, session); proceed() }
        }
    }

    /** Runs [block]; on a dropped connection, reopens the session and retries once. Call it off the main thread. */
    fun <T> use(conn: SmbConnection, block: (RemoteSession) -> T): T = try {
        block(get(conn))
    } catch (e: SmbError) {
        if (e.kind != ErrorKind.DISCONNECTED) throw e
        close(conn.id)
        block(get(conn))
    }

    /** Safe from any thread: the session is removed now and closed in the background. */
    fun close(id: String) { sessions.remove(id)?.let(::closeAsync) }

    fun closeAll() { sessions.keys.toList().forEach(::close) }

    private fun closeAsync(s: RemoteSession) = closer.execute { s.close() }
}
