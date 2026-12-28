package app.shareon.core

import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.EnumSet
import java.util.concurrent.CancellationException

/** SSH host key fingerprints, in the formats admins copy from `ssh-keygen -l`. */
object HostKeys {
    /**
     * Supported configured fingerprints only (OpenSSH `SHA256:` + 32 bytes in Base64); validates the shape without
     * trusting a newly observed server. MD5 fingerprints (`MD5:aa:bb:…` or bare `aa:bb:…`) are no longer accepted.
     */
    fun isValidFingerprint(value: String): Boolean {
        val pin = value.trim()
        if (!pin.startsWith("SHA256:", ignoreCase = true)) return false
        val encoded = pin.substring(7)
        if (!Regex("[A-Za-z0-9+/]{43}=?").matches(encoded)) return false
        val body = encoded.trimEnd('=')
        return runCatching {
            val bytes = Base64.getDecoder().decode(body)
            bytes.size == 32 && body == Base64.getEncoder().withoutPadding().encodeToString(bytes)
        }.getOrDefault(false)
    }

    /** True for the legacy MD5 formats (`MD5:aa:bb:…` or bare `aa:bb:…`), so the error can name the fix. */
    fun isLegacyMd5(value: String): Boolean = Regex("(?i)(MD5:)?([0-9a-f]{2}:){15}[0-9a-f]{2}").matches(value.trim())

    /** Why a configured pin is refused, ready for the UI; null when it is a valid `SHA256:` fingerprint. */
    fun pinProblem(value: String): String? = when {
        isValidFingerprint(value) -> null
        isLegacyMd5(value) -> L.t(
            "La huella SSH configurada usa MD5, que ya no se admite. Configura la huella SHA256:… del servidor (ssh-keygen -l -E sha256).",
            "The configured SSH fingerprint uses MD5, which is no longer supported. Configure the server's SHA256:… fingerprint (ssh-keygen -l -E sha256).",
        )
        else -> L.t(
            "La huella SSH configurada no es válida. Usa el formato SHA256:… que muestra ssh-keygen -l.",
            "The configured SSH fingerprint is invalid. Use the SHA256:… format shown by ssh-keygen -l.",
        )
    }

    /** OpenSSH style: "SHA256:" + unpadded base64 of the SHA-256 of the key blob. */
    fun sha256(key: PublicKey): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))
    }

    /** True when [expected], a valid `SHA256:` fingerprint, designates [key]. Anything else (MD5 included) never matches. */
    fun matches(expected: String, key: PublicKey): Boolean {
        if (!isValidFingerprint(expected)) return false
        return expected.trim().substring(7).trimEnd('=') == sha256(key).substring(7)
    }
}

/**
 * SFTP over SSH (sshj). The connection root is [SmbConnection.share] when set ("/srv/data"), otherwise the
 * user's home folder. Host keys: pinned by the MDM ([SmbConnection.hostKey]) or trusted on first use and
 * remembered in [KnownHosts]; a changed key is always refused (possible man-in-the-middle).
 */
class SftpSession private constructor(
    override val conn: SmbConnection,
    private val ssh: SSHClient,
    private val sftp: SFTPClient,
    private val root: String,
) : RemoteSession {

    override val protocolInfo: String
        get() = runCatching { "SSH · ${ssh.transport.serverVersion} · SFTP v${sftp.version()}" }.getOrDefault("SSH")
    override val isEncrypted: Boolean get() = true
    override val isConnected: Boolean get() = runCatching { ssh.isConnected && ssh.isAuthenticated }.getOrDefault(false)

    companion object {
        /**
         * Transport algorithms for every SFTP connection. Key exchange is sshj's own default order
         * (curve25519-sha256 first, then ECDH and DH groups). sshj 0.40.0 offers no post-quantum hybrid
         * (mlkem768x25519-sha256, sntrup761x25519-sha512): when a sshj release adds one, prefer it here and
         * keep the classical ones as fallback (ADR-79). SftpTransportTest pins the current order.
         */
        internal fun sshConfig(): DefaultConfig = DefaultConfig()

        /**
         * With [privateKey] the session authenticates with the key ([password] is then its passphrase, if any) and
         * never sends that local passphrase as a remote account password. Key rejection is final.
         */
        fun open(conn: SmbConnection, password: String?, knownHosts: KnownHosts, timeoutSeconds: Long = 20, privateKey: String? = null): SftpSession {
            if (conn.username.isEmpty()) throw SmbErrors.of(ErrorKind.AUTH_FAILED, "SFTP needs a user name")
            val key = privateKey?.takeIf { it.isNotBlank() }
            if (key == null && password.isNullOrEmpty()) throw SmbErrors.of(ErrorKind.NO_PASSWORD, "no password for ${conn.id}")
            // A configured pin that is not SHA256 (e.g. legacy MD5) fails closed before any network traffic: it is
            // neither ignored (that would fall back to TOFU) nor compared.
            conn.hostKey.ifBlank { null }?.let { pin ->
                HostKeys.pinProblem(pin)?.let { throw SmbError(ErrorKind.HOST_KEY_MISMATCH, it, "unsupported host_key format") }
            }
            val ssh = SSHClient(sshConfig())
            ssh.connectTimeout = (timeoutSeconds * 1000).toInt()
            ssh.timeout = (timeoutSeconds * 1000).toInt()
            var keyProblem: String? = null
            ssh.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                    val seen = HostKeys.sha256(key)
                    val id = "$hostname:$port"
                    val pinned = conn.hostKey.ifBlank { null }
                    return when {
                        pinned != null -> HostKeys.matches(pinned, key).also { if (!it) keyProblem = "pinned $pinned, server $seen" }
                        else -> when (val known = knownHosts.get(id)) {
                            null -> { knownHosts.put(id, seen); true }
                            seen -> true
                            else -> { keyProblem = "known $known, server $seen"; false }
                        }
                    }
                }
                override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
            })
            try {
                ssh.connect(conn.host, conn.port)
                authenticate(ssh, conn.username, password, key)
                val sftp = ssh.newSFTPClient()
                val root = if (conn.share.isEmpty()) sftp.canonicalize(".") else "/" + Paths.normalize(conn.share)
                return SftpSession(conn, ssh, sftp, root)
            } catch (e: Exception) {
                runCatching { ssh.disconnect() }
                keyProblem?.let { throw SmbErrors.of(ErrorKind.HOST_KEY_MISMATCH, it, e) }
                throw map(e)
            }
        }

        /** Authentication boundary: local key decryption and remote authentication, independent of transport setup. */
        internal fun authenticate(ssh: SSHClient, username: String, password: String?, key: String?) {
            if (key != null) {
                val finder = password?.takeIf { it.isNotEmpty() }?.let { PasswordUtils.createOneOff(it.toCharArray()) }
                // Keys are decrypted lazily: touch the private part now so a wrong passphrase is reported as such.
                val kp = try { ssh.loadKeys(key, null, finder).also { it.private } } catch (e: Exception) {
                    throw SmbErrors.of(if (finder == null) ErrorKind.NO_PASSWORD else ErrorKind.BAD_KEY, "key: ${e.javaClass.simpleName}", e)
                }
                // With a key selected, password is a local decryption secret, never a fallback credential.
                ssh.authPublickey(username, kp)
            } else ssh.authPassword(username, password)
        }

        internal fun map(e: Throwable): SmbError {
            if (e is SmbError) return e
            val chain = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(12).toList()
            val technical = chain.joinToString(" <- ") { "${it.javaClass.simpleName}: ${SmbErrors.scrub(it.message)}" }.take(600)
            chain.firstNotNullOfOrNull { it as? SFTPException }?.let { s ->
                val kind = when (s.statusCode) {
                    Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> ErrorKind.NOT_FOUND
                    Response.StatusCode.PERMISSION_DENIED, Response.StatusCode.WRITE_PROTECT -> ErrorKind.ACCESS_DENIED
                    Response.StatusCode.FILE_ALREADY_EXISTS -> ErrorKind.ALREADY_EXISTS
                    Response.StatusCode.DIR_NOT_EMPTY -> ErrorKind.NOT_EMPTY
                    Response.StatusCode.NO_CONNECTION, Response.StatusCode.CONNECITON_LOST -> ErrorKind.DISCONNECTED
                    else -> ErrorKind.UNKNOWN
                }
                return SmbErrors.of(kind, technical, e)
            }
            if (chain.any { it is UserAuthException }) return SmbErrors.of(ErrorKind.AUTH_FAILED, technical, e)
            return SmbErrors.map(e)
        }
    }

    private fun abs(p: String): String {
        val rel = Paths.normalize(p)
        return when {
            rel.isEmpty() -> root
            root.endsWith("/") -> root + rel
            else -> "$root/$rel"
        }
    }

    private inline fun <T> io(block: () -> T): T = synchronized(this) {
        try { block() }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: Exception) { throw map(e) }
    }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        sftp.ls(abs(dir)).asSequence()
            .filter { it.name != "." && it.name != ".." && Paths.isValidName(it.name) }
            .map {
                val isDir = it.isDirectory || (it.attributes.type == FileMode.Type.SYMLINK && runCatching {
                    sftp.stat(it.path).type == FileMode.Type.DIRECTORY
                }.getOrDefault(false))
                RemoteEntry(it.name, Paths.join(dir, it.name), isDir, if (isDir) 0 else it.attributes.size, it.attributes.mtime * 1000)
            }.toList()
    }

    override fun stat(path: String): RemoteEntry = io {
        val a = sftp.stat(abs(path))
        val isDir = a.type == FileMode.Type.DIRECTORY
        RemoteEntry(Paths.name(path), Paths.normalize(path), isDir, if (isDir) 0 else a.size, a.mtime * 1000)
    }

    override fun exists(path: String): Boolean = io { sftp.statExistence(abs(path)) != null }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        sftp.open(abs(path), EnumSet.of(OpenMode.READ)).use { rf ->
            val total = rf.length()
            rf.RemoteFileInputStream().use { Remote.copy(it, out, total, progress) }
        }
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        // SFTP v3 answers EXCL on an existing file with a generic FAILURE: check first to give a clear error.
        if (!overwrite && sftp.statExistence(abs(path)) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $path")
        val modes = EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, if (overwrite) OpenMode.TRUNC else OpenMode.EXCL)
        sftp.open(abs(path), modes).use { rf ->
            rf.RemoteFileOutputStream(0, 16).use { output ->
                // sshj emits one SFTP WRITE per write call, including its protocol headers. The shared
                // 256 KiB copy buffer exceeds OpenSSH's whole-message limit; keep data packets at 32 KiB.
                val packets = object : OutputStream() {
                    override fun write(b: Int) = output.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        var offset = off
                        val end = off + len
                        while (offset < end) {
                            val count = minOf(32 * 1024, end - offset)
                            output.write(b, offset, count)
                            offset += count
                        }
                    }
                    override fun flush() = output.flush()
                }
                Remote.copy(input, packets, size, progress)
            }
        }
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        if (sftp.statExistence(abs(path)) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $path")
        sftp.mkdir(abs(path))
    }

    override fun rename(from: String, toName: String): String = io {
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        if (sftp.statExistence(abs(target)) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $target")
        sftp.rename(abs(from), abs(target))
        target
    }

    /** Uses lstat, so a symlink to a folder removes the link, never the folder it points to. */
    override fun delete(entry: RemoteEntry) = io {
        val p = abs(entry.path)
        deleteRecursive(p, sftp.lstat(p).type == FileMode.Type.DIRECTORY)
    }

    private fun deleteRecursive(p: String, isDir: Boolean) {
        if (!isDir) { sftp.rm(p); return }
        sftp.ls(p).filter { it.name != "." && it.name != ".." }.forEach { deleteRecursive(it.path, it.isDirectory) }
        sftp.rmdir(p)
    }

    override fun close() {
        runCatching { sftp.close() }
        runCatching { ssh.disconnect() }
    }
}
