package app.shareon.data

import android.content.Context
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** User-created connections, local overrides of unlocked managed ones, hidden ids, favourites. */
class LocalStore(context: Context) {
    private val prefs = context.getSharedPreferences("local", Context.MODE_PRIVATE)

    private val _userConnections = MutableStateFlow(loadConnections())
    val userConnections: StateFlow<List<SmbConnection>> = _userConnections.asStateFlow()

    private val _hidden = MutableStateFlow(prefs.getStringSet("hidden", null).orEmpty().toSet())
    val hidden: StateFlow<Set<String>> = _hidden.asStateFlow()

    private val _favorites = MutableStateFlow(prefs.getStringSet("favorites", null).orEmpty().toSet())
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    var lastConfigVersion: String?
        get() = prefs.getString("config_version", null)
        set(v) { prefs.edit().putString("config_version", v).apply() }

    var sortOrder: String
        get() = prefs.getString("sort", null) ?: "NAME"
        set(v) { prefs.edit().putString("sort", v).apply() }

    private val _appLock = MutableStateFlow(prefs.getBoolean("app_lock", false))
    /** App lock chosen by the user (the MDM can also force it with require_app_lock). */
    val appLock: StateFlow<Boolean> = _appLock.asStateFlow()

    fun setAppLock(on: Boolean) { prefs.edit().putBoolean("app_lock", on).apply(); _appLock.value = on }

    var sortDescending: Boolean
        get() = prefs.getBoolean("sort_desc", false)
        set(v) { prefs.edit().putBoolean("sort_desc", v).apply() }

    @Synchronized fun upsert(c: SmbConnection) {
        val list = _userConnections.value.filterNot { it.id == c.id } + c.copy(password = null, managed = false)
        saveConnections(list)
    }

    @Synchronized fun delete(id: String) = saveConnections(_userConnections.value.filterNot { it.id == id })

    @Synchronized fun setHidden(id: String, hide: Boolean) {
        val s = if (hide) _hidden.value + id else _hidden.value - id
        prefs.edit().putStringSet("hidden", s).apply(); _hidden.value = s
    }

    fun favoriteKey(connId: String, path: String) = "$connId|$path"

    @Synchronized fun toggleFavorite(connId: String, path: String) {
        val k = favoriteKey(connId, path)
        val s = if (k in _favorites.value) _favorites.value - k else _favorites.value + k
        prefs.edit().putStringSet("favorites", s).apply(); _favorites.value = s
    }

    private fun saveConnections(list: List<SmbConnection>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().apply {
                put("id", c.id); put("name", c.name); put("host", c.host); put("share", c.share)
                put("path", c.path); put("domain", c.domain); put("username", c.username)
                put("port", c.port); put("encrypt", c.encrypt); put("read_only", c.readOnly)
                put("protocol", c.protocol.key); put("host_key", c.hostKey)
            })
        }
        prefs.edit().putString("connections", arr.toString()).apply()
        _userConnections.value = list
    }

    private fun loadConnections(): List<SmbConnection> = runCatching {
        val arr = JSONArray(prefs.getString("connections", "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SmbConnection(
                id = o.getString("id"), name = o.optString("name"), host = o.getString("host"),
                share = o.getString("share"), path = o.optString("path"), domain = o.optString("domain"),
                username = o.optString("username"), port = o.optInt("port", 445),
                encrypt = o.optBoolean("encrypt", true), readOnly = o.optBoolean("read_only", false), managed = false,
                protocol = Protocol.parse(o.optString("protocol")) ?: Protocol.SMB, hostKey = o.optString("host_key"),
            )
        }
    }.getOrDefault(emptyList())
}
