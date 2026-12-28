package app.shareon.core

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyStore
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock

/** Zero is a known size. Never use a missing value as evidence that an empty copy is complete. */
fun verifyCopySize(expected: Long, actual: Long?) {
    if (expected < 0 || actual == null || actual < 0) throw SmbErrors.of(ErrorKind.SIZE_UNAVAILABLE, "Size unavailable")
    if (actual != expected) throw SmbErrors.of(ErrorKind.SIZE_MISMATCH, "Size mismatch")
}

/**
 * FTP and FTPS (explicit TLS, "AUTH TLS") with commons-net, passive mode, binary transfers, UTF-8 names.
 * FTPS validates the chain against system CAs and the configured host on both control and private data.
 * commons-net's default trust manager only checks dates and its hostname checks cover control only.
 * Root: [SmbConnection.share] when set, otherwise the login folder.
 */
class FtpSession private constructor(
    override val conn: SmbConnection,
    private val client: FTPClient,
    private val root: String,
) : RemoteSession {

    override val protocolInfo: String
        get() = runCatching { (client as? FTPSClient)?.let { "FTPS · ${it.enabledProtocols?.joinToString() ?: "TLS"}" } ?: L.t("FTP (sin cifrar)", "FTP (not encrypted)") }.getOrDefault("FTP")
    override val isEncrypted: Boolean get() = client is FTPSClient
    private val operation = ReentrantLock()
    private var unsupportedMlstParent: String? = null
    private var directoryMlstUnavailable = false
    private var mlsdUnavailable = false

    override val isConnected: Boolean
        get() {
            // SessionManager checks this while holding its pool lock. Never queue behind a transfer.
            if (operation.isHeldByCurrentThread || !operation.tryLock()) return client.isConnected
            return try {
                client.isConnected && runCatching { control { client.sendNoOp() } }.getOrDefault(false)
            } finally { operation.unlock() }
        }

    private class SecureClient(
        private val conn: SmbConnection,
        private val profileTrust: ProfileTrust?,
    ) : FTPSClient("TLS", false) {
        override fun sslNegotiation() {
            // A new client and context for every control connection, after AUTH TLS.
            trustManager = profileTrust?.managerFor(conn) ?: systemTrustManager()
            super.sslNegotiation()
        }

        override fun _openDataConnection_(command: String, arg: String?): Socket? {
            var dataSocket: Socket? = null
            try {
                val socket = super._openDataConnection_(command, arg) ?: return null
                dataSocket = socket
                val secure = socket as? SSLSocket ?: throw SSLHandshakeException("TLS data channel required")
                val verifier = hostnameVerifier ?: throw SSLHandshakeException("TLS data hostname verifier required")
                // commons-net checks names on control only. Check the configured host, not the passive IP:
                // a valid corporate DNS certificate need not contain the server's IP address.
                if (!verifier.verify(conn.host, secure.session)) {
                    throw SSLPeerUnverifiedException("TLS data certificate hostname mismatch")
                }
                return secure
            } catch (e: Exception) {
                runCatching { dataSocket?.close() }
                runCatching { disconnect() }
                throw e
            }
        }

        fun store(path: String, input: InputStream, size: Long, progress: Progress?): Long {
            // Let Commons Net negotiate passive mode, validate the peer IP and issue STOR.
            // Only this synchronized operation supplies its own TLS layer over the connected TCP socket.
            val original = _socketFactory_
            val tcp = try {
                setSocketFactory(SocketFactory.getDefault())
                super._openDataConnection_("STOR", path)
            } finally {
                setSocketFactory(original)
            } ?: throw reply(this, "STOR")
            return tcp.use {
                val manager = profileTrust?.managerFor(conn) ?: systemTrustManager()
                val verifier = hostnameVerifier ?: throw SSLHandshakeException("TLS data hostname verifier required")
                FtpsUpload(it, conn.host, manager, verifier).transfer(input, size, progress)
            }
        }
    }

    companion object {
        private val reusableFinalErrors = setOf(450, 451, 452, 550, 551, 552, 553)
        private val typeFact = Regex("""(?:^|;)type=([^;]+);""", RegexOption.IGNORE_CASE)
        private val stageName = Regex("""\.?shareon-ftp-[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}\.part""")

        fun open(conn: SmbConnection, password: String?, timeoutSeconds: Long = 20, profileTrust: ProfileTrust? = null): FtpSession {
            if (conn.username.isNotEmpty() && password.isNullOrEmpty()) throw SmbErrors.of(ErrorKind.NO_PASSWORD, "no password for ${conn.id}")
            val tls = conn.protocol == Protocol.FTPS
            val client: FTPClient = if (tls) SecureClient(conn, profileTrust).apply {
                hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                setEndpointCheckingEnabled(true)
            } else FTPClient()
            // Preserve malformed records. Otherwise a truncated LIST can appear complete.
            client.configure(FTPClientConfig("").apply { setUnparseableEntries(true) })
            client.controlEncoding = "UTF-8"
            client.connectTimeout = (timeoutSeconds * 1000).toInt()
            client.setDefaultTimeout((timeoutSeconds * 1000).toInt())
            client.setDataTimeout(Duration.ofSeconds(timeoutSeconds))
            try {
                client.connect(conn.host, conn.port)
                if (!FTPReply.isPositiveCompletion(client.replyCode)) throw reply(client, "connect")
                val user = conn.username.ifEmpty { "anonymous" }
                if (!client.login(user, password ?: "")) throw SmbErrors.of(ErrorKind.AUTH_FAILED, "login -> FTP ${client.replyCode}")
                if (client is FTPSClient) {
                    client.execPBSZ(0)
                    client.execPROT("P")
                    // PROT installs the control context for passive sockets. Replace it only for profile TLS.
                    if (profileTrust != null && profileTrust.matches(conn)) {
                        client.setSocketFactory(ProfileSocketFactory { checkNotNull(profileTrust.managerFor(conn)) })
                    }
                }
                client.enterLocalPassiveMode()
                if (!client.setFileType(FTP.BINARY_FILE_TYPE)) throw reply(client, "TYPE I")
                client.soTimeout = (timeoutSeconds * 1000).toInt()
                val root = if (conn.share.isEmpty()) client.printWorkingDirectory() ?: "/" else "/" + Paths.normalize(conn.share)
                return FtpSession(conn, client, root)
            } catch (e: Exception) {
                runCatching { if (client.isConnected) client.disconnect() }
                throw if (e is SmbError) e else SmbErrors.map(e)
            }
        }

        private fun systemTrustManager(): X509TrustManager {
            val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            f.init(null as KeyStore?)
            return f.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        /** Translates the last FTP reply. */
        internal fun reply(client: FTPClient, what: String): SmbError {
            val code = client.replyCode
            val text = client.replyString?.trim().orEmpty()
            val kind = when {
                code == 530 -> ErrorKind.AUTH_FAILED
                code == 421 -> ErrorKind.DISCONNECTED
                code == 550 && (text.contains("exist", true) && !text.contains("not exist", true) && !text.contains("no such", true)) -> ErrorKind.ALREADY_EXISTS
                code == 550 && (text.contains("denied", true) || text.contains("permission", true)) -> ErrorKind.ACCESS_DENIED
                code == 550 -> ErrorKind.NOT_FOUND
                code == 553 || code == 532 -> ErrorKind.ACCESS_DENIED
                else -> ErrorKind.UNKNOWN
            }
            // Keep reply text local to classification: servers may echo private data.
            return SmbErrors.of(kind, "$what -> FTP $code")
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

    private fun invalidate() { runCatching { client.disconnect() } }

    // An unanswered command can leave a late positive reply for an unrelated operation.
    // Close before unwinding through any cleanup or fallback paths.
    private inline fun <T> control(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        invalidate()
        throw e
    }

    private inline fun <T> io(block: () -> T): T = operation.withLock {
        try {
            if (!client.isConnected) throw SmbErrors.of(ErrorKind.DISCONNECTED, "FTP disconnected")
            block()
        }
        catch (c: CancellationException) { throw c }
        catch (v: IllegalArgumentException) { throw v }
        catch (e: SmbError) { throw e }
        catch (e: Exception) { invalidate(); throw SmbErrors.map(e) }
    }

    private fun unverified(): Nothing = throw SmbErrors.of(ErrorKind.FTP_UNVERIFIED, "Unverified FTP entry")
    private fun unsafe(): Nothing = throw SmbErrors.of(ErrorKind.FTP_UNSAFE_TARGET, "Unverified FTP target")

    private fun problem(file: FTPFile): ErrorKind? = when {
        !Paths.isValidName(file.name.substringAfterLast('/')) -> ErrorKind.FTP_NAME_UNSUPPORTED
        file.isSymbolicLink -> ErrorKind.FTP_LINK
        !file.isDirectory && !file.isFile -> ErrorKind.FTP_UNVERIFIED
        else -> null
    }

    private fun listingFailure(command: String): Nothing {
        // A 426 may still be followed by 226. A denied listing is never proof of absence.
        val code = client.replyCode
        val error = reply(client, command)
        if (code == 426 || code !in 400..599) invalidate()
        if (code == 550) unverified()
        throw error
    }

    private class Folder(
        val entries: List<FTPFile>, val incomplete: Boolean, val fromMlsd: Boolean, val ambiguousLink: Boolean,
    ) {
        fun lookup(name: String): FTPFile? {
            val matches = entries.filter { it.name == name }
            if (matches.size > 1 || matches.isEmpty() && incomplete) {
                throw SmbErrors.of(ErrorKind.FTP_UNVERIFIED, "Ambiguous FTP listing")
            }
            return matches.singleOrNull()
        }
    }

    /** Commons Net can return only the original row for extended UNIX link types. */
    private fun machineType(file: FTPFile): String? {
        val raw = file.rawListing ?: return null
        // A UNIX link target can contain spaces. Only the fact terminator separates the name.
        val end = raw.indexOf("; ")
        if (end < 0) return null
        val facts = raw.substring(0, end + 1)
        val type = typeFact.find(facts)?.groupValues?.get(1)?.lowercase() ?: return null
        if (type.substringBefore(':') in setOf("os.unix=slink", "os.unix=symlink")) {
            file.type = FTPFile.SYMBOLIC_LINK_TYPE
            // Extended link targets and names can themselves contain a fact terminator.
            // With two candidates the row cannot identify a file or prove another name absent.
            file.name = if (raw.indexOf("; ", end + 2) < 0) raw.substring(end + 2) else null
        }
        return type
    }

    private fun ls(absDir: String, includeHidden: Boolean = false): Folder {
        // Cache only an explicit "command not implemented", never a denial for a particular path.
        val machine = if (mlsdUnavailable) null else control { client.mlistDir(absDir) }.takeIf {
            when (client.replyCode) {
                226, 250 -> true
                502 -> { mlsdUnavailable = true; false }
                500, 501, 504 -> false
                else -> listingFailure("MLSD")
            }
        }
        val files = machine ?: run {
            client.setListHiddenFiles(includeHidden)
            try {
                control { client.listFiles(absDir) }.also {
                    if (client.replyCode !in setOf(226, 250)) listingFailure("LIST")
                }
            } finally { client.setListHiddenFiles(false) }
        }
        // vsftpd can report an unreadable directory as a successful empty transfer.
        var incomplete = client.replyCode == 226 && client.replyStrings.any {
            it.contains("failed to open directory", ignoreCase = true)
        }
        var ambiguousLink = false
        val entries = files.filter { file ->
            if (machine != null && machineType(file) in setOf("cdir", "pdir")) return@filter false
            val name = file.name
            if (machine != null && file.isSymbolicLink && name == null) ambiguousLink = true
            if (name == "." || name == "..") return@filter false
            // A separator or control character cannot be represented as one path component.
            if (name.isNullOrEmpty() || name.any { it == '/' || it == '\\' || it.code < 32 }) {
                incomplete = true
                return@filter false
            }
            true
        }
        return Folder(entries, incomplete, fromMlsd = machine != null, ambiguousLink)
    }

    private fun individual(absolute: String, directory: Boolean = false): FTPFile? {
        // Some servers expose MLST only in selected directories. Never let a failed file
        // probe disable verification of a directory component or a different listing.
        val parent = absolute.substringBeforeLast('/')
        val unavailable = if (directory) directoryMlstUnavailable else parent == unsupportedMlstParent
        if (unavailable) return null
        val direct = control { client.mlistFile(absolute) }
        if (direct != null) {
            val type = machineType(direct)
            val name = direct.name ?: unverified()
            if (type == "pdir") unverified()
            if (direct.isDirectory || type == "cdir" || name.endsWith('/')) {
                if (!direct.isDirectory || name.removeSuffix("/") != absolute) unverified()
                direct.name = absolute
            } else if (name != absolute && name != absolute.substringAfterLast('/')) unverified()
            return direct
        }
        when (client.replyCode) {
            502 -> if (directory) directoryMlstUnavailable = true else unsupportedMlstParent = parent
            500, 501, 504, 550 -> Unit
            else -> unverified()
        }
        return null
    }

    private fun lookup(
        absolute: String, hidden: Boolean = false, directory: Boolean = false, reportMissing: Boolean = false,
    ): FTPFile? {
        val name = absolute.substringAfterLast('/')
        if (!Paths.isValidName(name)) throw SmbErrors.of(ErrorKind.FTP_NAME_UNSUPPORTED, "Unsupported FTP name")
        individual(absolute, directory)?.let { return it }
        val isHidden = name.startsWith(".")
        val folder = ls(absolute.substringBeforeLast('/').ifEmpty { "/" }, hidden || isHidden)
        val listed = folder.lookup(name)
        if (listed == null && reportMissing) {
            if (isHidden && !folder.fromMlsd) unverified()
            throw SmbErrors.of(ErrorKind.NOT_FOUND, "FTP directory missing")
        }
        return listed
    }

    /** The configured base or login folder is the trust boundary. Check each segment below it. */
    private fun verifyDirectory(path: String, hidden: Boolean = false, reportMissing: Boolean = false) {
        var current = root.trimEnd('/')
        val route = Paths.normalize(path)
        if (route.isEmpty()) return
        val segments = route.split('/')
        for ((index, segment) in segments.withIndex()) {
            current += "/$segment"
            val file = lookup(current, hidden, directory = true, reportMissing = reportMissing && index == segments.lastIndex)
                ?: unverified()
            problem(file)?.let { throw SmbErrors.of(it, "Unverified FTP parent") }
            if (!file.isDirectory) unverified()
        }
    }

    override fun list(path: String): List<RemoteEntry> = io {
        val dir = Paths.normalize(path)
        verifyDirectory(dir, reportMissing = true)
        val folder = ls(abs(dir))
        val entries = folder.entries.filterNot { stageName.matches(it.name) }.groupBy { it.name }.map { (name, matches) ->
            val file = matches.first()
            val issue = if (matches.size > 1) ErrorKind.FTP_UNVERIFIED else problem(file)
            RemoteEntry(name, Paths.join(dir, name), issue == null && file.isDirectory,
                if (file.isDirectory) 0 else file.size, file.timestamp?.timeInMillis ?: 0, issue)
        }
        if (folder.incomplete) IncompleteListing(entries) else entries
    }

    private fun find(path: String): FTPFile? {
        verifyDirectory(Paths.parent(path))
        val file = lookup(abs(path)) ?: return null
        problem(file)?.let { throw SmbErrors.of(it, "Unverified FTP item") }
        return file
    }

    private fun existing(path: String): FTPFile =
        find(path) ?: throw SmbErrors.of(ErrorKind.NOT_FOUND, "FTP entry missing")

    private fun checkTarget(path: String, overwrite: Boolean, staged: String? = null) {
        val parent = Paths.parent(path)
        verifyDirectory(parent)
        val name = Paths.name(path)
        if (!Paths.isValidName(name)) unsafe()
        // Share only this fresh snapshot. Neither name may change type while SIZE is pending.
        val listing by lazy(LazyThreadSafetyMode.NONE) { ls(abs(parent), name.startsWith(".")) }
        fun verifiedListingEntry(candidate: String): FTPFile? {
            if (listing.ambiguousLink) unsafe()
            return listing.lookup(candidate)
        }
        val target = try {
            if (staged != null) {
                val stage = individual(abs(staged)) ?: verifiedListingEntry(Paths.name(staged)) ?: unsafe()
                if (problem(stage) != null || !stage.isFile) unsafe()
            }
            individual(abs(path)) ?: verifiedListingEntry(name)
        } catch (e: SmbError) {
            if (e.kind == ErrorKind.FTP_UNVERIFIED) unsafe()
            throw e
        }
        if (target == null) {
            // A filtered/obsolete listing cannot authorize replacement of a file known to SIZE.
            if (sizeOf(path) != null) unsafe()
            return
        }
        if (problem(target) != null || !target.isFile) unsafe()
        if (!overwrite) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "FTP target exists")
    }

    override fun stat(path: String): RemoteEntry = io {
        val f = existing(path)
        RemoteEntry(Paths.name(path), Paths.normalize(path), f.isDirectory, if (f.isDirectory) 0 else sizeOf(path) ?: -1L,
            f.timestamp?.timeInMillis ?: 0)
    }

    // A single, fresh sync listing supplies type and timestamp. Every transfer still revalidates the path.
    override fun statListed(entry: RemoteEntry): RemoteEntry = io {
        entry.typeProblem?.let { throw SmbErrors.of(it, "Unverified sync item") }
        // Use the same timestamp source as stat() when MLST has seconds and LIST only minutes.
        val direct = individual(abs(entry.path))
        if (direct != null) {
            problem(direct)?.let { throw SmbErrors.of(it, "Unverified sync item") }
            if (!direct.isFile) unverified()
        }
        entry.copy(size = sizeOf(entry.path) ?: -1L,
            modifiedMillis = if (direct == null) entry.modifiedMillis else direct.timestamp?.timeInMillis ?: 0L)
    }

    override fun exists(path: String): Boolean = io { find(path) != null }

    private fun sizeOf(path: String): Long? {
        if (control { client.size(abs(path)) } != 213) return null
        return client.replyStrings.singleOrNull()?.takeIf { it.startsWith("213 ") }
            ?.substring(4)?.trim()?.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    }

    private fun complete(command: String) {
        if (!control { client.completePendingCommand() } || client.replyCode !in setOf(226, 250)) {
            val error = reply(client, command)
            // These complete negative replies end the transfer. A 426 may still be followed by 226.
            if (client.replyCode !in reusableFinalErrors) invalidate()
            throw error
        }
    }

    override fun download(path: String, out: OutputStream, progress: Progress?): Long = io {
        if (!existing(path).isFile) unsafe()
        val total = sizeOf(path) ?: throw SmbErrors.of(ErrorKind.SIZE_UNAVAILABLE, "FTP SIZE unavailable")
        val input = client.retrieveFileStream(abs(path)) ?: throw reply(client, "RETR")
        val n = try { input.use { Remote.copy(it, out, total, progress) } } catch (e: Exception) {
            runCatching { client.disconnect() }; throw e
        }
        complete("RETR")
        verifyCopySize(total, n)
        n
    }

    override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = io {
        Paths.requireValidName(Paths.rawName(path))
        checkTarget(path, overwrite)
        val staged = Paths.join(Paths.parent(path), "shareon-ftp-${UUID.randomUUID()}.part")
        var storedByUs = false
        var published = false
        try {
            val n = store(staged, input, size, progress)
            // Only a cleanly closed data stream reaches the final reply. An uncertain reply
            // disconnects before finally, so cleanup cannot run against a desynchronized session.
            storedByUs = true
            complete("STOR")
            if (find(staged)?.isFile != true) unsafe()
            if (size >= 0) verifyCopySize(size, n)
            verifyCopySize(n, sizeOf(staged))
            if (progress?.invoke(n, size) == false) throw CancellationException("cancelled")
            // SIZE and progress may take time. Check the target after both, immediately before RNFR.
            checkTarget(path, overwrite, staged)
            // No delete-and-retry fallback. A server that rejects replacement keeps the old file.
            move(staged, path)
            published = true
            n
        } finally {
            if (storedByUs && !published && client.isConnected) runCatching {
                if (find(staged)?.isFile == true) control { client.deleteFile(abs(staged)) }
            }
        }
    }

    private fun store(path: String, input: InputStream, size: Long, progress: Progress?): Long {
        val n = try {
            if (client is SecureClient) client.store(abs(path), input, size, progress)
            else {
                val os = client.storeFileStream(abs(path)) ?: throw reply(client, "STOR")
                os.use { Remote.copy(input, it, size, progress) }
            }
        } catch (e: Exception) {
            // A complete STOR rejection has no pending data reply. Keep the next file independent.
            if (e is SmbError && client.replyCode in 400..599) throw e
            invalidate()
            if (e is IOException && SmbErrors.map(e).kind in setOf(ErrorKind.DISCONNECTED, ErrorKind.PORT_BLOCKED)) {
                // A failed data channel cannot authorize a transparent replay by SessionManager.
                throw SmbErrors.of(ErrorKind.FTP_TRANSFER_INTERRUPTED, "FTP upload interrupted", e)
            }
            throw e
        }
        return n
    }

    override fun mkdir(path: String) = io {
        Paths.requireValidName(Paths.rawName(path))
        if (find(path) != null) throw SmbErrors.of(ErrorKind.ALREADY_EXISTS, "exists: $path")
        if (!client.makeDirectory(abs(path))) throw reply(client, "MKD")
    }

    private fun move(from: String, to: String) {
        if (control { client.rnfr(abs(from)) } != 350) throw reply(client, "RNFR")
        val response = try { control { client.rnto(abs(to)) } } catch (e: Exception) {
            // Never replay an operation that might already have committed.
            throw SmbErrors.of(ErrorKind.FTP_RENAME_UNCERTAIN, "RNTO reply missing", e)
        }
        if (response != 250) throw SmbErrors.of(ErrorKind.FTP_UNSAFE_TARGET, "RNTO rejected")
    }

    override fun rename(from: String, toName: String): String = io {
        if (Paths.normalize(from).isEmpty()) unsafe()
        existing(from)
        val target = Paths.join(Paths.parent(from), Paths.requireValidName(toName))
        checkTarget(target, overwrite = false)
        move(from, target)
        target
    }

    private data class Snapshot(val directory: Boolean, val size: Long, val modified: Long)
    private fun snapshot(file: FTPFile): Snapshot {
        if (problem(file) != null || stageName.matches(file.name)) unverified()
        return Snapshot(file.isDirectory, file.size, file.timestamp?.timeInMillis ?: 0)
    }

    private fun children(path: String): MutableMap<String, Snapshot> {
        val listing = ls(abs(path), includeHidden = true)
        if (listing.incomplete) unverified()
        val files = listing.entries
        val result = files.associateTo(linkedMapOf()) { it.name to snapshot(it) }
        if (result.size != files.size) unverified()
        return result
    }

    override fun delete(entry: RemoteEntry) = deleteTree(entry) { true }

    override fun deleteTree(entry: RemoteEntry, proceed: () -> Boolean) = io {
        if (Paths.normalize(entry.path).isEmpty()) unsafe()
        if (!entry.isDirectory) {
            if (!existing(entry.path).isFile) unsafe()
            if (!client.deleteFile(abs(entry.path))) throw reply(client, "DELE")
            return@io
        }
        // Preflight every descendant before issuing any destructive command. Recheck the remaining
        // siblings before each deletion, since FTP provides no transaction or conditional delete.
        val tree = mutableMapOf<String, MutableMap<String, Snapshot>>()
        var started = false
        fun checkActive() {
            if (Thread.currentThread().isInterrupted || !proceed()) throw CancellationException("Deletion stopped")
        }
        fun inspect(path: String) {
            checkActive()
            verifyDirectory(path, hidden = true)
            val entries = children(path)
            tree[path] = entries
            for ((name, item) in entries) if (item.directory) inspect(Paths.join(path, name))
        }
        fun remove(path: String) {
            val remaining = tree.getValue(path)
            for ((name, item) in remaining.toMap()) {
                checkActive()
                verifyDirectory(path, hidden = true)
                // This comparison already verifies the child's type, size and timestamp, including
                // hidden names. A second plain LIST could hide the very child just verified.
                if (children(path) != remaining) unverified()
                checkActive()
                val child = Paths.join(path, name)
                if (item.directory) remove(child) else {
                    started = true
                    if (!control { client.deleteFile(abs(child)) }) throw reply(client, "DELE")
                }
                remaining.remove(name)
            }
            checkActive()
            verifyDirectory(path, hidden = true)
            if (children(path).isNotEmpty()) unverified()
            checkActive()
            started = true
            if (!control { client.removeDirectory(abs(path)) }) throw reply(client, "RMD")
        }
        try {
            inspect(entry.path)
            remove(entry.path)
        } catch (e: Exception) {
            val kind = when {
                started -> ErrorKind.FTP_DELETE_INTERRUPTED
                e is CancellationException -> ErrorKind.FTP_DELETE_CANCELLED
                !client.isConnected -> ErrorKind.FTP_DELETE_DISCONNECTED
                else -> ErrorKind.FTP_DELETE_BLOCKED
            }
            throw SmbErrors.of(kind, "FTP folder deletion stopped", e)
        }
    }

    override fun close() {
        runCatching { client.logout() }
        try { client.disconnect() } catch (_: IOException) {}
    }
}
