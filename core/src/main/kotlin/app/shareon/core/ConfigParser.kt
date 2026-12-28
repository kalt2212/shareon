package app.shareon.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Values used to resolve %USER_NAME%, %EMAIL%, %DEVICE_NAME%, %SERIAL%. */
data class PlaceholderEnv(
    val userName: String? = null,
    val email: String? = null,
    val deviceName: String? = null,
    val serial: String? = null,
) {
    fun resolve(s: String): String {
        var out = s
        userName?.takeIf { it.isNotBlank() }?.let { out = out.replace("%USER_NAME%", it, ignoreCase = true) }
        email?.takeIf { it.isNotBlank() }?.let { out = out.replace("%EMAIL%", it, ignoreCase = true) }
        deviceName?.takeIf { it.isNotBlank() }?.let { out = out.replace("%DEVICE_NAME%", it, ignoreCase = true) }
        serial?.takeIf { it.isNotBlank() }?.let { out = out.replace("%SERIAL%", it, ignoreCase = true) }
        return out
    }
}

/** Keys of the managed-configuration contract (architecture.md). */
object Keys {
    const val DISPLAY_NAME = "smb_display_name"
    const val HOST = "smb_host"
    const val SHARE = "smb_share"
    const val PATH = "smb_path"
    const val DOMAIN = "smb_domain"
    const val USERNAME = "smb_username"
    const val PASSWORD = "smb_password"
    const val PORT = "smb_port"
    const val ENCRYPT = "smb_encrypt"
    const val READ_ONLY = "smb_read_only"
    const val CONNECTIONS_JSON = "connections_json"
    const val CONNECTIONS = "connections"
    const val LOCK = "lock_connections"
    const val ALLOW_USER = "allow_user_connections"
    const val ALLOW_UPLOAD = "allow_upload"
    const val ALLOW_MKDIR = "allow_create_folder"
    const val ALLOW_RENAME = "allow_rename"
    const val ALLOW_DELETE = "allow_delete"
    const val ALLOW_EXPORT = "allow_export"
    const val APP_LOCK = "require_app_lock"
    const val VERSION = "config_version"
    const val SUPPORT = "support_message"
    const val USER_NAME = "user_name"
    const val USER_EMAIL = "user_email"
    const val DEVICE_NAME = "device_name"
    const val DEVICE_SERIAL = "device_serial"
    const val PROTOCOL = "protocol"
    const val HOST_KEY = "host_key"
    const val PRIVATE_KEY = "ssh_private_key"
    const val OAUTH_DROPBOX = "oauth_dropbox_app_key"
    const val OAUTH_ONEDRIVE = "oauth_onedrive_client_id"
    const val OAUTH_BOX_ID = "oauth_box_client_id"
    const val OAUTH_BOX_SECRET = "oauth_box_client_secret"
    const val ALLOWED_PROTOCOLS = "allowed_protocols"
    const val ALLOW_INSECURE = "allow_insecure_connections"
    const val REQUIRE_SFTP_HOST_KEY = "require_sftp_host_key"
    const val AUDIT_ENDPOINT = "audit_endpoint"
    const val AUDIT_FORMAT = "audit_format"
    const val AUDIT_TOKEN = "audit_token"
    const val AUDIT_INCLUDE_PATHS = "audit_include_paths"
}

object ConfigParser {

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    /**
     * @param raw managed configuration as received (Android Bundle / iOS dictionary flattened to a map).
     * @param fallbackDeviceName device name from the OS, used when the MDM does not send device_name.
     */
    fun parse(raw: Map<String, Any?>, fallbackDeviceName: String? = null, appVersion: String = ""): ManagedState {
        val warnings = mutableListOf<String>()
        val env = PlaceholderEnv(
            userName = str(raw[Keys.USER_NAME]),
            email = str(raw[Keys.USER_EMAIL]),
            deviceName = str(raw[Keys.DEVICE_NAME]) ?: fallbackDeviceName,
            serial = str(raw[Keys.DEVICE_SERIAL]),
        )

        val connections = mutableListOf<SmbConnection>()
        val removed = linkedSetOf<String>()
        // Values implied by FE File Explorer / FileBrowser formats. Explicit contract keys win.
        var compatLock: Boolean? = null
        var compatAllowUser: Boolean? = null
        var compatVersion: String? = null

        // 1) Flat connection 1.
        flatConnection(raw, env, warnings)?.let { connections += it }

        // 2) connections_json (array, {"connections": [...]}, or FE settings object).
        str(raw[Keys.CONNECTIONS_JSON])?.let { text ->
            val element = try { json.parseToJsonElement(text) } catch (e: Exception) {
                // kotlinx's message embeds a snippet of the input ("JSON input: ..."), which may contain a
                // password. Keep only the position part and scrub it before showing it in Diagnostics.
                val reason = e.message?.substringBefore("JSON input")?.substringBefore('\n')?.trim()?.take(120).orEmpty()
                warnings += "connections_json no es un JSON válido" + if (reason.isEmpty()) "" else ": ${SmbErrors.scrub(reason)}"
                null
            }
            when {
                element is JsonArray -> parseArray(element, env, warnings, connections, removed)
                element is JsonObject && element.containsKey("FESettings") -> {
                    val fe = parseFe(element, env, warnings, connections, removed)
                    compatLock = fe.lock ?: compatLock
                    compatAllowUser = fe.allowUser ?: compatAllowUser
                    compatVersion = fe.version ?: compatVersion
                }
                element is JsonObject && element["connections"] is JsonArray ->
                    parseArray(element["connections"] as JsonArray, env, warnings, connections, removed)
                element is JsonObject -> parseArray(JsonArray(listOf(element)), env, warnings, connections, removed)
                element != null -> warnings += "connections_json debe ser una lista de conexiones"
            }
        }

        // 3) Native list (iOS dictionaries arrive here as List<Map>).
        (raw[Keys.CONNECTIONS] as? List<*>)?.let { list ->
            val arr = JsonArray(list.map { anyToJson(it) })
            parseArray(arr, env, warnings, connections, removed)
        }

        // 4) FE keys at top level (iOS) and FileBrowser keys.
        if (raw.containsKey("FESettings")) {
            val obj = anyToJson(raw) as JsonObject
            val fe = parseFe(obj, env, warnings, connections, removed)
            compatLock = fe.lock ?: compatLock
            compatAllowUser = fe.allowUser ?: compatAllowUser
            compatVersion = fe.version ?: compatVersion
        }
        str(raw["Nmachinename"])?.let { machine ->
            val (h, p, s, path) = splitHost(env.resolve(machine))
            val share = str(raw["Nmachine1sharename"])?.let(env::resolve) ?: s
            if (h.isNotEmpty() && share.isNotEmpty()) {
                connections += SmbConnection(
                    id = "filebrowser-1", name = h, host = h, share = share, path = path,
                    domain = str(raw["Ndomain"])?.let(env::resolve) ?: "",
                    username = str(raw["Nusername"])?.let(env::resolve) ?: "",
                    password = str(raw["Npassword"]), managed = true,
                ).let { it.copy(port = port(p, it.id, warnings)) }
            } else warnings += "Nmachinename sin carpeta compartida (Nmachine1sharename)"
            if (bool(raw["lockdown"]) == true || bool(raw["mdm-enforce"]) == true) compatLock = true
        }

        val unknownProtocols = mutableListOf<String>()
        // multi-select restrictions arrive as a list; text editors send "smb, sftp".
        val allowedRaw = when (val v = raw[Keys.ALLOWED_PROTOCOLS]) {
            is List<*> -> v.filterNotNull().joinToString(",")
            is Array<*> -> v.filterNotNull().joinToString(",")
            else -> str(v)
        }
        val allowed = allowedRaw?.takeIf { it.isNotBlank() }?.let { Protocol.parseList(it, unknownProtocols) }
        if (unknownProtocols.isNotEmpty()) warnings += "allowed_protocols: protocolos desconocidos ${unknownProtocols.joinToString()}"
        if (allowed != null && allowed.isEmpty()) warnings += "allowed_protocols no contiene ningún protocolo válido: se ignora"

        val policy = Policy(
            lockConnections = flag(raw[Keys.LOCK], Keys.LOCK, warnings) { compatLock ?: true },
            allowUserConnections = flag(raw[Keys.ALLOW_USER], Keys.ALLOW_USER, warnings) { compatAllowUser ?: true },
            allowUpload = flag(raw[Keys.ALLOW_UPLOAD], Keys.ALLOW_UPLOAD, warnings) { true },
            allowCreateFolder = flag(raw[Keys.ALLOW_MKDIR], Keys.ALLOW_MKDIR, warnings) { true },
            allowRename = flag(raw[Keys.ALLOW_RENAME], Keys.ALLOW_RENAME, warnings) { true },
            allowDelete = flag(raw[Keys.ALLOW_DELETE], Keys.ALLOW_DELETE, warnings) { true },
            allowExport = flag(raw[Keys.ALLOW_EXPORT], Keys.ALLOW_EXPORT, warnings) { true },
            requireAppLock = flag(raw[Keys.APP_LOCK], Keys.APP_LOCK, warnings) { false },
            configVersion = str(raw[Keys.VERSION]) ?: compatVersion ?: "",
            supportMessage = str(raw[Keys.SUPPORT])?.let(env::resolve) ?: "",
            allowedProtocols = allowed?.takeIf { it.isNotEmpty() } ?: Protocol.entries.toSet(),
            allowInsecure = flag(raw[Keys.ALLOW_INSECURE], Keys.ALLOW_INSECURE, warnings) { true },
            requireSftpHostKey = flag(raw[Keys.REQUIRE_SFTP_HOST_KEY], Keys.REQUIRE_SFTP_HOST_KEY, warnings) { false },
            audit = app.shareon.core.audit.auditFrom(raw, app.shareon.core.audit.AuditIdentity(
                user = env.userName.orEmpty(), email = env.email.orEmpty(), device = env.deviceName.orEmpty(),
                serial = env.serial.orEmpty(), appVersion = appVersion,
            ), warnings),
            oauthApps = buildMap {
                str(raw[Keys.OAUTH_DROPBOX])?.let { put(Protocol.DROPBOX, app.shareon.core.cloud.OAuthApp(it)) }
                str(raw[Keys.OAUTH_ONEDRIVE])?.let { put(Protocol.ONEDRIVE, app.shareon.core.cloud.OAuthApp(it)) }
                str(raw[Keys.OAUTH_BOX_ID])?.let { put(Protocol.BOX, app.shareon.core.cloud.OAuthApp(it, str(raw[Keys.OAUTH_BOX_SECRET]))) }
            },
        )

        // De-duplicate by id (first wins) and apply deletions. What the policy forbids is kept, blocked wherever it is used:
        // dropping it would let a saved local connection with the same id take its place (and its sync jobs) elsewhere.
        val seen = HashSet<String>()
        val finalList = connections.filter { c ->
            val rejected = policy.rejection(c)
            when {
                c.id in removed -> false
                !seen.add(c.id) -> { warnings += "Id de conexión repetido: ${c.id}"; false }
                rejected != null -> { warnings += "Conexión ${c.id}: $rejected"; true }
                else -> true
            }
        }

        return ManagedState(
            connections = finalList,
            policy = policy,
            removedIds = removed,
            warnings = warnings,
            isManaged = raw.isNotEmpty(),
            rawMasked = raw.toSortedMap().mapValues { (k, v) -> mask(k, v) },
        )
    }

    // ---- flat keys ----------------------------------------------------------------------

    private fun flatConnection(raw: Map<String, Any?>, env: PlaceholderEnv, warnings: MutableList<String>): SmbConnection? {
        val flatProtocol = Protocol.parse(str(raw[Keys.PROTOCOL]))
        val hostRaw = str(raw[Keys.HOST])?.let(env::resolve) ?: run {
            // Cloud accounts have no host: protocol alone defines connection 1.
            if (flatProtocol?.isCloud == true) "" else {
                if (str(raw[Keys.SHARE]) != null) warnings += "Falta smb_host: la conexión 1 se ignora"
                return null
            }
        }
        val parts = splitHost(hostRaw)
        val protocol = protocolOf(str(raw[Keys.PROTOCOL]), parts, "managed-1", warnings) ?: return null
        val (share, path) = locate(protocol, parts, str(raw[Keys.SHARE])?.let(env::resolve), str(raw[Keys.PATH])?.let(env::resolve))
        if (parts.host.isEmpty() && !protocol.isCloud) { warnings += "smb_host vacío"; return null }
        if (protocol == Protocol.SMB && share.isEmpty()) { warnings += "Falta smb_share para ${parts.host}"; return null }
        return SmbConnection(
            id = "managed-1",
            name = str(raw[Keys.DISPLAY_NAME])?.let(env::resolve) ?: parts.host,
            host = parts.host,
            share = share,
            path = path,
            domain = when (protocol) {
                Protocol.SMB, Protocol.S3 -> str(raw[Keys.DOMAIN])?.let(env::resolve) ?: ""
                else -> ""
            },
            username = str(raw[Keys.USERNAME])?.let(env::resolve) ?: "",
            password = str(raw[Keys.PASSWORD]),
            port = port(int(raw[Keys.PORT]) ?: parts.port, "managed-1", warnings, protocol.defaultPort),
            encrypt = flag(raw[Keys.ENCRYPT], Keys.ENCRYPT, warnings) { true },
            readOnly = flag(raw[Keys.READ_ONLY], Keys.READ_ONLY, warnings) { false },
            managed = true,
            protocol = protocol,
            hostKey = str(raw[Keys.HOST_KEY]) ?: "",
            privateKey = str(raw[Keys.PRIVATE_KEY]),
        )
    }

    /** [protocol] is set when the input had a URL scheme (smb://, sftp://, ftps://, davs://, https://...). */
    data class HostParts(val host: String, val port: Int?, val share: String, val path: String, val protocol: Protocol? = null)

    /** Accepts host, host:port, scheme://host[:port]/share/path, \\host\share\path. */
    fun splitHost(input: String): HostParts {
        var s = input.trim()
        var protocol: Protocol? = null
        val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://").find(s)
        if (scheme != null) {
            protocol = Protocol.parse(scheme.groupValues[1])
            s = s.substring(scheme.range.last + 1)
        } else if (s.startsWith("\\\\")) s = s.substring(2)
        s = s.replace('\\', '/').trim('/')
        val segments = s.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return HostParts("", null, "", "")
        var host = segments[0]
        var port: Int? = null
        // user@host is not supported in host; strip it.
        host = host.substringAfterLast('@')
        if (!host.startsWith("[") && host.count { it == ':' } == 1) {
            port = host.substringAfter(':').toIntOrNull()
            host = host.substringBefore(':')
        }
        val share = segments.getOrNull(1) ?: ""
        val path = segments.drop(2).joinToString("/")
        return HostParts(host, port, share, path, protocol)
    }

    /** Explicit `protocol` key > URL scheme > SMB. Null (plus a warning) when the name is unknown. */
    private fun protocolOf(explicit: String?, parts: HostParts, id: String, warnings: MutableList<String>): Protocol? {
        if (explicit == null) return parts.protocol ?: Protocol.SMB
        return Protocol.parse(explicit) ?: run { warnings += "Conexión $id: protocolo desconocido «$explicit», se ignora"; null }
    }

    /**
     * Splits a URL path into (share, start folder) for each protocol: SMB = first segment is the share (S3: the bucket);
     * WebDAV = the whole URL path is the base path; SFTP/FTP = the whole URL path is the start folder.
     * Explicit share/path values win.
     */
    fun locate(protocol: Protocol, parts: HostParts, share: String?, path: String?): Pair<String, String> {
        val urlAll = Paths.join(parts.share, parts.path)
        return when (protocol) {
            Protocol.SMB, Protocol.S3 -> Paths.normalize(share ?: parts.share) to Paths.normalize(path ?: parts.path)
            Protocol.WEBDAV, Protocol.WEBDAVS -> Paths.normalize(share ?: urlAll) to Paths.normalize(path ?: "")
            else -> Paths.normalize(share ?: "") to Paths.normalize(path ?: urlAll)
        }
    }

    // ---- JSON array ---------------------------------------------------------------------

    private fun parseArray(
        arr: JsonArray, env: PlaceholderEnv, warnings: MutableList<String>,
        out: MutableList<SmbConnection>, removed: MutableSet<String>,
    ) {
        arr.forEachIndexed { i, el ->
            val o = el as? JsonObject ?: run { warnings += "Conexión #${i + 1}: no es un objeto"; return@forEachIndexed }
            val id = o.s("id") ?: "managed-${i + 2}"
            if (o.s("status")?.equals("delete", ignoreCase = true) == true) { removed += id; return@forEachIndexed }
            val cloud = Protocol.parse(o.s("protocol"))?.isCloud == true
            val hostRaw = o.s("host")?.let(env::resolve) ?: if (cloud) "" else null
            if (hostRaw == null || (hostRaw.isEmpty() && !cloud)) { warnings += "Conexión $id: falta host"; return@forEachIndexed }
            val parts = splitHost(hostRaw)
            val protocol = protocolOf(o.s("protocol"), parts, id, warnings) ?: return@forEachIndexed
            val (share, path) = locate(protocol, parts, o.s("share")?.let(env::resolve), o.s("path")?.let(env::resolve))
            if (protocol == Protocol.SMB && share.isEmpty()) { warnings += "Conexión $id: falta share"; return@forEachIndexed }
            out += SmbConnection(
                id = id,
                name = (o.s("name") ?: o.s("display_name"))?.let(env::resolve) ?: parts.host,
                host = parts.host,
                share = share,
                path = path,
                domain = when (protocol) {
                    Protocol.SMB -> o.s("domain")?.let(env::resolve) ?: ""
                    Protocol.S3 -> (o.s("region") ?: o.s("domain")) ?: ""
                    else -> ""
                },
                username = (o.s("username") ?: o.s("user"))?.let(env::resolve) ?: "",
                password = o.s("password"),
                port = port(o.i("port") ?: parts.port, id, warnings, protocol.defaultPort),
                encrypt = o.flag("encrypt", id, warnings) { true },
                readOnly = o.flag("read_only", id, warnings) { o.flag("readOnly", id, warnings) { false } },
                managed = true,
                protocol = protocol,
                hostKey = (o.s("host_key") ?: o.s("hostKey") ?: o.s("fingerprint")) ?: "",
                privateKey = o.s("private_key") ?: o.s("ssh_private_key"),
            )
        }
    }

    // ---- FE File Explorer settings ------------------------------------------------------

    private data class FeCompat(val lock: Boolean?, val allowUser: Boolean?, val version: String?)

    private fun parseFe(
        o: JsonObject, env: PlaceholderEnv, warnings: MutableList<String>,
        out: MutableList<SmbConnection>, removed: MutableSet<String>,
    ): FeCompat {
        val keys = o.keys.filter { Regex("Connection\\d+").matches(it) }.sortedBy { it.removePrefix("Connection").toInt() }
        for (k in keys) {
            val c = o[k] as? JsonObject ?: continue
            val id = c.s("ConnectionID") ?: "fe-$k"
            if (c.s("Status")?.equals("delete", ignoreCase = true) == true) { removed += id; continue }
            val proto = c.i("ProtocolType")
            if (proto != null && proto != 3) { warnings += "$k: protocolo $proto no es SMB, se ignora"; continue }
            val host = c.s("HostName")?.let(env::resolve)
            if (host.isNullOrEmpty()) { warnings += "$k: falta HostName"; continue }
            val add = Paths.normalize(c.s("AdditionalPath")?.let(env::resolve) ?: "")
            val share = add.substringBefore('/')
            if (share.isEmpty()) { warnings += "$k: falta AdditionalPath (carpeta compartida)"; continue }
            out += SmbConnection(
                id = id,
                name = c.s("DisplayName")?.let(env::resolve) ?: host,
                host = host,
                share = share,
                path = add.substringAfter('/', ""),
                domain = c.s("DomainName")?.let(env::resolve) ?: "",
                username = c.s("UserName")?.let(env::resolve) ?: "",
                password = c.s("Password"),
                port = port(c.i("Port"), id, warnings),
                encrypt = true,
                managed = true,
            )
        }
        val disableNewSmb = o.b("MDM_Disable_New_SMB_Connection")
        return FeCompat(
            lock = o.b("MDM_Lock_Connection_Setting") ?: o.b("MDM_Lock_Setting"),
            allowUser = disableNewSmb?.let { !it },
            version = o.s("VersionUUID"),
        )
    }

    // ---- value helpers ------------------------------------------------------------------

    fun str(v: Any?): String? = when (v) {
        null -> null
        is String -> v.trim().takeIf { it.isNotEmpty() }
        else -> v.toString().trim().takeIf { it.isNotEmpty() }
    }

    /** Lenient: MDM property editors may send "true"/"false" strings. */
    fun bool(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> when (v.trim().lowercase()) {
            "true", "1", "yes", "si", "sí", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
        else -> null
    }

    /** [bool] of [v]; when [v] is present but not a yes/no, [fallback] plus a warning naming [key] and the value used — never [v]. */
    internal inline fun flag(v: Any?, key: String, warnings: MutableList<String>, id: String? = null, fallback: () -> Boolean): Boolean =
        bool(v) ?: fallback().also { if (str(v) != null) warnings += unknownFlag(key, it, id) }

    internal fun unknownFlag(key: String, applied: Boolean, id: String? = null): String =
        if (id == null) "$key: valor no reconocido, se usa $applied" else "Conexión $id: $key con valor no reconocido, se usa $applied"

    fun int(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonObject.i(k: String): Int? = (this[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.trim()?.toIntOrNull() }
    private fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: bool(it.contentOrNull) }
    /** Same result as [b] when recognised; objects, lists and unknown texts warn through [flag]. */
    private inline fun JsonObject.flag(k: String, id: String, warnings: MutableList<String>, fallback: () -> Boolean): Boolean =
        flag(when (val v = this[k]) {
            null, is JsonNull -> null
            is JsonPrimitive -> v.booleanOrNull ?: v.content
            else -> v.toString()
        }, k, warnings, id, fallback)

    private fun anyToJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to anyToJson(x) })
        is List<*> -> JsonArray(v.map { anyToJson(it) })
        is Array<*> -> JsonArray(v.map { anyToJson(it) })
        else -> JsonPrimitive(v.toString())
    }

    /** Validates a port; out of range -> the protocol default plus a warning so the admin sees the mistake. */
    private fun port(p: Int?, id: String, warnings: MutableList<String>, default: Int = 445): Int = when {
        p == null -> default
        p in 1..65535 -> p
        else -> { warnings += "Conexión $id: puerto $p fuera de rango, se usa $default"; default }
    }

    /** `"password": "..."` in any case, with escaped characters inside the value handled. */
    private val passwordInJson = Regex("""("(?:password|passwd|npassword|private_key|ssh_private_key|secret_key|client_secret)"\s*:\s*")((?:[^"\\]|\\.)*)(")""", RegexOption.IGNORE_CASE)

    fun mask(key: String, v: Any?): String {
        if (v == null) return "null"
        if (key.contains("password", ignoreCase = true) || key.contains("passwd", ignoreCase = true) ||
            key.contains("private_key", ignoreCase = true) || key.contains("secret", ignoreCase = true) ||
            key.contains("token", ignoreCase = true)) {
            return if (str(v) == null) L.t("(vacío)", "(empty)") else "••••••"
        }
        val s = when (v) {
            is Map<*, *>, is List<*> -> anyToJson(v).toString()
            is Array<*> -> anyToJson(v).toString()
            else -> v.toString()
        }
        return SmbErrors.scrub(passwordInJson.replace(s) { m -> m.groupValues[1] + "••••••" + m.groupValues[3] })
    }
}
