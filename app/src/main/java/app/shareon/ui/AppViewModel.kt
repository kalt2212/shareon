package app.shareon.ui

import app.shareon.core.L
import app.shareon.core.verifyCopySize
import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.shareon.ShareonApp
import app.shareon.core.Credentials
import app.shareon.core.profileTrustFor
import app.shareon.core.allowsProfileCa
import app.shareon.core.DiagReport
import app.shareon.core.Diagnostics
import app.shareon.core.ErrorKind
import app.shareon.core.IncompleteListing
import app.shareon.core.ManagedState
import app.shareon.core.Paths
import app.shareon.core.Policy
import app.shareon.core.Protocol
import app.shareon.core.RemoteEntry
import app.shareon.core.SmbConnection
import app.shareon.core.SmbError
import app.shareon.core.SmbErrors
import app.shareon.core.SortOrder
import app.shareon.core.sorted
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.DownloadFolder
import app.shareon.data.ManagedConfigSource
import app.shareon.data.OfflineFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.shareon.data.SafeFiles
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** A connection as shown in S01, with what the user may do with it. */
data class ConnectionItem(val conn: SmbConnection, val editable: Boolean, val deletable: Boolean, val locked: Boolean)

sealed interface Screen {
    data object Connections : Screen
    data class Browser(val connId: String, val path: String) : Screen
    data class Preview(val connId: String?, val remotePath: String, val file: File) : Screen
    data class Editor(val existingId: String?, val credentialEpoch: Long? = null, val draftId: String? = null) : Screen
    data object Diagnostics : Screen
    data object Offline : Screen
    data object Syncs : Screen
}

data class BrowserState(
    val connId: String = "",
    val path: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val loading: Boolean = false,
    val error: SmbError? = null,
    val query: String = "",
    val sort: SortOrder = SortOrder.NAME,
    val descending: Boolean = false,
    /** Paths marked in this folder (ADR-121). */
    val selected: Set<String> = emptySet(),
) {
    /** The marked entries still in the folder; the browser is in selection mode while there is any. */
    val selection: List<RemoteEntry>
        get() = if (selected.isEmpty()) emptyList() else entries.filter { it.path in selected }

    val visible: List<RemoteEntry>
        get() = entries.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }.sorted(sort, descending)
}

data class PasswordPrompt(val conn: SmbConnection, val error: String? = null, val credentialEpoch: Long = 0, val then: () -> Unit)
data class Transfer(
    val label: String, val done: Long, val total: Long, val cancel: (() -> Unit)? = null,
    /** Text of the [cancel] button when it does something other than stopping the current item; null is «Cancel». */
    val cancelLabel: String? = null,
    /** What the user should know meanwhile, for example that this step can't be stopped. */
    val note: String? = null,
)
data class Notice(
    val title: String, val message: String, val showDiagnostics: Boolean = false,
    /** Optional main action (e.g. "Sign in") shown instead of OK. */
    val actionLabel: String? = null, val action: (() -> Unit)? = null,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val a = app as ShareonApp
    private val io = Dispatchers.IO

    /**
     * Runs [block] on the IO dispatcher and wraps failures in a Result, but lets coroutine cancellation
     * propagate (runCatching would swallow it and turn "screen closed" into an error dialog).
     */
    private suspend fun <T> ioResult(block: suspend () -> T): Result<T> = withContext(io) {
        try { Result.success(block()) } catch (c: CancellationException) { throw c } catch (e: Exception) { Result.failure(e) }
    }

    /** Progress callback that also stops the transfer as soon as the calling coroutine is cancelled. */
    private suspend fun progressFor(label: String, stop: AtomicBoolean? = null): (Long, Long) -> Boolean {
        val job = coroutineContext[Job]
        val cancel: (() -> Unit)? = if (stop == null) null else { { stop.set(true) } }
        return { d, t -> _transfer.value = Transfer(label, d, t, cancel); job?.isActive != false && stop?.get() != true }
    }

    val managed: StateFlow<ManagedState> = a.config.state
    val policy: Policy get() = managed.value.policy

    val connections: StateFlow<List<ConnectionItem>> =
        combine(a.config.state, a.local.userConnections, a.local.hidden) { m, user, hidden -> merge(m, user, hidden) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, merge(a.config.state.value, a.local.userConnections.value, a.local.hidden.value))

    val favorites = a.local.favorites

    private val _stack = MutableStateFlow<List<Screen>>(listOf(Screen.Connections))
    val stack: StateFlow<List<Screen>> = _stack.asStateFlow()

    private val _browser = MutableStateFlow(
        BrowserState(sort = runCatching { SortOrder.valueOf(a.local.sortOrder) }.getOrDefault(SortOrder.NAME), descending = a.local.sortDescending)
    )
    val browser: StateFlow<BrowserState> = _browser.asStateFlow()

    private val _prompt = MutableStateFlow<PasswordPrompt?>(null)
    val prompt: StateFlow<PasswordPrompt?> = _prompt.asStateFlow()

    private val _transfer = MutableStateFlow<Transfer?>(null)
    val transfer: StateFlow<Transfer?> = _transfer.asStateFlow()

    private val _notice = MutableStateFlow<Notice?>(null)
    val notice: StateFlow<Notice?> = _notice.asStateFlow()

    class SnackbarMessage(val text: String, val savedCopy: SavedCopy? = null)
    private val _toast = MutableStateFlow<SnackbarMessage?>(null)
    val toast: StateFlow<SnackbarMessage?> = _toast.asStateFlow()

    private val _savedCopyToOpen = MutableStateFlow<SavedCopy?>(null)
    val savedCopyToOpen: StateFlow<SavedCopy?> = _savedCopyToOpen.asStateFlow()
    fun consumeSavedCopy(copy: SavedCopy) { _savedCopyToOpen.compareAndSet(copy, null) }

    private val _diag = MutableStateFlow<Map<String, DiagReport?>>(emptyMap())
    /** Diagnostics per connection id; a null value means "running". */
    val diag: StateFlow<Map<String, DiagReport?>> = _diag.asStateFlow()

    private val _offline = MutableStateFlow<List<OfflineFile>>(emptyList())
    val offline: StateFlow<List<OfflineFile>> = _offline.asStateFlow()

    /** One-shot requests the Activity must carry out (they need an Activity context). */
    sealed interface Effect {
        data class OpenExternal(val file: File, val name: String) : Effect
        data class Share(val file: File, val name: String) : Effect
        /** Opens the provider's sign-in page in the browser. */
        data class OpenUrl(val url: String, val oauthAttempt: Long? = null) : Effect
        /** Google Drive: Play services authorization (may show Google's consent screen). */
        data class GoogleAuthorize(val attemptId: String, val email: String?) : Effect
        /** Asks once for the phone folder that receives a group of downloads. */
        data object PickDownloadFolder : Effect
    }
    private val _effect = MutableStateFlow<Effect?>(null)
    val effect: StateFlow<Effect?> = _effect.asStateFlow()
    fun consumeEffect(handled: Effect) {
        _effect.compareAndSet(handled, null)
    }

    /** True when the app must be unlocked with biometrics/PIN: forced by the MDM or chosen by the user. */
    val lockEnabled: StateFlow<Boolean> =
        combine(a.config.state, a.local.appLock) { m, user -> m.policy.requireAppLock || user }
            .stateIn(viewModelScope, SharingStarted.Eagerly, policy.requireAppLock || a.local.appLock.value)
    val userAppLock: StateFlow<Boolean> = a.local.appLock

    private val _locked = MutableStateFlow(lockEnabled.value)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()
    private var lockGeneration = 0

    private val _accounts = MutableStateFlow<Map<String, String>>(emptyMap())
    val accounts: StateFlow<Map<String, String>> = _accounts.asStateFlow()
    private var pendingGoogle: Pair<SmbConnection, () -> Unit>? = null
    private var pendingGoogleEpoch = 0L
    private var pendingGoogleStore: app.shareon.core.TokenStore? = null
    private val oauthMonitor = Any()
    private val oauthInstance = UUID.randomUUID().toString()
    @Volatile private var oauthSequence = 0L
    private var pendingGoogleId: String? = null
    @Volatile private var redirectReceiver: app.shareon.data.LoopbackRedirect? = null
    @Volatile private var oauthRequest: app.shareon.core.cloud.OAuthRequest? = null
    private var signingIn: Job? = null
    private var signingInConnId: String? = null

    init {
        // reload emits while holding config; never cancel a request inline under that monitor.
        viewModelScope.launch(Dispatchers.Main) {
            a.config.state.collect { onConfigChanged(it) }
        }
    }

    // ---- config ---------------------------------------------------------------------------

    private fun merge(m: ManagedState, user: List<SmbConnection>, hidden: Set<String>): List<ConnectionItem> {
        val p = m.policy
        val managedIds = m.connections.map { it.id }.toSet()
        val overrides = user.filter { it.id in managedIds }.associateBy { it.id }
        val managedItems = m.connections
            .filter { p.lockConnections || it.id !in hidden }
            .map { mc ->
                // A managed entry blocked by policy (e.g. MD5 pin) is shown blocked, never replaced by a local override.
                val c = if (!p.lockConnections && p.rejection(mc) == null) overrides[mc.id]?.copy(managed = true, password = mc.password, privateKey = mc.privateKey) ?: mc else mc
                ConnectionItem(c, editable = !p.lockConnections && p.rejection(mc) == null, deletable = !p.lockConnections, locked = p.lockConnections)
            }
        val userItems = if (!p.allowUserConnections) emptyList() else
            user.filter { it.id !in managedIds && it.id !in m.removedIds }.map { ConnectionItem(it, editable = true, deletable = true, locked = false) }
        return managedItems + userItems
    }

    private fun onConfigChanged(m: ManagedState) {
        val v = m.policy.configVersion
        val last = a.local.lastConfigVersion
        if (v.isNotEmpty() && v != last) {
            if (last != null) {
                // New config version: forget typed passwords of managed connections so they are asked again.
                a.secrets.removeAll(m.connections.map { it.id })
                a.sessions.closeAll()
            }
            a.local.lastConfigVersion = v
        }
        if (m.policy.requireAppLock && _stack.value.size == 1 && !unlockedOnce) lockApp()
        _prompt.value?.let { if (it.conn.id in m.removedIds || it.credentialEpoch != a.credentialGeneration(it.conn.id)) _prompt.value = null }
        pendingGoogle?.let { if (it.first.id in m.removedIds || pendingGoogleEpoch != a.credentialGeneration(it.first.id)) { pendingGoogle = null; pendingGoogleStore = null; _effect.value = null } }
        if (signingInConnId in m.removedIds) cancelSignIn()
        _accounts.value = _accounts.value - m.removedIds
        // If the connection being browsed disappeared, go back to the list.
        val ids = merge(m, a.local.userConnections.value, a.local.hidden.value).filter { m.policy.rejection(it.conn) == null }.map { it.conn.id }.toSet()
        if (_browser.value.connId !in ids) {
            loadGeneration++
            _browser.value = _browser.value.copy(entries = emptyList(), loading = false, error = null, selected = emptySet())
        }
        _stack.value = _stack.value.filter { s ->
            when (s) {
                is Screen.Browser -> s.connId in ids
                is Screen.Preview -> s.connId == null || s.connId in ids
                is Screen.Editor -> {
                    val owner = s.existingId ?: s.draftId
                    owner != null && owner !in m.removedIds && s.credentialEpoch == a.credentialGeneration(owner) &&
                        (if (s.existingId == null) m.policy.allowUserConnections else s.existingId in ids)
                }
                else -> true
            }
        }.ifEmpty { listOf(Screen.Connections) }
    }

    fun connection(id: String): SmbConnection? = connections.value.firstOrNull { it.conn.id == id }?.conn

    // ---- app lock ---------------------------------------------------------------------------

    private var unlockedOnce = false
    fun onUnlocked() { unlockedOnce = true; _locked.value = false }
    fun onBackgrounded() {
        if (lockEnabled.value) lockApp() else cancelSavedCopyOpen()
    }

    private fun lockApp() {
        if (_locked.value) return
        lockGeneration++
        cancelSavedCopyOpen()
        _locked.value = true
    }

    internal fun savedCopyUnlockCheck(): () -> Boolean {
        val generation = lockGeneration
        return { !_locked.value && lockGeneration == generation }
    }

    /** The caller checks first that the device has a screen lock, otherwise the user could lock themselves out. */
    fun setAppLock(on: Boolean) {
        a.local.setAppLock(on)
        toast(if (on) L.t("Bloqueo activado: se pedirá huella o PIN al abrir la app", "Lock on: fingerprint or PIN will be required to open the app") else L.t("Bloqueo desactivado", "Lock off"))
    }

    // ---- navigation -------------------------------------------------------------------------

    fun push(s: Screen) {
        val screen = if (s is Screen.Editor) {
            val owner = s.existingId ?: s.draftId ?: "user-${UUID.randomUUID()}"
            s.copy(credentialEpoch = s.credentialEpoch ?: a.credentialGeneration(owner), draftId = if (s.existingId == null) owner else null)
        } else s
        _stack.value = _stack.value + screen
    }

    /** @return false when there is nothing to pop (let the system finish the activity). */
    fun back(): Boolean {
        val top = _stack.value.last()
        if (top is Screen.Browser && _browser.value.selection.isNotEmpty()) { clearSelection(); return true }
        if (top is Screen.Browser) {
            val conn = connection(top.connId)
            if (conn != null && Paths.normalize(top.path).isNotEmpty()) {
                val up = Paths.parent(top.path)
                _stack.value = _stack.value.dropLast(1) + Screen.Browser(top.connId, up)
                load(top.connId, up); return true
            }
        }
        if (top is Screen.Editor) cancelSignIn()
        if (_stack.value.size <= 1) return false
        _stack.value = _stack.value.dropLast(1)
        (_stack.value.last() as? Screen.Browser)?.let { load(it.connId, it.path) }
        return true
    }

    fun openConnection(conn: SmbConnection) {
        if (conn.protocol.isCloud && !a.cloud.isAvailable(conn.protocol)) { _notice.value = cloudUnavailable(conn.protocol); return }
        if (conn.protocol.isCloud && !a.cloud.isSignedIn(conn.id)) { askSignIn(conn) { openAllowed(conn) }; return }
        policy.rejection(conn)?.let { _notice.value = Notice(L.t("No se puede abrir", "Can't open"), it); return }
        withPassword(conn) { openAllowed(conn) }
    }

    private fun openAllowed(conn: SmbConnection) {
        pendingConnect = conn.id
        _stack.value = listOf(Screen.Connections, Screen.Browser(conn.id, conn.path))
        load(conn.id, conn.path)
    }

    fun openFolder(entry: RemoteEntry) {
        val top = _stack.value.last() as? Screen.Browser ?: return
        _stack.value = _stack.value.dropLast(1) + Screen.Browser(top.connId, entry.path)
        load(top.connId, entry.path)
    }

    fun goToPath(path: String) {
        val top = _stack.value.last() as? Screen.Browser ?: return
        _stack.value = _stack.value.dropLast(1) + Screen.Browser(top.connId, path)
        load(top.connId, path)
    }

    // ---- passwords ----------------------------------------------------------------------------

    /** SFTP with a key needs no password (an encrypted key asks for its passphrase when opening fails). */
    private fun needsPassword(c: SmbConnection) =
        c.protocol.usesPassword && c.username.isNotEmpty() && a.passwordFor(c).isNullOrEmpty() && a.keyFor(c).isNullOrBlank()

    private fun withPassword(conn: SmbConnection, then: () -> Unit) {
        if (needsPassword(conn)) _prompt.value = PasswordPrompt(conn, credentialEpoch = a.credentialGeneration(conn.id), then = then) else then()
    }

    fun submitPassword(pw: String) {
        val p = _prompt.value ?: return
        _prompt.value = null
        runCatching { a.withCurrentCredential(p.conn.id, p.credentialEpoch) { a.secrets.put(p.conn.id, pw) } }
            .onSuccess { p.then() }.onFailure { fail(it) }
    }

    fun dismissPrompt() { _prompt.value = null }

    /** SFTP: forget the remembered host key (after the admin really changed it). */
    fun forgetHostKey(conn: SmbConnection) {
        a.knownHosts.forget("${conn.host}:${conn.port}"); a.sessions.close(conn.id); toast(L.t("Huella del servidor olvidada", "Server fingerprint forgotten"))
    }

    fun forgetPassword(conn: SmbConnection) {
        a.secrets.remove(conn.id); a.sessions.close(conn.id); toast(L.t("Contraseña olvidada", "Password forgotten"))
    }

    // ---- browsing -----------------------------------------------------------------------------

    fun refresh() { (_stack.value.last() as? Screen.Browser)?.let { load(it.connId, it.path) } }

    private var loadGeneration = 0L

    fun load(connId: String, path: String) {
        val conn = connection(connId) ?: return
        val generation = ++loadGeneration
        val requestedPath = Paths.normalize(path)
        val old = _browser.value
        val sameFolder = old.connId == connId && old.path == requestedPath
        _browser.value = old.copy(connId = connId, path = requestedPath, loading = true,
            error = old.error?.takeIf { sameFolder && it.kind == ErrorKind.FTP_LIST_INCOMPLETE },
            entries = if (sameFolder) old.entries else emptyList(),
            query = if (old.path == requestedPath) old.query else "",
            selected = if (sameFolder) old.selected else emptySet())
        viewModelScope.launch {
            val r = ioResult { a.sessions.use(conn) { it.list(path) } }
            // A completed request owns neither a newer folder nor a changed connection/configuration.
            if ((_stack.value.lastOrNull() as? Screen.Browser)?.connId != connId ||
                generation != loadGeneration || _browser.value.connId != connId ||
                _browser.value.path != requestedPath || a.connectionById(connId) != conn) return@launch
            val first = pendingConnect == connId
            if (first) pendingConnect = null
            r.onSuccess { list ->
                if (first) audit(AuditAction.CONNECT, AuditOutcome.SUCCESS, conn, path)
                val warning = if (list is IncompleteListing) SmbErrors.of(ErrorKind.FTP_LIST_INCOMPLETE, "Unreadable FTP row") else null
                _browser.value = _browser.value.copy(entries = list, loading = false, error = warning)
            }
            r.onFailure { t ->
                val e = SmbErrors.map(t)
                // Do not leave an old FTP listing actionable after access to the folder was lost.
                if (conn.protocol == Protocol.FTP || conn.protocol == Protocol.FTPS) {
                    _browser.value = _browser.value.copy(entries = emptyList())
                }
                if (e.kind in setOf(ErrorKind.AUTH_FAILED, ErrorKind.NO_PASSWORD, ErrorKind.BAD_KEY, ErrorKind.NEEDS_SIGN_IN))
                    audit(AuditAction.LOGIN_FAILED, AuditOutcome.FAILURE, conn, path, detail = e.kind.name)
                else if (first) audit(AuditAction.CONNECT, AuditOutcome.FAILURE, conn, path, detail = e.kind.name)
                // Wrong password, or an encrypted SSH key that needs (another) passphrase: ask again.
                if (e.kind == ErrorKind.NEEDS_SIGN_IN && conn.protocol.isCloud) {
                    _browser.value = _browser.value.copy(loading = false, error = e)
                    askSignIn(conn) { load(connId, path) }
                } else if (e.kind in setOf(ErrorKind.AUTH_FAILED, ErrorKind.NO_PASSWORD, ErrorKind.BAD_KEY) && !conn.hasManagedPassword) {
                    a.secrets.remove(conn.id); a.sessions.close(conn.id)
                    _browser.value = _browser.value.copy(loading = false, error = e)
                    _prompt.value = PasswordPrompt(conn, e.userMessage, a.credentialGeneration(conn.id)) { load(connId, path) }
                } else _browser.value = _browser.value.copy(loading = false, error = e)
            }
        }
    }

    fun setQuery(q: String) { _browser.value = _browser.value.copy(query = q) }

    fun setSort(order: SortOrder) {
        val desc = if (order == _browser.value.sort) !_browser.value.descending else order != SortOrder.NAME
        a.local.sortOrder = order.name; a.local.sortDescending = desc
        _browser.value = _browser.value.copy(sort = order, descending = desc)
    }

    fun toggleSelected(entry: RemoteEntry) {
        val s = _browser.value
        _browser.value = s.copy(selected = if (entry.path in s.selected) s.selected - entry.path else s.selected + entry.path)
    }

    fun select(entries: List<RemoteEntry>) { _browser.value = _browser.value.copy(selected = entries.map { it.path }.toSet()) }

    fun clearSelection() { _browser.value = _browser.value.copy(selected = emptySet()) }

    fun toggleFavorite(connId: String, path: String) = a.local.toggleFavorite(connId, path)
    fun isFavorite(set: Set<String>, connId: String, path: String) = a.local.favoriteKey(connId, path) in set

    /** Favourites of a connection as (path) list. */
    fun favoritesOf(set: Set<String>, connId: String) = set.filter { it.startsWith("$connId|") }.map { it.substringAfter('|') }.sorted()

    // ---- file actions ---------------------------------------------------------------------------

    private fun currentConn(): SmbConnection? = connection(_browser.value.connId)

    private suspend fun previewFile(connId: String, path: String): File {
        a.awaitPreviewCleanup()
        return SafeFiles.under(File(a.previewDir, app.shareon.data.OfflineStore.safe(connId)), path)
    }

    /** [targetOf] is evaluated inside the Result so an invalid local path becomes an error, not a crash. */
    private suspend fun download(
        conn: SmbConnection, entry: RemoteEntry, position: String = "", stop: AtomicBoolean? = null, targetOf: suspend () -> File,
    ): Result<File> {
        val progress = progressFor(L.t("Descargando ${entry.name}", "Downloading ${entry.name}") + position, stop)
        return ioResult {
            val target = targetOf()
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            try {
                a.sessions.use(conn) { s ->
                    // A reconnect starts a new transfer, so discard bytes from the failed attempt.
                    val copied = part.outputStream().use { out -> s.download(entry.path, out, progress) }
                    if (conn.protocol == Protocol.FTP || conn.protocol == Protocol.FTPS) {
                        verifyCopySize(copied, part.length())
                    }
                }
                // Same-directory rename preserves the existing copy if publication fails.
                check(part.renameTo(target)) { L.t("No se puede guardar ${target.name}", "Can't save ${target.name}") }
                target
            } finally {
                part.delete(); _transfer.value = null
            }
        }
    }

    fun openFile(entry: RemoteEntry) {
        val conn = currentConn() ?: return
        viewModelScope.launch {
            download(conn, entry) { previewFile(conn.id, entry.path) }
                .onSuccess { f -> audit(AuditAction.OPEN, AuditOutcome.SUCCESS, conn, entry.path, size = f.length()); push(Screen.Preview(conn.id, entry.path, f)) }
                .onFailure { audit(AuditAction.OPEN, AuditOutcome.FAILURE, conn, entry.path, detail = detailOf(it)); fail(it) }
        }
    }

    fun openOffline(f: OfflineFile) = push(Screen.Preview(null, f.remotePath, f.file))

    fun requestExternalOpen(file: File, name: String) {
        val config = a.config.auditSnapshot()
        if (!config.state.policy.allowExport) {
            auditPreview(AuditAction.EXPORT_OPEN_WITH, AuditOutcome.BLOCKED, file, "allow_export=false", config)
            toast(L.t("Tu empresa no permite abrir archivos en otras apps", "Your organization doesn't allow opening files in other apps")); return
        }
        auditPreview(AuditAction.EXPORT_OPEN_WITH, AuditOutcome.SUCCESS, file)
        _effect.value = Effect.OpenExternal(file, name)
    }

    fun share(entry: RemoteEntry) {
        val config = a.config.auditSnapshot()
        if (!config.state.policy.allowExport) {
            audit(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, path = entry.path, detail = "allow_export=false", captured = config)
            toast(BLOCKED)
            return
        }
        val conn = currentConn() ?: return
        viewModelScope.launch {
            download(conn, entry) { previewFile(conn.id, entry.path) }
                .onSuccess { audit(AuditAction.EXPORT_SHARE, AuditOutcome.SUCCESS, conn, entry.path, size = it.length()); _effect.value = Effect.Share(it, entry.name) }
                .onFailure { audit(AuditAction.EXPORT_SHARE, AuditOutcome.FAILURE, conn, entry.path, detail = detailOf(it)); fail(it) }
        }
    }

    private data class StagedExport(val conn: SmbConnection, val entry: RemoteEntry, val file: File, val hash: ByteArray)
    private var pendingExport: StagedExport? = null
    private var exportInProgress = false
    private val _exportDestination = MutableStateFlow<String?>(null)
    val exportDestination = _exportDestination.asStateFlow()

    fun claimExportDestination(name: String): Boolean = _exportDestination.compareAndSet(name, null)

    /** Stage and verify the source before asking Android to create a destination. */
    fun downloadTo(entry: RemoteEntry, target: Uri? = null) {
        if (exportInProgress || pendingExport != null || groupInProgress) return
        val config = a.config.auditSnapshot()
        if (!config.state.policy.allowExport) {
            audit(AuditAction.EXPORT_SAVE, AuditOutcome.BLOCKED, path = entry.path, detail = "allow_export=false", captured = config)
            toast(BLOCKED)
            return
        }
        val conn = currentConn() ?: return
        exportInProgress = true
        viewModelScope.launch {
            var temporary: File? = null
            var writing = false
            try {
                val staged = stageExport(conn, entry) { temporary = it }
                if (target == null) {
                    pendingExport = staged
                    temporary = null
                    _exportDestination.value = entry.name
                } else {
                    writing = true
                    saveStagedExport(staged, target)
                }
            } catch (cancelled: CancellationException) {
                if (!writing) auditExportCancelled(conn, entry, target?.authority.orEmpty())
                throw cancelled
            } catch (error: Exception) {
                audit(AuditAction.EXPORT_SAVE, AuditOutcome.FAILURE, conn, entry.path, target?.authority.orEmpty(), detail = detailOf(error))
                fail(error)
            } finally {
                exportInProgress = false
                _transfer.value = null
                withContext(NonCancellable + io) { temporary?.delete() }
            }
        }
    }

    /** Fetches and verifies the source. [onTemporary] receives the staging file, which the caller must delete. */
    private suspend fun stageExport(
        conn: SmbConnection, entry: RemoteEntry, position: String = "", stop: AtomicBoolean? = null, onTemporary: (File) -> Unit,
    ): StagedExport {
        val downloaded = download(conn, entry, position, stop) {
            previewFile(conn.id, "export-${UUID.randomUUID()}.tmp").also(onTemporary)
        }.getOrThrow()
        val hash = withContext(io) {
            checkExport(conn)
            downloaded.inputStream().use { input -> exportHash(input, downloaded.length()) { stop?.get() != true } }
        }
        return StagedExport(conn, entry, downloaded, hash)
    }

    /** An export that was started and then cancelled is recorded like any other that didn't finish. */
    private fun auditExportCancelled(conn: SmbConnection, entry: RemoteEntry, target: String, detail: String = "cancelled") =
        audit(AuditAction.EXPORT_SAVE, AuditOutcome.FAILURE, conn, entry.path, target, detail = detail)

    fun finishDownloadTo(target: Uri?) {
        val staged = pendingExport ?: return
        _exportDestination.value = null
        pendingExport = null
        exportInProgress = true
        viewModelScope.launch {
            try {
                if (target != null) saveStagedExport(staged, target)
            } finally {
                exportInProgress = false
                _transfer.value = null
                withContext(NonCancellable + io) { staged.file.delete() }
            }
        }
    }

    /** Writes [staged] to [target], verifies it and records the audit event (cancellation too), for one download or for each of a group. */
    private suspend fun writeStagedExport(staged: StagedExport, target: Uri, position: String = "", stop: AtomicBoolean? = null): Result<Unit> {
        val (conn, entry, file, hash) = staged
        val cr = getApplication<Application>().contentResolver
        val progress = progressFor(L.t("Guardando ${entry.name}", "Saving ${entry.name}") + position, stop)
        var cancelDetail = "cancelled"
        val result = try {
            ioResult { writeExport(cr, target, conn, file, hash, progress) { cancelDetail = it.name } }
        } catch (cancelled: CancellationException) {
            auditExportCancelled(conn, entry, target.authority.orEmpty(), cancelDetail)
            throw cancelled
        }
        return result
            .onSuccess { audit(AuditAction.EXPORT_SAVE, AuditOutcome.SUCCESS, conn, entry.path, target.authority.orEmpty(), file.length()) }
            .onFailure { audit(AuditAction.EXPORT_SAVE, AuditOutcome.FAILURE, conn, entry.path, target.authority.orEmpty(), detail = detailOf(it)) }
    }

    private suspend fun saveStagedExport(staged: StagedExport, target: Uri) {
        val cr = getApplication<Application>().contentResolver
        writeStagedExport(staged, target)
            .onSuccess {
                val name = withContext(io) { confirmedName(cr, target) }
                val message = if (name != null) L.t("Descargado: $name", "Downloaded: $name")
                    else L.t("Descarga completada", "Download complete")
                _toast.value = SnackbarMessage(message, SavedCopy(target, name))
            }
            .onFailure { fail(it) }
    }

    private suspend fun exportHash(input: InputStream, expectedSize: Long, proceed: () -> Boolean): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var size = 0L
        while (true) {
            coroutineContext.ensureActive()
            if (!proceed()) throw CancellationException("Stopped by the user")
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            if (size > expectedSize) verifyCopySize(expectedSize, size)
            digest.update(buffer, 0, count)
        }
        verifyCopySize(expectedSize, size)
        return digest.digest()
    }

    private fun documentSize(cr: ContentResolver, target: Uri): Long? = runCatching {
        cr.query(target, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (column < 0 || !cursor.moveToFirst() || cursor.isNull(column)) null
            else cursor.getLong(column).takeIf { it >= 0 }
        }
    }.getOrNull()

    private fun checkExport(conn: SmbConnection) {
        if (a.config.reloadExportPolicy() != true || a.connectionRejection(conn) != null) {
            throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "Export no longer authorized")
        }
    }

    /**
     * Stops with a CancellationException as soon as [progress] returns false. [onCancelled] then says how the
     * document was left, unless nothing had been written to it.
     */
    private suspend fun writeExport(
        cr: ContentResolver, target: Uri, conn: SmbConnection, file: File,
        hash: ByteArray, progress: (Long, Long) -> Boolean, onCancelled: (ErrorKind) -> Unit,
    ) {
        val total = file.length()
        fun report(done: Long) { if (!progress(done, total)) throw CancellationException("Stopped by the user") }
        report(0)
        coroutineContext.ensureActive()
        val emptyBefore = documentSize(cr, target) == 0L
        file.inputStream().use { input ->
            val output = try {
                checkExport(conn)
                coroutineContext.ensureActive()
                cr.openOutputStream(target, "wt") ?: throw java.io.IOException("No document stream")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw SmbError(SmbErrors.map(error).kind, L.t(
                    "No se pudo guardar el archivo. ShareOn no escribió en el documento seleccionado.",
                    "The file couldn’t be saved. ShareOn didn’t write to the selected document.",
                ), "Export stopped before writing")
            }
            try {
                output.use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        checkExport(conn)
                        coroutineContext.ensureActive()
                        out.write(buffer, 0, count)
                        copied += count
                        report(copied)
                    }
                    verifyCopySize(total, copied)
                }
                checkExport(conn)
                // Providers can misreport size or preserve an old tail after accepting "wt".
                val actual = cr.openInputStream(target)?.use { exportHash(it, total) { progress(total, total) } }
                if (actual == null || !actual.contentEquals(hash)) throw java.io.IOException("Export could not be verified")
                checkExport(conn)
                report(total)
                coroutineContext.ensureActive()
            } catch (failure: Exception) {
                // Even after revocation, discard corporate bytes. Never delete a provider document.
                val cleared = runCatching {
                    cr.openOutputStream(target, "wt")?.use { } != null &&
                        cr.openInputStream(target)?.use { it.read() == -1 } == true
                }.getOrDefault(false)
                val kind = when {
                    !cleared -> ErrorKind.EXPORT_INCOMPLETE
                    emptyBefore -> ErrorKind.EXPORT_EMPTY
                    else -> ErrorKind.EXPORT_CLEARED
                }
                if (failure is CancellationException) {
                    onCancelled(kind)
                    throw failure
                }
                throw SmbErrors.of(kind, "Export interrupted")
            }
        }
    }

    /** Final name the document provider confirms for [uri]; null when it doesn't say. Never throws. */
    private fun confirmedName(cr: ContentResolver, uri: Uri): String? = runCatching {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { Paths.safeFileName(it, "") }?.takeIf { it.isNotEmpty() }

    fun shareLocal(file: File, name: String) {
        val config = a.config.auditSnapshot()
        if (!config.state.policy.allowExport) {
            auditPreview(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, file, "allow_export=false", config)
            toast(BLOCKED)
            return
        }
        auditPreview(AuditAction.EXPORT_SHARE, AuditOutcome.SUCCESS, file)
        _effect.value = Effect.Share(file, name)
    }

    fun saveOffline(entry: RemoteEntry) {
        val conn = currentConn() ?: return
        viewModelScope.launch {
            download(conn, entry) { a.offline.fileFor(conn.id, entry.path) }
                .onSuccess { audit(AuditAction.SAVE_OFFLINE, AuditOutcome.SUCCESS, conn, entry.path, size = it.length()); toast(L.t("Guardado sin conexión: ${entry.name}", "Saved offline: ${entry.name}")) }
                .onFailure { audit(AuditAction.SAVE_OFFLINE, AuditOutcome.FAILURE, conn, entry.path, detail = detailOf(it)); fail(it) }
        }
    }

    fun isOffline(connId: String, path: String) = a.offline.has(connId, path)   // cheap stat; never throws

    fun mkdir(name: String) = mutate(L.t("Carpeta creada", "Folder created"), policy.allowCreateFolder, AuditAction.CREATE_FOLDER, Paths.join(_browser.value.path, name)) { s -> s.mkdir(Paths.join(_browser.value.path, validName(name))) }

    fun rename(entry: RemoteEntry, newName: String) = mutate(L.t("Renombrado", "Renamed"), policy.allowRename, AuditAction.RENAME, entry.path, Paths.join(Paths.parent(entry.path), newName)) { s -> s.rename(entry.path, validName(newName)) }

    /**
     * Only an FTP folder is emptied by us file by file, asking before each one. Everything else is a plain delete
     * that runs to its end once sent.
     */
    private fun stopsMidway(conn: SmbConnection, entry: RemoteEntry) =
        entry.isDirectory && conn.protocol in setOf(Protocol.FTP, Protocol.FTPS)

    fun delete(entry: RemoteEntry) = mutate(L.t("Eliminado: ${entry.name}", "Deleted: ${entry.name}"), policy.allowDelete, AuditAction.DELETE, entry.path) { session ->
        if (!stopsMidway(session.conn, entry)) {
            session.delete(entry)
        } else {
            val stop = java.util.concurrent.atomic.AtomicBoolean()
            val status = Transfer(L.t("Comprobando y borrando carpeta", "Checking and deleting folder"), 0, -1, cancel = { stop.set(true) })
            _transfer.value = status
            try {
                session.deleteTree(entry) { !stop.get() && viewModelScope.isActive }
            } finally { _transfer.compareAndSet(status, null) }
        }
    }

    fun upload(uris: List<Uri>) {
        val conn = currentConn() ?: return
        val dir = _browser.value.path
        if (!policy.allowUpload || conn.readOnly) {
            audit(AuditAction.UPLOAD, AuditOutcome.BLOCKED, conn, dir, detail = if (conn.readOnly) "read_only" else "allow_upload=false"); toast(BLOCKED); return
        }
        val cr = getApplication<Application>().contentResolver
        viewModelScope.launch {
            var ok = 0
            val taken = _browser.value.entries.map { it.name.lowercase() }.toMutableSet()
            for (uri in uris) {
                val (rawName, size) = withContext(io) {
                    runCatching {
                        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) -1L else c.getLong(1)) else null
                        }
                    }.getOrNull() ?: (null to -1L)
                }
                // The display name comes from another app: never trust it as a path.
                val name = Paths.safeFileName(rawName, L.t("archivo-${System.currentTimeMillis()}", "file-${System.currentTimeMillis()}"))
                val unique = uniqueName(name, taken).also { taken += it.lowercase() }
                val progress = progressFor(L.t("Subiendo $unique", "Uploading $unique"))
                val r = try {
                    ioResult {
                        a.sessions.use(conn) { s ->
                            // Document streams need not support reset: reopen at byte zero for every attempt.
                            val input = cr.openInputStream(uri) ?: error(L.t("No se puede leer el archivo seleccionado", "Can't read the selected file"))
                            input.use { inp -> s.upload(Paths.join(dir, unique), inp, size, progress = progress) }
                        }
                    }
                } finally { _transfer.value = null }
                r.onSuccess { ok++; audit(AuditAction.UPLOAD, AuditOutcome.SUCCESS, conn, Paths.join(dir, unique), size = it) }
                    .onFailure { audit(AuditAction.UPLOAD, AuditOutcome.FAILURE, conn, Paths.join(dir, unique), detail = detailOf(it)); fail(it); return@launch }
            }
            toast(if (ok == 1) L.t("Archivo subido", "File uploaded") else L.t("$ok archivos subidos", "$ok files uploaded"))
            refresh()
        }
    }

    // ---- several files at once (ADR-121) ----------------------------------------------------------

    private var groupInProgress = false

    /**
     * Runs [step] on each entry, one after another, and sums up what happened. One file failing does not stop the
     * rest, but losing the server or its credentials does: every other file would fail (or time out) the same way.
     * [step] throws CancellationException when Cancel interrupted that entry, which it has already audited.
     * [remark] adds a last line to the summary.
     */
    private fun runGroup(
        entries: List<RemoteEntry>, allDone: String, title: String, doneLabel: String, failedLabel: String,
        remark: () -> String? = { null },
        step: suspend (entry: RemoteEntry, position: String, stop: AtomicBoolean) -> Result<Unit>,
    ) {
        groupInProgress = true
        clearSelection()
        viewModelScope.launch {
            val stop = AtomicBoolean()
            var done = 0
            val failed = mutableListOf<String>()
            try {
                for ((i, entry) in entries.withIndex()) {
                    if (stop.get()) break
                    val position = if (entries.size == 1) "" else L.t(" (${i + 1} de ${entries.size})", " (${i + 1} of ${entries.size})")
                    val result = try { step(entry, position, stop) } catch (c: CancellationException) {
                        // Either this screen is gone (rethrown here) or the user pressed Cancel.
                        coroutineContext.ensureActive()
                        failed += "• ${entry.name}: " + L.t("Cancelado", "Cancelled")
                        break
                    }
                    result.onSuccess { done++ }.onFailure {
                        failed += "• ${entry.name}: ${reasonOf(it)}"
                        if (SmbErrors.map(it).kind in CONNECTION_ERRORS) stop.set(true)
                    }
                }
            } finally {
                groupInProgress = false
                _transfer.value = null
            }
            val untried = entries.size - done - failed.size
            if (done == entries.size) toast(allDone)
            else _notice.value = Notice(title, listOfNotNull(
                L.t("$doneLabel: $done de ${entries.size}.", "$doneLabel: $done of ${entries.size}."),
                if (failed.isEmpty()) null else "$failedLabel:\n" + failed.joinToString("\n"),
                if (untried == 0) null else L.t("Sin intentar: $untried.", "Not attempted: $untried."),
                remark(),
            ).joinToString("\n\n"))
            refresh()
        }
    }

    private fun busy(): Boolean {
        val busy = groupInProgress || exportInProgress || pendingExport != null
        if (busy) toast(L.t("Espera a que termine la operación en curso", "Wait for the current operation to finish"))
        return busy
    }

    /** Deletes [entries]. Policy and audit work file by file, exactly as in [delete]. */
    fun deleteAll(entries: List<RemoteEntry>) {
        val conn = currentConn() ?: return
        if (entries.isEmpty() || busy()) return
        /** Audits the attempt and returns true when the policy, read again for each file, forbids it. */
        fun blocked(entry: RemoteEntry): Boolean {
            val readOnly = (connection(conn.id) ?: conn).readOnly
            if (!readOnly && policy.allowDelete) return false
            audit(AuditAction.DELETE, AuditOutcome.BLOCKED, conn, entry.path, detail = if (readOnly) "read_only" else "policy")
            return true
        }
        if (conn.readOnly || !policy.allowDelete) { entries.forEach(::blocked); toast(BLOCKED); return }
        var unstoppable: String? = null
        runGroup(
            entries,
            allDone = if (entries.size == 1) L.t("1 elemento eliminado", "1 item deleted") else L.t("${entries.size} elementos eliminados", "${entries.size} items deleted"),
            title = L.t("No se ha eliminado todo", "Not everything was deleted"),
            doneLabel = L.t("Eliminados", "Deleted"), failedLabel = L.t("No se han podido eliminar", "Couldn't delete"),
            remark = { unstoppable?.let { L.t("«$it» ya se estaba borrando y se ha eliminado con todo su contenido.", "“$it” was already being deleted and is gone with everything inside.") } },
        ) { entry, position, stop ->
            if (blocked(entry)) return@runGroup Result.failure(IllegalStateException(BLOCKED))
            val label = L.t("Eliminando ${entry.name}", "Deleting ${entry.name}") + position
            _transfer.value = when {
                stopsMidway(conn, entry) -> Transfer(label, 0, -1, cancel = { stop.set(true) })
                else -> {
                    // The session deletes it in one call that nothing interrupts: only the entries after it can be spared.
                    val note = if (entry.isDirectory) L.t("Una carpeta que ya se está borrando no se puede detener.", "A folder that is already being deleted can't be stopped.") else null
                    val status = Transfer(label, 0, -1, note = note)
                    if (entry === entries.last()) status else {
                        lateinit var offered: Transfer
                        offered = status.copy(cancelLabel = L.t("No borrar el resto", "Don't delete the rest"), cancel = {
                            stop.set(true)
                            _transfer.compareAndSet(offered, status.copy(note = L.t("Se detendrá al terminar este elemento.", "It will stop after this item.")))
                        })
                        offered
                    }
                }
            }
            ioResult { a.sessions.use(conn) { s -> s.deleteTree(entry) { !stop.get() && viewModelScope.isActive } } }
                .onSuccess { if (stop.get() && entry.isDirectory && !stopsMidway(conn, entry)) unstoppable = entry.name }
                .onSuccess { audit(AuditAction.DELETE, AuditOutcome.SUCCESS, conn, entry.path) }
                .onFailure { audit(AuditAction.DELETE, AuditOutcome.FAILURE, conn, entry.path, detail = detailOf(it)) }
        }
    }

    private var pendingDownloads: Pair<SmbConnection, List<RemoteEntry>>? = null

    /** Audits the attempt and returns true when the company forbids taking files out of the app. */
    private fun exportBlocked(conn: SmbConnection, entry: RemoteEntry): Boolean {
        val config = a.config.auditSnapshot()
        if (config.state.policy.allowExport) return false
        audit(AuditAction.EXPORT_SAVE, AuditOutcome.BLOCKED, conn, entry.path, detail = "allow_export=false", captured = config)
        return true
    }

    /** Asks for a phone folder; [finishDownloadAll] continues. Folders can't be downloaded. */
    fun downloadAll(entries: List<RemoteEntry>) {
        val conn = currentConn() ?: return
        if (entries.isEmpty() || entries.any { it.isDirectory } || busy()) return
        if (!policy.allowExport) { entries.forEach { exportBlocked(conn, it) }; toast(BLOCKED); return }
        pendingDownloads = conn to entries
        _effect.value = Effect.PickDownloadFolder
    }

    /** [tree] is null when the user cancelled the picker: the files stay marked. */
    fun finishDownloadAll(tree: Uri?) {
        val (conn, entries) = pendingDownloads ?: return
        pendingDownloads = null
        if (tree == null || busy()) return
        if (!policy.allowExport) { entries.forEach { exportBlocked(conn, it) }; toast(BLOCKED); return }
        val folder = DownloadFolder(getApplication<Application>().contentResolver, tree)
        var taken: MutableSet<String>? = null
        runGroup(
            entries,
            allDone = if (entries.size == 1) L.t("1 archivo descargado", "1 file downloaded") else L.t("${entries.size} archivos descargados", "${entries.size} files downloaded"),
            title = L.t("No se ha descargado todo", "Not everything was downloaded"),
            doneLabel = L.t("Descargados", "Downloaded"), failedLabel = L.t("No se han podido descargar", "Couldn't download"),
        ) { entry, position, stop ->
            if (exportBlocked(conn, entry)) return@runGroup Result.failure(IllegalStateException(BLOCKED))
            var temporary: File? = null
            var created: Uri? = null
            var writing = false
            var saved = false
            try {
                val staged = stageExport(conn, entry, position, stop) { temporary = it }
                val target = withContext(io) {
                    val names = taken ?: folder.takenNames().also { taken = it }
                    val name = uniqueName(Paths.safeFileName(entry.name), names)
                    folder.create(name).also { created = it; names += name.lowercase() }
                }
                writing = true
                writeStagedExport(staged, target, position, stop).also { saved = it.isSuccess }
            } catch (cancelled: CancellationException) {
                if (!writing) auditExportCancelled(conn, entry, tree.authority.orEmpty())
                throw cancelled
            } catch (error: Exception) {
                audit(AuditAction.EXPORT_SAVE, AuditOutcome.FAILURE, conn, entry.path, tree.authority.orEmpty(), detail = detailOf(error))
                Result.failure(error)
            } finally {
                withContext(NonCancellable + io) {
                    temporary?.delete()
                    if (!saved) created?.let(folder::discard)
                }
            }
        }
    }

    private fun validName(n: String): String = Paths.requireValidName(n)

    private fun uniqueName(name: String, taken: Set<String>): String {
        if (name.lowercase() !in taken) return name
        val base = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "")
        var i = 1
        while (true) {
            val c = if (ext.isEmpty() || base.isEmpty() || base == name) "$name ($i)" else "$base ($i).$ext"
            if (c.lowercase() !in taken) return c
            i++
        }
    }

    /**
     * Server-side change. The MDM policy is checked here, in the layer that talks to the server, and not only
     * by hiding buttons: a stale screen, a race with a config push or a future entry point cannot bypass it.
     */
    private fun mutate(
        done: String, allowedByPolicy: Boolean, action: AuditAction, path: String, target: String = "",
        block: (app.shareon.core.RemoteSession) -> Unit,
    ) {
        val conn = currentConn() ?: return
        if (conn.readOnly || !allowedByPolicy) {
            audit(action, AuditOutcome.BLOCKED, conn, path, target, detail = if (conn.readOnly) "read_only" else "policy"); toast(BLOCKED); return
        }
        viewModelScope.launch {
            ioResult { a.sessions.use(conn, block) }
                .onSuccess { audit(action, AuditOutcome.SUCCESS, conn, path, target); toast(done); refresh() }
                .onFailure { audit(action, AuditOutcome.FAILURE, conn, path, target, detail = detailOf(it)); fail(it) }
        }
    }

    // ---- audit (SIEM) ----------------------------------------------------------------------------

    /** Connection id whose first listing is the CONNECT event. */
    private var pendingConnect: String? = null

    private fun audit(
        action: AuditAction, outcome: AuditOutcome, conn: SmbConnection? = currentConn(),
        path: String = "", target: String = "", size: Long = -1, detail: String = "",
        captured: ManagedConfigSource.AuditSnapshot = a.config.auditSnapshot(),
    ) = a.auditor.record(action, outcome, conn, path, target, size, detail, captured)

    /** Export from the preview screen: the file is a local copy, the event names the remote one it came from. */
    private fun auditPreview(
        action: AuditAction, outcome: AuditOutcome, file: File, detail: String = "",
        captured: ManagedConfigSource.AuditSnapshot = a.config.auditSnapshot(),
    ) {
        val p = _stack.value.lastOrNull() as? Screen.Preview
        audit(action, outcome, p?.connId?.let(::connection), p?.remotePath ?: file.name,
            size = file.length(), detail = detail, captured = captured)
    }

    val auditStatus = a.auditor.status
    val cleanupStatus = a.cleanupStatus

    /** Diagnostics: deliver the queued events now and say how it went. */
    fun sendAuditNow() {
        viewModelScope.launch {
            val r = withContext(io) { a.auditor.flushNow() }
            toast(r.userSummary())
        }
    }

    private fun detailOf(t: Throwable): String = SmbErrors.map(t).kind.name

    /** Why one file of a group failed. Our own checks carry their message; the rest goes through [SmbErrors]. */
    private fun reasonOf(t: Throwable): String =
        if (t is IllegalArgumentException || t is IllegalStateException) SmbErrors.scrub(t.message ?: L.t("Dato no válido", "Invalid value"))
        else SmbErrors.map(t).userMessage

    private fun fail(t: Throwable) {
        if (t is IllegalArgumentException || t is IllegalStateException) { toast(SmbErrors.scrub(t.message ?: L.t("Dato no válido", "Invalid value"))); return }
        if (t is CancellationException) return
        val e = SmbErrors.map(t)
        _notice.value = Notice(L.t("No se ha podido completar", "Couldn't complete the operation"), e.withSupport(policy.supportMessage), showDiagnostics = true)
    }

    fun dismissNotice() { _notice.value = null }
    fun toast(msg: String) { _toast.value = SnackbarMessage(msg) }
    fun consumeToast(message: SnackbarMessage? = _toast.value): Boolean = _toast.compareAndSet(message, null)

    fun openSavedCopy(message: SnackbarMessage) {
        val copy = message.savedCopy ?: return
        if (consumeToast(message)) _savedCopyToOpen.value = copy
    }

    internal fun cancelSavedCopyOpen() {
        _savedCopyToOpen.value = null
        _toast.value?.takeIf { it.savedCopy != null }?.let { consumeToast(it) }
    }

    // ---- connections (S05) -----------------------------------------------------------------------

    /** [privateKey]: null = keep the stored one, "" = remove it. */
    fun saveConnection(existingId: String?, c: SmbConnection, password: String?, privateKey: String? = null, editorEpoch: Long? = null) {
        val editor = _stack.value.lastOrNull() as? Screen.Editor
        if (editor == null || editorEpoch == null || editor.existingId != existingId || editor.credentialEpoch != editorEpoch) {
            toast(L.t("El editor ha caducado; vuelve a abrir la conexión.", "The editor expired; reopen the connection.")); return
        }
        // New cloud connections already have their id: the sign-in stored the tokens under it.
        val id = existingId ?: c.id.takeIf { it.startsWith("user-") } ?: "user-${UUID.randomUUID()}"
        if ((editor.existingId ?: editor.draftId) != id) { toast(L.t("El editor ha caducado; vuelve a abrirlo.", "The editor expired; reopen it.")); return }
        val conn = c.copy(id = id)
        val saved = runCatching {
            a.withCurrentCredential(id, editorEpoch) {
                a.connectionRejection(conn, requireCurrent = false)?.let { error(it) }
                if (existingId == null && !policy.allowUserConnections) error(BLOCKED)
                if (existingId != null) {
                    val current = a.connectionById(existingId) ?: error(L.t("La conexión ya no está disponible", "The connection is no longer available"))
                    if (current.managed && policy.lockConnections) error(BLOCKED)
                }
                if (!password.isNullOrEmpty()) a.secrets.put(id, password)
                when {
                    privateKey == null -> {}
                    privateKey.isBlank() || conn.protocol != app.shareon.core.Protocol.SFTP -> a.secrets.remove(ShareonApp.keyId(id))
                    else -> a.secrets.put(ShareonApp.keyId(id), privateKey)
                }
                a.local.upsert(conn)
            }
        }
        if (saved.isFailure) { fail(saved.exceptionOrNull()!!); return }
        a.sessions.close(id)
        if (_stack.value.last() is Screen.Editor) _stack.value = _stack.value.dropLast(1)
        toast(L.t("Conexión guardada", "Connection saved"))
    }

    fun deleteConnection(item: ConnectionItem) {
        if (!item.deletable) return
        val id = item.conn.id
        a.purgeConnectionData(id)
        if (item.conn.managed) { a.local.delete(id); a.local.setHidden(id, true) } else a.local.delete(id)
        toast(L.t("Conexión eliminada", "Connection deleted"))
    }

    fun restoreHidden() { a.local.hidden.value.forEach { a.local.setHidden(it, false) } }

    // ---- diagnostics (S06) ----------------------------------------------------------------------

    fun runDiagnostics(conn: SmbConnection, typedPassword: String? = null, typedKey: String? = null) {
        _diag.value = _diag.value + (conn.id to null)
        viewModelScope.launch {
            val r = withContext(io) {
                val password = typedPassword ?: a.passwordFor(conn)
                val trust = a.config.state.value.profileTrustFor(conn)
                val creds = Credentials(password, typedKey ?: a.keyFor(conn), profileTrust = trust)
                Diagnostics.run(conn, password, knownHosts = a.knownHosts, creds = creds) {
                    a.connectionRejection(conn, requireCurrent = false)
                        ?: if (trust != null && !a.config.state.value.allowsProfileCa(conn))
                            L.t("La política TLS ha cambiado.", "TLS policy changed.") else null
                }
            }
            _diag.value = _diag.value + (conn.id to r)
        }
    }

    fun hasStoredPassword(conn: SmbConnection) = conn.hasManagedPassword || a.secrets.has(conn.id)
    fun hasStoredKey(conn: SmbConnection) = !a.keyFor(conn).isNullOrBlank()

    // ---- cloud accounts (Dropbox, Google Drive, OneDrive, Box) ----------------------------------

    /** Account shown for each signed-in connection id (also for an editor draft not saved yet). */

    fun cloudAvailable(p: app.shareon.core.Protocol) = a.cloud.isAvailable(p)
    fun isSignedIn(connId: String) = connId in _accounts.value || a.cloud.isSignedIn(connId)

    private fun cloudUnavailable(p: app.shareon.core.Protocol) = Notice(
        L.t("${p.label} no está disponible", "${p.label} is not available"),
        if (p == app.shareon.core.Protocol.GDRIVE) L.t("Google Drive necesita los servicios de Google Play en este dispositivo.", "Google Drive needs Google Play services on this device.")
        else L.t("Esta versión de la app no tiene configurado el acceso a ${p.label}. Tu empresa puede activarlo desde el MDM.",
            "This build of the app has no ${p.label} access configured. Your company can enable it through the MDM."),
    )

    private fun askSignIn(conn: SmbConnection, then: () -> Unit) {
        _notice.value = Notice(
            L.t("Inicia sesión en ${conn.protocol.label}", "Sign in to ${conn.protocol.label}"),
            L.t("Shareon necesita acceso a tu cuenta de ${conn.protocol.label} para ver tus archivos.",
                "Shareon needs access to your ${conn.protocol.label} account to show your files."),
            actionLabel = L.t("Iniciar sesión", "Sign in"), action = { signIn(conn, then) },
        )
    }

    private val PRIVACY_URL = "https://shareon.securecontacts.app/privacidad"

    /**
     * Browser sign-in. Dropbox/OneDrive/Box: their page opens in the browser and comes back to
     * http://localhost:53682/, where the app is listening. Google Drive: Play services' own screen.
     */
    /** Cancels browser IO and invalidates OS callbacks before another attempt can reuse their state. */
    private fun cancelSignIn() {
        synchronized(oauthMonitor) {
            oauthSequence++
            pendingGoogle = null; pendingGoogleStore = null; pendingGoogleId = null
            if (_effect.value is Effect.GoogleAuthorize || (_effect.value as? Effect.OpenUrl)?.oauthAttempt != null) _effect.value = null
            oauthRequest?.cancel(); oauthRequest = null
            redirectReceiver?.close(); redirectReceiver = null
            signingIn?.cancel(); signingIn = null; signingInConnId = null; _transfer.value = null
        }
    }

    /** OS authorization boundary, also exercised with synthetic callbacks without starting Play services. */
    internal fun prepareGoogleSignIn(conn: SmbConnection, then: () -> Unit): String {
        cancelSignIn()
        val generation = ++oauthSequence
        val id = "$oauthInstance:$generation"
        pendingGoogleId = id
        pendingGoogle = conn to then
        pendingGoogleEpoch = a.credentialGeneration(conn.id)
        pendingGoogleStore = a.cloud.boundStore(conn) { oauthSequence == generation }
        _effect.value = Effect.GoogleAuthorize(id, conn.username.takeIf { '@' in it })
        return id
    }
    fun isGoogleAttemptCurrent(id: String) = pendingGoogle != null && pendingGoogleId == id
    fun isBrowserAttemptCurrent(id: Long) = oauthSequence == id && signingInConnId != null

    fun signIn(conn: SmbConnection, then: () -> Unit = {}) {
        val p = conn.protocol
        a.connectionRejection(conn, requireCurrent = false)?.let { toast(it); return }
        if (!a.cloud.isAvailable(p)) { _notice.value = cloudUnavailable(p); return }
        if (p == app.shareon.core.Protocol.GDRIVE) { prepareGoogleSignIn(conn, then); return }
        val provider = app.shareon.core.cloud.OAuthProvider.of(p) ?: return
        cancelSignIn()
        val attempt = ++oauthSequence
        val credentialEpoch = a.credentialGeneration(conn.id)
        var attemptJob: Job? = null
        val context = a.cloud.authorization(conn) { oauthSequence == attempt && attemptJob?.isActive != false }
        val oauthApp = context.app ?: run { _notice.value = cloudUnavailable(p); return }
        val store = context.store
        signingInConnId = conn.id
        signingIn = viewModelScope.launch {
            val job = coroutineContext[Job]!!
            attemptJob = job
            _transfer.value = Transfer(L.t("Esperando el inicio de sesión en el navegador…", "Waiting for sign-in in the browser…"), 0, -1)
            val r = try {
                ioResult {
                    app.shareon.data.LoopbackRedirect().use { lb ->
                        val req = app.shareon.core.cloud.OAuthFlow.start(provider, oauthApp, lb.redirectUri)
                        try {
                            synchronized(oauthMonitor) {
                                if (!job.isActive || oauthSequence != attempt) throw CancellationException()
                                redirectReceiver = lb; oauthRequest = req
                                _effect.value = Effect.OpenUrl(req.url, attempt)
                            }
                            val params = lb.await(5 * 60_000L, req.state, { job.isActive && oauthSequence == attempt }) { ok -> donePage(ok) }
                            params["error"]?.let { throw SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "OAuth access denied") }
                            job.ensureActive()
                            store.get()
                            app.shareon.core.cloud.OAuthFlow.finish(provider, oauthApp, req, params["code"].orEmpty(), params["state"], store)
                        } finally { req.cancel() }
                    }
                    store.get() // revalidate before the optional account lookup
                    a.cloud.tokensFor(conn)?.let { app.shareon.core.cloud.CloudAccount.name(p, it) }
                }
            } finally {
                if (oauthSequence == attempt) {
                    _transfer.value = null; signingInConnId = null; redirectReceiver = null; oauthRequest = null
                }
            }
            if (oauthSequence != attempt) return@launch
            r.onSuccess { account ->
                runCatching {
                    store.get()
                    a.withCurrentCredential(conn.id, credentialEpoch) { signedIn(conn, account); then() }
                }.onFailure { signInFailed(conn, it) }
            }.onFailure { signInFailed(conn, it) }
        }
    }

    private fun signInFailed(conn: SmbConnection, t: Throwable) {
        if (t is CancellationException) return
        val e = SmbErrors.map(t)
        if (e.kind != ErrorKind.NEEDS_SIGN_IN) { fail(t); return }
        val why = when {
            "timed out" in e.technical -> L.t("No llegó la respuesta del navegador a tiempo.", "The browser didn't come back in time.")
            "denied" in e.technical -> L.t("No se concedió el acceso a Shareon.", "Access to Shareon was not granted.")
            "DEVELOPER" in e.technical || "ApiException: 10" in e.technical ->
                L.t("Esta versión de la app no está registrada en Google para Google Drive.", "This build of the app isn't registered with Google for Google Drive.")
            else -> L.t("No se pudo completar el inicio de sesión.", "Sign-in couldn't be completed.")
        }
        _notice.value = Notice(L.t("Sin acceso a ${conn.protocol.label}", "No access to ${conn.protocol.label}"), why,
            actionLabel = L.t("Reintentar", "Try again"), action = { signIn(conn) })
    }

    /** Called by the activity with Play services' answer. */
    fun onGoogleAuthorized(attemptId: String, token: String?, error: Throwable?) {
        if (!isGoogleAttemptCurrent(attemptId)) return
        val (conn, then) = pendingGoogle ?: return
        val store = pendingGoogleStore ?: return
        val credentialEpoch = pendingGoogleEpoch
        val generation = oauthSequence
        if (token == null) {
            pendingGoogle = null; pendingGoogleStore = null; pendingGoogleId = null
            if (error != null) signInFailed(conn, SmbErrors.of(ErrorKind.NEEDS_SIGN_IN, "Google authorization failed"))
            return
        }
        // Commit while the attempt is still current; clearing it first would also invalidate its store.
        val saved = runCatching { app.shareon.data.GoogleTokens.save(store, token) }
        pendingGoogle = null; pendingGoogleStore = null; pendingGoogleId = null
        if (saved.isFailure) return
        viewModelScope.launch {
            val account = try {
                withContext(io) { a.cloud.tokensFor(conn)?.let { app.shareon.core.cloud.CloudAccount.name(conn.protocol, it) } }
            } catch (c: CancellationException) { throw c } catch (_: Exception) { null }
            coroutineContext.ensureActive()
            if (oauthSequence != generation) return@launch
            if (runCatching { store.get() }.isFailure) return@launch
            runCatching { a.withCurrentCredential(conn.id, credentialEpoch) { signedIn(conn, account); then() } }
        }
    }

    private fun signedIn(conn: SmbConnection, account: String?) {
        a.sessions.close(conn.id)
        _accounts.value = _accounts.value + (conn.id to (account ?: conn.protocol.label))
        // A saved user connection shows the account; managed ones keep what the MDM set.
        if (account != null && !conn.managed && a.local.userConnections.value.any { it.id == conn.id }) a.local.upsert(conn.copy(username = account))
        toast(L.t("Sesión iniciada${account?.let { " como $it" } ?: ""}", "Signed in${account?.let { " as $it" } ?: ""}"))
    }

    fun openPrivacyPolicy() { _effect.value = Effect.OpenUrl(PRIVACY_URL) }

    fun signOut(conn: SmbConnection) {
        if (signingInConnId == conn.id || pendingGoogle?.first?.id == conn.id) cancelSignIn()
        val editor = _stack.value.lastOrNull() as? Screen.Editor
        val ownsEditor = editor != null && (editor.existingId ?: editor.draftId) == conn.id
        val expected = if (ownsEditor) editor!!.credentialEpoch ?: return else a.credentialGeneration(conn.id)
        val signedOut = runCatching {
            a.withCurrentCredential(conn.id, expected) {
                a.invalidateCredentials(conn.id); a.cloud.signOut(conn.id)
                if (ownsEditor && _stack.value.lastOrNull() == editor) {
                    _stack.value = _stack.value.dropLast(1) + editor!!.copy(credentialEpoch = a.credentialGeneration(conn.id))
                }
            }
        }
        if (signedOut.isFailure) { fail(signedOut.exceptionOrNull()!!); return }
        a.sessions.close(conn.id)
        _accounts.value = _accounts.value - conn.id
        toast(L.t("Sesión cerrada", "Signed out"))
    }

    private fun donePage(ok: Boolean) = """<!doctype html><html lang="${if (L.es) "es" else "en"}"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
        <title>Shareon</title></head><body style="font-family:sans-serif;text-align:center;padding:48px 16px;color:#1b1b21">
        <h2 style="color:#4338CA">Shareon</h2><p>${if (ok) L.t("Listo. Ya puedes volver a Shareon.", "Done. You can go back to Shareon.")
        else L.t("No se ha concedido el acceso. Vuelve a Shareon para intentarlo de nuevo.", "Access was not granted. Go back to Shareon to try again.")}</p></body></html>"""

    // ---- folder sync ----------------------------------------------------------------------------

    val syncJobs = a.syncJobs.jobs

    /** Creates a sync job for the folder being browsed and runs it once. */
    fun addSync(tree: Uri, mode: app.shareon.core.SyncMode, periodic: Boolean) {
        val conn = currentConn() ?: return
        val name = androidx.documentfile.provider.DocumentFile.fromTreeUri(getApplication(), tree)?.name ?: L.t("carpeta", "folder")
        runCatching { a.syncJobs.add(conn.id, _browser.value.path, tree, name, mode, periodic) }
            .onSuccess { runSync(it) }.onFailure { fail(it) }
    }

    fun runSync(job: app.shareon.sync.SyncJob) {
        viewModelScope.launch {
            val jobCtx = coroutineContext[Job]
            val r = try {
                ioResult { a.syncJobs.run(a, job) { p -> _transfer.value = Transfer(L.t("Sincronizando $p", "Syncing $p"), 0, -1); jobCtx?.isActive != false } }
            } finally { _transfer.value = null }
            r.onSuccess { rep ->
                _notice.value = Notice(if (rep.skippedUnverified) L.t("Sincronización incompleta", "Sync incomplete")
                    else L.t("Sincronización terminada", "Sync finished"), rep.summary +
                    (if (rep.conflicts.isNotEmpty()) L.t("\n\nEn conflicto (sin tocar):\n", "\n\nIn conflict (left untouched):\n") + rep.conflicts.take(10).joinToString("\n") else "") +
                    (if (rep.errors.isNotEmpty()) L.t("\n\nErrores:\n", "\n\nErrors:\n") + rep.errors.take(10).joinToString("\n") else ""))
                if (_stack.value.last() is Screen.Browser) refresh()
            }.onFailure { t ->
                a.syncJobs.recordFailure(job.id, app.shareon.sync.messageOf(t))
                if (t is IllegalStateException) _notice.value = Notice(L.t("No se puede sincronizar", "Can't sync"), t.message ?: "") else fail(t)
            }
        }
    }

    fun deleteSync(id: String) { a.syncJobs.remove(id); toast(L.t("Sincronización eliminada", "Sync deleted")) }

    // ---- local network discovery ------------------------------------------------------------------

    val discovered = a.discovery.servers
    val discovering = a.discovery.searching
    fun startDiscovery() = a.discovery.start()
    fun stopDiscovery() = a.discovery.stop()

    // ---- offline (S08) ---------------------------------------------------------------------------

    fun refreshOffline() {
        val names = connections.value.associate { it.conn.id.replace(Regex("[^A-Za-z0-9._-]"), "_") to it.conn.name }
        viewModelScope.launch { _offline.value = withContext(io) { a.offline.list(names) } }
    }

    fun deleteOffline(f: OfflineFile) { viewModelScope.launch { withContext(io) { a.offline.delete(f) }; refreshOffline() } }

    /** Sessions are closed on a background thread by SessionManager (closing is network I/O). */
    override fun onCleared() {
        pendingExport?.file?.delete()
        cancelSignIn(); a.discovery.stop(); a.sessions.closeAll()
    }

    private companion object {
        val BLOCKED: String get() = L.t("Tu empresa no permite esta acción", "Your organization doesn't allow this action")
        /** Errors of the server or the account, not of one file. */
        val CONNECTION_ERRORS = setOf(
            ErrorKind.HOST_NOT_FOUND, ErrorKind.PORT_BLOCKED, ErrorKind.DISCONNECTED, ErrorKind.FTP_DELETE_DISCONNECTED,
            ErrorKind.AUTH_FAILED, ErrorKind.NO_PASSWORD, ErrorKind.BAD_KEY, ErrorKind.NEEDS_SIGN_IN,
            ErrorKind.HOST_KEY_MISMATCH, ErrorKind.CERTIFICATE, ErrorKind.ENCRYPTION_UNSUPPORTED,
        )
    }
}
