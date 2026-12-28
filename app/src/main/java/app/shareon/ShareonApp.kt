package app.shareon

import app.shareon.core.L
import app.shareon.core.allowsProfileCa
import app.shareon.core.profileTrustFor
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.StrictMode
import android.security.KeyChain
import androidx.core.content.ContextCompat
import app.shareon.core.Credentials
import app.shareon.core.SmbConnection
import app.shareon.core.TokenStore
import app.shareon.core.SmbErrors
import app.shareon.core.ErrorKind
import app.shareon.data.SecretTokenStore
import app.shareon.data.Auditor
import app.shareon.data.CloudAuth
import app.shareon.data.KnownHostsStore
import app.shareon.data.LocalStore
import app.shareon.data.ManagedConfigSource
import app.shareon.data.OfflineStore
import app.shareon.data.SecretStore
import app.shareon.data.ServerDiscovery
import app.shareon.data.SessionManager
import app.shareon.sync.SyncJobs
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.security.Security
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ConnectionCleanupStatus(val pending: Int = 0, val failed: Int = 0)

open class ShareonApp : Application() {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupStates = mutableMapOf<String, Int>()
    private val credentialGenerations = mutableMapOf<String, Long>()
    private val _cleanupStatus = MutableStateFlow(ConnectionCleanupStatus())
    val cleanupStatus = _cleanupStatus.asStateFlow()
    lateinit var config: ManagedConfigSource; private set
    lateinit var secrets: SecretStore; private set
    lateinit var local: LocalStore; private set
    lateinit var offline: OfflineStore; private set
    lateinit var sessions: SessionManager; private set
    lateinit var discovery: ServerDiscovery; private set
    lateinit var knownHosts: KnownHostsStore; private set
    lateinit var syncJobs: SyncJobs; private set
    lateinit var cloud: CloudAuth; private set
    lateinit var auditor: Auditor; private set

    /** Copies downloaded for in-app preview. Wiped on every start so documents do not linger on disk. */
    val previewDir: File get() = File(cacheDir, "preview")

    private lateinit var startupPreviewCleanup: Job

    // A new preview or export must not be deleted by the previous session's cleanup.
    internal suspend fun awaitPreviewCleanup() = startupPreviewCleanup.join()

    protected open fun clearStartupPreviews() {
        previewDir.deleteRecursively()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())
        }
        L.es = java.util.Locale.getDefault().language == "es"
        // Android ships a stripped "BC" provider; sshj (SFTP) needs the full BouncyCastle one for its key exchanges.
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        config = ManagedConfigSource(this).also { it.start() }
        secrets = SecretStore(this)
        local = LocalStore(this)
        offline = OfflineStore(File(filesDir, "offline"))
        knownHosts = KnownHostsStore(this)
        sessions = SessionManager(::credentialsFor, knownHosts, rejection = { connectionRejection(it) },
            allowsProfileCa = { config.state.value.allowsProfileCa(it) })
        ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == KeyChain.ACTION_TRUST_STORE_CHANGED) sessions.invalidateProfileTrust()
            }
        }, IntentFilter(KeyChain.ACTION_TRUST_STORE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        discovery = ServerDiscovery(this)
        syncJobs = SyncJobs(this)
        cloud = CloudAuth(this, secrets, policy = { config.state.value.policy }, storeFactory = ::credentialStore)
        auditor = Auditor(this)
        // Every managed configuration (first one included): audit on/off, CONFIG_APPLIED event, state for the MDM.
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            config.state.collect { state ->
                sessions.revalidate()
                state.removedIds.forEach(::purgeConnectionData)
                auditor.onConfig(state)
            }
        }
        startupPreviewCleanup = cleanupScope.launch { clearStartupPreviews() }
    }

    /** Managed password wins; otherwise the one the user typed (Keystore). */
    fun passwordFor(c: SmbConnection): String? = c.password?.takeIf { it.isNotEmpty() } ?: secrets.get(c.id)

    /** SSH private key: the MDM one wins, otherwise the one the user imported (kept in the Keystore). */
    fun keyFor(c: SmbConnection): String? = c.privateKey?.takeIf { it.isNotBlank() } ?: secrets.get(keyId(c.id))

    fun credentialsFor(c: SmbConnection) = Credentials(
        passwordFor(c), keyFor(c), accessTokens = cloud.tokensFor(c),
        profileTrust = config.state.value.profileTrustFor(c),
    )

    /** The connection as the user sees it (managed, with local edits when unlocked, or the user's own), for background work. */
    fun connectionById(id: String): SmbConnection? {
        val m = config.state.value
        if (id in m.removedIds || cleanupOutstanding(id)) return null
        val user = local.userConnections.value.firstOrNull { it.id == id }
        m.connections.firstOrNull { it.id == id }?.let { mc ->
            // A managed entry blocked by policy (e.g. MD5 pin) stays itself: a local override must not replace it.
            if (m.policy.lockConnections || m.policy.rejection(mc) != null) return mc
            if (id in local.hidden.value) return null
            return user?.copy(managed = true, password = mc.password, privateKey = mc.privateKey) ?: mc
        }
        return user?.takeIf { m.policy.allowUserConnections }
    }

    /** Always evaluates current restrictions; cached sessions must not outlive policy or managed removal. */
    fun connectionRejection(c: SmbConnection, requireCurrent: Boolean = true): String? {
        val state = config.state.value
        if (c.id in state.removedIds) return L.t("La conexión ha sido retirada por tu empresa.", "Your organization has retired this connection.")
        if (cleanupOutstanding(c.id)) return L.t("La limpieza de esta conexión está pendiente; revisa Diagnóstico.", "Connection cleanup is outstanding; check Diagnostics.")
        state.policy.rejection(c)?.let { return it }
        if (!c.managed && !state.policy.allowUserConnections) return L.t("Tu empresa no permite conexiones propias.", "Your organization doesn't allow user connections.")
        val current = connectionById(c.id)
        if (requireCurrent && current != c) return L.t("La configuración de la conexión ha cambiado; vuelve a abrirla.", "Connection configuration changed; reopen it.")
        return null
    }

    @Synchronized private fun cleanupState(id: String, state: Int?) {
        if (state == null) cleanupStates.remove(id) else cleanupStates[id] = state
        _cleanupStatus.value = ConnectionCleanupStatus(cleanupStates.values.count { it == 0 }, cleanupStates.values.count { it == 1 })
    }

    @Synchronized private fun cleanupOutstanding(id: String) = id in cleanupStates
    @Synchronized fun credentialGeneration(id: String) = credentialGenerations[id] ?: 0L
    @Synchronized fun invalidateCredentials(id: String) { credentialGenerations[id] = credentialGeneration(id) + 1 }
    @Synchronized fun <T> withCurrentCredential(id: String, generation: Long, operation: () -> T): T {
        if (generation != credentialGeneration(id) || id in config.state.value.removedIds || cleanupOutstanding(id)) {
            throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "Connection credentials were retired")
        }
        return operation()
    }

    private fun credentialStore(id: String): TokenStore {
        val generation = credentialGeneration(id)
        val key = SecretTokenStore.key(id)
        return object : TokenStore {
            override fun get(): String? = runCatching { withCurrentCredential(id, generation) { secrets.get(key) } }.getOrNull()
            override fun put(value: String?) { withCurrentCredential(id, generation) { if (value == null) secrets.remove(key) else secrets.put(key, value) } }
        }
    }

    @Synchronized private fun beginCleanup(id: String): Boolean {
        if (cleanupStates[id] == 0) return false
        invalidateCredentials(id)
        cleanupState(id, 0)
        return true
    }

    /** Shared by MDM retirement and manual removal. No ViewModel lifetime is required. */
    fun purgeConnectionData(id: String) {
        if (!beginCleanup(id)) return
        cleanupScope.launch {
            var failed = false
            fun attempt(block: () -> Unit) { if (runCatching(block).isFailure) failed = true }
            attempt { sessions.close(id) }
            attempt { secrets.remove(id); secrets.remove(keyId(id)); cloud.signOut(id) }
            attempt { local.delete(id) }
            attempt { syncJobs.removeForConnection(id) }
            attempt { check(offline.deleteConnection(id)) }
            attempt {
                val folder = File(previewDir, OfflineStore.safe(id))
                check(!folder.exists() || folder.deleteRecursively())
            }
            cleanupState(id, if (failed) 1 else null)
        }
    }

    companion object { fun keyId(connId: String) = "$connId#key" }
}
