package app.shareon.core

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.Share
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Progress callback: bytes done, total (-1 if unknown). Return false to cancel. */
typealias Progress = (Long, Long) -> Boolean

object SmbConfigs {
    private val SMB3 = arrayOf(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)

    /**
     * Encrypted connections are SMB 3.x only. Without encryption, SMB 2.1 / 2.0.2 are also offered so older
     * NAS and Windows 7-era servers work (with signing). BouncyCastle provider: Android JCE lacks MD4 and AES-CCM.
     */
    fun build(encrypt: Boolean, timeoutSeconds: Long = 20): SmbConfig = SmbConfig.builder()
        .withDialects(*(if (encrypt) SMB3 else SMB3 + arrayOf(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)))
        .withEncryptData(encrypt)
        .withSigningEnabled(true)
        .withSecurityProvider(BCSecurityProvider())
        .withDfsEnabled(false)
        .withMultiProtocolNegotiate(false)
        // smbj 0.15 can retain a deleted child in its directory lease cache after the server ACK.
        // Query each listing so mutations cannot return stale entries in the same session.
        .withDirectoryLeasingEnabled(false)
        .withTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .withSoTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .build()
}

/**
 * SMB3 encryption as actually negotiated. smbj's `withEncryptData(true)` only *offers* encryption: the
 * session is encrypted when the server sets SMB2_SESSION_FLAG_ENCRYPT_DATA (or the share sets
 * SHAREFLAG_ENCRYPT_DATA); against a server with encryption off, smbj silently continues in clear text.
 * So the app checks the negotiated state itself and refuses to go on when the connection asked for encryption.
 */
object SmbEncryption {
    fun sessionEncrypted(session: Session): Boolean = runCatching { session.shouldEncryptData() }.getOrDefault(false)

    /** Share-level encryption (SHAREFLAG_ENCRYPT_DATA). smbj keeps it in a private field; kept by the R8 rules. */
    fun shareEncrypted(share: Share): Boolean = runCatching {
        val tc = share.treeConnect
        val f = tc.javaClass.getDeclaredField("encryptData").apply { isAccessible = true }
        f.getBoolean(tc)
    }.getOrDefault(false)

    fun isEncrypted(session: Session, share: Share): Boolean = sessionEncrypted(session) || shareEncrypted(share)
}

/**
 * One authenticated tree connection to [conn]'s share. Thread-safe (calls are serialised).
 * All paths are relative to the share root, '/' separated.
 */
class SmbSession private constructor(
    override val conn: SmbConnection,
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    private val share: DiskShare,
) : RemoteSession {

    val dialect: String get() = runCatching { connection.connectionContext.negotiatedProtocol.dialect.name }.getOrDefault("?")
    override val protocolInfo: String get() = dialect
    override val isEncrypted: Boolean get() = SmbEncryption.isEncrypted(session, share)
    override val isConnected: Boolean get() = runCatching { connection.isConnected && share.isConnected }.getOrDefault(false)

    companion object {
        fun open(conn: SmbConnection, password: String?): SmbSession {
            if (conn.username.isNotEmpty() && password.isNullOrEmpty()) throw SmbErrors.of(ErrorKind.NO_PASSWORD, "no password for ${conn.id}")
            require(conn.port in 1..65535) { L.t("Puerto no válido: ${conn.port}", "Invalid port: ${conn.port}") }
            val client = SMBClient(SmbConfigs.build(conn.encrypt))
            val pwChars = (password ?: "").toCharArray()
            try {
                val connection = client.connect(conn.host, conn.port)
                val auth = if (conn.username.isEmpty()) AuthenticationContext.guest()
                else AuthenticationContext(conn.username, pwChars, conn.domain.ifEmpty { null })
                val session = connection.authenticate(auth)
                val share = session.connectShare(conn.share) as? DiskShare
                    ?: throw SmbErrors.of(ErrorKind.SHARE_NOT_FOUND, "${conn.share} is not a disk share")
                if (conn.encrypt && !SmbEncryption.isEncrypted(session, share)) {
                    throw SmbErrors.of(
                        ErrorKind.ENCRYPTION_UNSUPPORTED,
                        "encryption required by policy but the server negotiated a clear-text session (dialect ${connection.connectionContext.negotiatedProtocol.dialect})",
                    )
                }
                return SmbSession(conn, client, connection, session, share)
            } catch (e: Exception) {
                runCatching { client.close() }
                throw SmbErrors.map(e, Protocol.SMB)
            } finally {
                // The NTLM exchange is over: do not keep the password in memory longer than needed.
                pwChars.fill('\u0000')
            }
        }
    }

    /**
     * Serialises access to the smbj objects and translates failures. Cancellation and validation errors
     * (IllegalArgumentException, raised with a user-facing Spanish message) are passed through untouched;
     * JVM errors (OutOfMemoryError...) are not caught.
     */
    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        // kotlinx.coroutines.CancellationException is a typealias of java.util.concurrent.CancellationException on the JVM.
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: Exception) { throw SmbErrors.map(e, Protocol.SMB) }
    }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        share.list(Paths.toSmb(dir)).asSequence()
            // "." and ".." are normal; a name with a separator can only come from a hostile or broken server
            // and would let the entry escape the folder on the share and on the local disk, so it is dropped.
            .filter { it.fileName != "." && it.fileName != ".." && Paths.isValidName(it.fileName) }
            .map {
                val isDir = (it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                RemoteEntry(
                    name = it.fileName,
                    path = Paths.join(dir, it.fileName),
                    isDirectory = isDir,
                    size = if (isDir) 0 else it.endOfFile,
                    modifiedMillis = it.lastWriteTime.toEpochMillis(),
                )
            }.toList()
    }

    override fun stat(path: String): RemoteEntry = io {
        val info = share.getFileInformation(Paths.toSmb(path))
        RemoteEntry(
            name = Paths.name(path),
            path = Paths.normalize(path),
            isDirectory = info.standardInformation.isDirectory,
            size = info.standardInformation.endOfFile,
            modifiedMillis = info.basicInformation.lastWriteTime.toEpochMillis(),
        )
    }

    override fun exists(path: String): Boolean = io {
        val p = Paths.toSmb(path)
        share.fileExists(p) || share.folderExists(p)
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        share.openFile(
            Paths.toSmb(path), EnumSet.of(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null,
        ).use { f ->
            val total = f.fileInformation.standardInformation.endOfFile
            f.inputStream.use { Remote.copy(it, out, total, progress) }
        }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        share.openFile(
            Paths.toSmb(path), EnumSet.of(AccessMask.GENERIC_WRITE), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            EnumSet.noneOf(SMB2ShareAccess::class.java),
            if (overwrite) SMB2CreateDisposition.FILE_OVERWRITE_IF else SMB2CreateDisposition.FILE_CREATE,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        ).use { f -> f.outputStream.use { Remote.copy(input, it, size, progress) } }
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        share.mkdir(Paths.toSmb(path))
    }

    override fun rename(from: String, toName: String): String = io {
        val name = Paths.requireValidName(toName)
        val target = Paths.join(Paths.parent(from), name)
        share.open(
            Paths.toSmb(from), EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null,
        ).use { it.rename(Paths.toSmb(target), false) }
        target
    }

    override fun delete(entry: RemoteEntry) = io {
        if (entry.isDirectory) share.rmdir(Paths.toSmb(entry.path), true) else share.rm(Paths.toSmb(entry.path))
    }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }
}
