package app.shareon.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address

/** An SMB server announced on the local network. */
data class FoundServer(val name: String, val host: String, val port: Int)

/**
 * Finds SMB servers on the local network through mDNS / DNS-SD (`_smb._tcp`), which NAS (Synology, QNAP,
 * TrueNAS...), Macs and Samba with Avahi announce. Windows PCs usually do not, so the user can still type the
 * address by hand. No permission is needed beyond INTERNET.
 */
class ServerDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())

    private val _servers = MutableStateFlow<List<FoundServer>>(emptyList())
    val servers: StateFlow<List<FoundServer>> = _servers.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private var listener: NsdManager.DiscoveryListener? = null
    /** Older Android versions resolve one service at a time: queue them. */
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun start(timeoutMillis: Long = 12_000) {
        stop()
        _servers.value = emptyList()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { _searching.value = true }
            override fun onDiscoveryStopped(serviceType: String) { _searching.value = false }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { _searching.value = false; listener = null }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { _searching.value = false }
            override fun onServiceFound(info: NsdServiceInfo) { main.post { pending += info; resolveNext() } }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        listener = l
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { listener = null; _searching.value = false; return }
        main.postDelayed(::stop, timeoutMillis)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        pending.clear()
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        _searching.value = false
    }

    private fun resolveNext() {
        if (resolving) return
        val info = pending.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")   // registerServiceInfoCallback (API 34) adds nothing for a one-shot lookup
        runCatching {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) { main.post { resolving = false; resolveNext() } }
                override fun onServiceResolved(si: NsdServiceInfo) { main.post { add(si); resolving = false; resolveNext() } }
            })
        }.onFailure { resolving = false; resolveNext() }
    }

    private fun add(si: NsdServiceInfo) {
        val addresses = if (Build.VERSION.SDK_INT >= 34) si.hostAddresses else listOfNotNull(@Suppress("DEPRECATION") si.host)
        // Prefer IPv4: link-local IPv6 needs a scope id that users cannot type.
        val addr = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull() ?: return
        val host = addr.hostAddress ?: return
        val server = FoundServer(si.serviceName, host, si.port.takeIf { it in 1..65535 } ?: 445)
        if (_servers.value.none { it.host == server.host }) _servers.value = (_servers.value + server).sortedBy { it.name.lowercase() }
    }

    private companion object { const val SERVICE_TYPE = "_smb._tcp." }
}
