package app.shareon.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.security.MessageDigest

enum class SyncMode {
    DOWNLOAD,
    UPLOAD,
    BOTH;

    /** Read at call time so it follows the UI language ([L]). */
    val label: String
        get() = when (this) {
            DOWNLOAD -> L.t("Servidor → dispositivo", "Server → device")
            UPLOAD -> L.t("Dispositivo → servidor", "Device → server")
            BOTH -> L.t("En ambos sentidos", "Both ways")
        }
}

/** A local folder (java.io on the JVM, Storage Access Framework on Android). Paths are '/'-separated and relative. */
interface LocalTree {
    /** Stable folder identity for persisted baselines. Unknown adapters must revalidate saved state. */
    val stateIdentity: String? get() = null
    data class Item(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)
    fun list(path: String): List<Item>
    fun open(path: String): InputStream
    /** Creates or replaces the file; parent folders exist. */
    fun create(path: String): OutputStream
    /** Stage the write before replacing a file. Unsupported adapters must refuse instead of truncating. */
    fun replace(path: String, write: (OutputStream) -> Unit): Unit =
        throw LocalReplacementException(L.t("El proveedor no admite sustitución segura", "The provider doesn't support safe replacement"))
    /** Providers with nullable size metadata must check the closed stage before committing it. */
    fun replaceChecked(path: String, expected: Long?, write: (OutputStream) -> Unit) = replace(path, write)
    fun mkdir(path: String)
    fun stat(path: String): Item?
}

/** Controlled adapter message, including the recovery document name when rollback was not possible. */
class LocalReplacementException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** What both sides looked like after the last successful copy of a file. */
data class SyncedFile(val remoteSize: Long, val remoteModified: Long, val localSize: Long, val localModified: Long)

data class SyncReport(
    val downloaded: Int = 0, val uploaded: Int = 0, val folders: Int = 0,
    val conflicts: List<String> = emptyList(), val errors: List<String> = emptyList(),
    val integrityFailure: ErrorKind? = null,
    val skippedUnverified: Boolean = false,
    val incompleteListing: Boolean = false,
) {
    val summary: String
        get() = buildList {
            if (incompleteListing) add(SmbErrors.message(ErrorKind.FTP_LIST_INCOMPLETE))
            else if (skippedUnverified) add(SmbErrors.message(ErrorKind.FTP_SYNC_INCOMPLETE))
            add(L.n(downloaded, "bajado" to "downloaded", "bajados" to "downloaded")); add(L.n(uploaded, "subido" to "uploaded", "subidos" to "uploaded"))
            if (conflicts.isNotEmpty()) add(L.t("${conflicts.size} en conflicto (sin tocar)", "${conflicts.size} in conflict (left untouched)"))
            if (errors.isNotEmpty()) add(L.n(errors.size, "error" to "error", "errores" to "errors"))
        }.joinToString(" · ")
}

/**
 * Folder synchronisation. Changes are detected against the state saved after the previous run (sizes and dates of
 * both sides), so dates do not have to be writable on either side. Deletions are never propagated, and a file
 * changed on both sides since the last run is left alone and reported as a conflict: a sync can add or update
 * files but never destroys data.
 */
class SyncEngine(
    private val remote: RemoteSession,
    private val local: LocalTree,
    private val mode: SyncMode,
    /** JSON from the previous run (or null). */
    private val previousState: String?,
    private val progress: (String) -> Boolean = { true },
) {
    private val ftp = remote.conn.protocol == Protocol.FTP || remote.conn.protocol == Protocol.FTPS
    private val state = mutableMapOf<String, SyncedFile>()
    // A lost RNTO reply leaves the prior baseline intact. Reconcile this path before another write.
    private val pendingRenames = mutableSetOf<String>()
    private var restored = false
    private var context: String? = null

    private var report = SyncReport()

    /** State to keep for the next run. */
    fun state(): String = JsonObject(mapOf(
        "version" to JsonPrimitive(1),
        "context" to JsonPrimitive(context.orEmpty()),
        // Keep older readers conservative if this state is opened after a downgrade.
        "revalidateUnknown" to JsonPrimitive(true),
        "files" to JsonObject(state.mapValues { (_, f) ->
            JsonArray(listOf(f.remoteSize, f.remoteModified, f.localSize, f.localModified).map { JsonPrimitive(it) })
        }),
    ) + if (pendingRenames.isEmpty()) emptyMap() else mapOf(
        "pendingRenames" to JsonArray(pendingRenames.map { JsonPrimitive(it) })
    )).toString()

    private fun restore(expectedContext: String) {
        val saved = previousState ?: return
        val decoded = runCatching {
            require(!local.stateIdentity.isNullOrBlank())
            val obj = Json.parseToJsonElement(saved).jsonObject
            val version = obj.getValue("version").jsonPrimitive
            require(!version.isString && version.intOrNull == 1)
            val savedContext = obj.getValue("context").jsonPrimitive
            require(savedContext.isString && savedContext.content == expectedContext)
            val pending = obj.getValue("revalidateUnknown").jsonPrimitive
            require(!pending.isString)
            requireNotNull(pending.booleanOrNull)
            val files = obj.getValue("files").jsonObject.mapValues { (path, value) ->
                // Keep legacy FTP keys inert. A blocked display name is never used to open a path.
                require(path.isNotEmpty() && Paths.normalize(path) == path && path.split('/').all { segment ->
                    Paths.isValidName(segment) || ftp && segment.none { it.code < 32 }
                })
                val a = value.jsonArray
                require(a.size == 4 && a.all { !it.jsonPrimitive.isString })
                val n = a.map { it.jsonPrimitive.long }
                require(n.all { it >= 0 })
                SyncedFile(n[0], n[1], n[2], n[3])
            }
            val uncertain = obj["pendingRenames"]?.jsonArray.orEmpty().map {
                val path = it.jsonPrimitive.content
                require(it.jsonPrimitive.isString && path.isNotEmpty() && Paths.normalize(path) == path && path.split('/').all(Paths::isValidName))
                path
            }
            files to uncertain
        }.getOrNull()
        if (decoded != null) {
            state.putAll(decoded.first)
            pendingRenames.addAll(decoded.second)
        }
    }

    private fun identity(remoteRoot: String): String {
        val c = remote.conn
        val fields = listOf(local.stateIdentity.orEmpty(), c.id, c.protocol.key, c.host, c.port.toString(),
            c.share, Paths.normalize(c.path), c.domain, c.username, c.encrypt.toString(), c.hostKey, remoteRoot)
        val bytes = JsonArray(fields.map { JsonPrimitive(it) }).toString().toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /** @param remoteRoot folder on the server, relative to the connection root. */
    fun run(remoteRoot: String): SyncReport {
        val root = Paths.normalize(remoteRoot)
        val nextContext = identity(root)
        if (!restored) {
            restore(nextContext)
            restored = true
        } else if (context != nextContext) {
            state.clear()
            pendingRenames.clear()
        }
        context = nextContext
        report = SyncReport()
        try {
            walk(root, "")
        } catch (e: SmbError) {
            if (!ftp || !unverified(e.kind)) throw e
            report = report.copy(errors = listOf(e.userMessage), integrityFailure = ErrorKind.FTP_SYNC_INCOMPLETE, skippedUnverified = true)
        }
        return report
    }

    private fun unverified(kind: ErrorKind?) =
        kind == ErrorKind.FTP_LINK || kind == ErrorKind.FTP_UNVERIFIED || kind == ErrorKind.FTP_NAME_UNSUPPORTED

    private fun walk(remoteDir: String, rel: String) {
        if (!progress(rel.ifEmpty { "/" })) throw java.util.concurrent.CancellationException("cancelado")
        val listing = try { remote.list(remoteDir) } catch (e: SmbError) {
            if (!ftp && e.kind == ErrorKind.NOT_FOUND && mode != SyncMode.DOWNLOAD) emptyList() else throw e
        }
        val incomplete = listing is IncompleteListing
        if (incomplete) report = report.copy(
            errors = report.errors + SmbErrors.message(ErrorKind.FTP_LIST_INCOMPLETE),
            integrityFailure = ErrorKind.FTP_SYNC_INCOMPLETE, skippedUnverified = true, incompleteListing = true,
        )
        val remoteItems = listing.associateBy { it.name }
        val localItems = (if (rel.isEmpty() || local.stat(rel) != null) local.list(rel) else emptyList()).associateBy { it.name }

        for (name in (remoteItems.keys + localItems.keys).toSortedSet()) {
            val r = remoteItems[name]
            val l = localItems[name]
            if (incomplete && (r == null || l == null)) continue
            val relPath = if (rel.isEmpty()) name else "$rel/$name"
            val remotePath = Paths.join(remoteDir, name)
            try {
                if (ftp && !Paths.isValidName(name)) throw SmbErrors.of(ErrorKind.FTP_NAME_UNSUPPORTED, "Unsupported sync name")
                r?.typeProblem?.let { throw SmbErrors.of(it, "Unverified sync item") }
                when {
                    (r?.isDirectory == true) || (l?.isDirectory == true) -> {
                        if (r != null && !r.isDirectory || l != null && !l.isDirectory) { conflict(relPath); continue }
                        if (r == null && mode == SyncMode.DOWNLOAD) continue
                        if (l == null && mode == SyncMode.UPLOAD) continue
                        if (r == null) { remote.mkdir(remotePath); report = report.copy(folders = report.folders + 1) }
                        if (l == null) { local.mkdir(relPath); report = report.copy(folders = report.folders + 1) }
                        walk(remotePath, relPath)
                    }
                    else -> file(relPath, remotePath, r, l)
                }
            } catch (c: java.util.concurrent.CancellationException) {
                throw c
            } catch (e: Exception) {
                val detail = if (e is LocalReplacementException) e.message.orEmpty() else SmbErrors.map(e).userMessage
                val kind = (e as? SmbError)?.kind
                if (kind == ErrorKind.FTP_RENAME_UNCERTAIN) pendingRenames += relPath
                report = report.copy(errors = report.errors + "$relPath: $detail",
                    skippedUnverified = report.skippedUnverified || unverified(kind),
                    integrityFailure = when (kind) {
                        ErrorKind.FTP_LINK, ErrorKind.FTP_UNVERIFIED, ErrorKind.FTP_NAME_UNSUPPORTED -> ErrorKind.FTP_SYNC_INCOMPLETE
                        ErrorKind.SIZE_UNAVAILABLE, ErrorKind.SIZE_MISMATCH,
                        ErrorKind.FTP_RENAME_UNCERTAIN, ErrorKind.FTP_UNSAFE_TARGET, ErrorKind.FTP_TRANSFER_INTERRUPTED -> kind
                        else -> report.integrityFailure
                    })
            }
        }
    }

    private fun file(rel: String, remotePath: String, listed: RemoteEntry?, l: LocalTree.Item?) {
        // LIST may be stale or omit the size, even if its timestamp still matches the baseline.
        val r = if (ftp && listed != null) remote.statListed(listed) else listed
        val s = state[rel]
        // A previous client could have accepted a truncated transfer. Neither side is authoritative.
        if (ftp && (rel in pendingRenames || s != null && s.remoteSize != s.localSize)) {
            if (r != null && l != null && !r.isDirectory && r.size >= 0 && r.size == l.size && sameContents(rel, remotePath)) {
                remember(rel, r, l)
                pendingRenames.remove(rel)
                return
            }
            conflict(rel)
            if (report.integrityFailure == null) report = report.copy(integrityFailure = ErrorKind.SYNC_CONFLICT)
            return
        }
        if (ftp && r != null && r.isDirectory) throw SmbErrors.of(ErrorKind.FTP_UNSAFE_TARGET, "FTP entry changed")
        if (ftp && r != null && r.size < 0 && (mode != SyncMode.UPLOAD || l != null)) {
            throw SmbErrors.of(ErrorKind.SIZE_UNAVAILABLE, "FTP SIZE unavailable")
        }
        if (s == null && r != null && l != null) {
            // Without a verified baseline, neither existing copy can override the other.
            if (r.size == l.size && sameContents(rel, remotePath)) remember(rel, r, l) else conflict(rel)
            return
        }
        val remoteChanged = r != null && (s == null || r.size != s.remoteSize || r.modifiedMillis != s.remoteModified)
        val localChanged = l != null && (s == null || l.size != s.localSize || l.modified != s.localModified)
        val down = r != null && mode != SyncMode.UPLOAD && (l == null || remoteChanged)
        val up = l != null && mode != SyncMode.DOWNLOAD && (r == null || localChanged)
        when {
            remoteChanged && localChanged -> {
                conflict(rel)
            }
            down -> {
                if (!progress(rel)) throw java.util.concurrent.CancellationException("cancelado")
                val expected = if (ftp) checkNotNull(r).size else null
                local.replaceChecked(rel, expected) { out ->
                    val copied = remote.download(remotePath, out) { _, _ -> progress(rel) }
                    if (expected != null) verifyCopySize(expected, copied)
                    if (!progress(rel)) throw java.util.concurrent.CancellationException("cancelado")
                }
                val saved = local.stat(rel)
                if (expected != null) verifyCopySize(expected, saved?.size)
                remember(rel, remote.stat(remotePath), saved ?: return)
                report = report.copy(downloaded = report.downloaded + 1)
            }
            up -> {
                if (!progress(rel)) throw java.util.concurrent.CancellationException("cancelado")
                val source = checkNotNull(l)
                val copied = local.open(rel).use { inp ->
                    remote.upload(remotePath, inp, source.size, overwrite = r != null, progress = { _, _ -> progress(rel) })
                }
                if (ftp) verifyCopySize(source.size, copied)
                remember(rel, remote.stat(remotePath), source)
                report = report.copy(uploaded = report.uploaded + 1)
            }
        }
    }

    /** Compare in bounded memory; any read failure/cancellation escapes without recording a baseline. */
    private fun sameContents(rel: String, remotePath: String): Boolean {
        fun checkProgress() {
            if (!progress(rel)) throw java.util.concurrent.CancellationException("cancelado")
        }
        val remoteHash = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(b: Int) { checkProgress(); remoteHash.update(b.toByte()) }
            override fun write(b: ByteArray, off: Int, len: Int) { checkProgress(); remoteHash.update(b, off, len) }
        }
        sink.use { remote.download(remotePath, it) { _, _ -> progress(rel) } }
        checkProgress()
        val localHash = MessageDigest.getInstance("SHA-256")
        local.open(rel).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkProgress()
                val count = input.read(buffer)
                if (count < 0) break
                localHash.update(buffer, 0, count)
            }
        }
        checkProgress()
        return MessageDigest.isEqual(remoteHash.digest(), localHash.digest())
    }

    private fun remember(rel: String, r: RemoteEntry, l: LocalTree.Item) {
        if (ftp) verifyCopySize(l.size, r.size)
        state[rel] = SyncedFile(r.size, r.modifiedMillis, l.size, l.modified)
    }

    private fun conflict(rel: String) { report = report.copy(conflicts = report.conflicts + rel) }
}
