package app.shareon.data

import android.content.Context
import app.shareon.core.KnownHosts

/** SSH host keys trusted on first use, one per host:port. Not secret, but must survive restarts. */
class KnownHostsStore(context: Context) : KnownHosts {
    private val prefs = context.getSharedPreferences("known_hosts", Context.MODE_PRIVATE)
    override fun get(hostPort: String): String? = prefs.getString(hostPort, null)
    override fun put(hostPort: String, fingerprint: String) { prefs.edit().putString(hostPort, fingerprint).apply() }
    fun forget(hostPort: String) { prefs.edit().remove(hostPort).apply() }
}
