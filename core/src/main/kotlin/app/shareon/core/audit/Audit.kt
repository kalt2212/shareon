package app.shareon.core.audit

import app.shareon.core.ConfigParser
import java.net.URI
import java.security.MessageDigest

/**
 * What a user did with a file or a connection. [key] is the event type sent to the SIEM, [severity] the CEF
 * severity (0-10) of a successful action; failures and blocked attempts are raised in [AuditEvent.severity].
 */
enum class AuditAction(val key: String, val title: String, val severity: Int) {
    CONNECT("connect", "Connection opened", 3),
    LOGIN_FAILED("login_failed", "Sign-in failed", 5),
    OPEN("file_open", "File opened in app", 3),
    SAVE_OFFLINE("file_offline", "File kept offline", 4),
    EXPORT_SHARE("export_share", "File shared to another app", 6),
    EXPORT_OPEN_WITH("export_open_with", "File opened in another app", 6),
    EXPORT_SAVE("export_save", "File saved to device storage", 6),
    /** iOS: something was copied while the secure viewer was open (the clipboard is wiped). */
    EXPORT_COPY("export_copy", "Content copied to the clipboard", 6),
    UPLOAD("file_upload", "File uploaded", 4),
    CREATE_FOLDER("folder_create", "Folder created", 3),
    RENAME("file_rename", "File renamed", 4),
    DELETE("file_delete", "File deleted", 6),
    SYNC("folder_sync", "Folder synced", 5),
    CONFIG_APPLIED("config_applied", "Managed configuration applied", 2);

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

enum class AuditOutcome(val key: String) {
    SUCCESS("success"), FAILURE("failure"),
    /** Refused by an MDM policy before reaching the server: the most interesting one for DLP. */
    BLOCKED("blocked");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

/** Who and where, stamped on every event (from the MDM variables user_name, user_email, device_name, device_serial). */
data class AuditIdentity(
    val user: String = "",
    val email: String = "",
    val device: String = "",
    val serial: String = "",
    val appVersion: String = "",
    val platform: String = "android",
)

data class AuditEvent(
    val id: String,
    /** Epoch milliseconds. */
    val time: Long,
    val action: AuditAction,
    val outcome: AuditOutcome,
    val identity: AuditIdentity,
    val connectionId: String = "",
    val connectionName: String = "",
    val protocol: String = "",
    val host: String = "",
    val share: String = "",
    /** File or folder, relative to the share root. Hashed when the MDM turns off audit_include_paths. */
    val path: String = "",
    /** New name (rename) or local destination (sync, save). */
    val target: String = "",
    val size: Long = -1,
    /** Error or reason; never contains passwords (it comes from SmbErrors / our own messages). */
    val detail: String = "",
) {
    val severity: Int get() = when (outcome) {
        AuditOutcome.SUCCESS -> action.severity
        AuditOutcome.FAILURE -> maxOf(action.severity, 5)
        AuditOutcome.BLOCKED -> maxOf(action.severity, 7)
    }
}

enum class AuditFormat(val key: String) {
    /** JSON array of flat objects (Logstash/Cribl/Fluent Bit HTTP inputs, Azure Functions in front of Sentinel...). */
    JSON("json"),
    /** ArcSight CEF lines (QRadar, ArcSight, Sentinel via AMA/CEF, any syslog collector). */
    CEF("cef"),
    /** Splunk HTTP Event Collector envelope. */
    SPLUNK_HEC("splunk_hec");

    companion object {
        fun parse(s: String?): AuditFormat? = when (s?.trim()?.lowercase()?.replace('-', '_')) {
            null, "" -> null
            "json", "ndjson" -> JSON
            "cef", "arcsight" -> CEF
            "splunk_hec", "splunk", "hec" -> SPLUNK_HEC
            else -> null
        }
    }
}

enum class AuditTransport { HTTPS, SYSLOG_TLS }

/** Where and how to send audit events. Built from audit_endpoint / audit_format / audit_token / audit_include_paths. */
data class AuditSettings(
    val endpoint: String,
    val transport: AuditTransport,
    val format: AuditFormat,
    /** Secret for the collector: see [authHeader]. */
    val token: String? = null,
    val includePaths: Boolean = true,
    val identity: AuditIdentity = AuditIdentity(),
) {
    /** host:port for syslog, the URL host for HTTPS. */
    val host: String get() = runCatching { URI(endpoint).host }.getOrNull().orEmpty()
    val port: Int get() = runCatching { URI(endpoint).port }.getOrNull()?.takeIf { it > 0 } ?: if (transport == AuditTransport.SYSLOG_TLS) 6514 else 443

    /**
     * "Bearer x", "Splunk x", "Basic x" are sent as is in Authorization; "Header-Name: value" sets that header
     * (DD-API-KEY, x-api-key...); a bare value becomes "Bearer x" ("Splunk x" for Splunk HEC).
     */
    fun authHeader(): Pair<String, String>? {
        val t = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        Regex("^([A-Za-z0-9-]+):\\s+(.+)$").find(t)?.let { m -> return m.groupValues[1] to m.groupValues[2] }
        if (Regex("^(Bearer|Splunk|Basic|ApiKey|SharedAccessSignature) .+", RegexOption.IGNORE_CASE).matches(t)) return "Authorization" to t
        return "Authorization" to (if (format == AuditFormat.SPLUNK_HEC) "Splunk $t" else "Bearer $t")
    }

    companion object {
        /**
         * Null when audit is off (no endpoint) or the endpoint is not acceptable; in the latter case a warning is
         * added. Accepts https://... and syslog over TLS as tls://host:port or syslog+tls://host:port. Plain HTTP and
         * plain syslog are refused: events carry user names and file paths. http://localhost is allowed for tests.
         */
        fun parse(
            endpoint: String?, format: String?, token: String?, includePaths: Boolean?,
            identity: AuditIdentity, warnings: MutableList<String>,
        ): AuditSettings? {
            val e = endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val uri = runCatching { URI(e) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            if (uri == null || uri.host.isNullOrEmpty()) { warnings += "audit_endpoint no es una URL válida: no se envía auditoría"; return null }
            val transport = when {
                scheme == "https" -> AuditTransport.HTTPS
                scheme == "http" && uri.host in LOOPBACK -> AuditTransport.HTTPS
                scheme == "tls" || scheme == "syslog+tls" || scheme == "syslog-tls" -> AuditTransport.SYSLOG_TLS
                else -> { warnings += "audit_endpoint debe ser https://… o tls://host:puerto (syslog TLS): no se envía auditoría"; return null }
            }
            val fmt = AuditFormat.parse(format) ?: run {
                if (!format.isNullOrBlank()) warnings += "audit_format desconocido «$format», se usa ${if (transport == AuditTransport.SYSLOG_TLS) "cef" else "json"}"
                if (transport == AuditTransport.SYSLOG_TLS) AuditFormat.CEF else AuditFormat.JSON
            }
            if (transport == AuditTransport.SYSLOG_TLS && fmt == AuditFormat.SPLUNK_HEC) {
                warnings += "audit_format splunk_hec necesita un endpoint https://, se usa cef"
                return AuditSettings(e, transport, AuditFormat.CEF, token, includePaths ?: true, identity)
            }
            return AuditSettings(e, transport, fmt, token, includePaths ?: true, identity)
        }

        internal val LOOPBACK = setOf("localhost", "127.0.0.1", "::1", "[::1]")

        /** Keeps the event useful for correlation (same file = same value) without revealing the name. */
        fun hashPath(p: String): String {
            if (p.isEmpty()) return p
            val d = MessageDigest.getInstance("SHA-256").digest(p.toByteArray(Charsets.UTF_8))
            return "sha256:" + d.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Reads the audit keys from the raw managed configuration (kept here so ConfigParser stays about connections). */
internal fun auditFrom(raw: Map<String, Any?>, identity: AuditIdentity, warnings: MutableList<String>): AuditSettings? {
    val includePaths = raw[app.shareon.core.Keys.AUDIT_INCLUDE_PATHS]
    return AuditSettings.parse(
        ConfigParser.str(raw[app.shareon.core.Keys.AUDIT_ENDPOINT]), ConfigParser.str(raw[app.shareon.core.Keys.AUDIT_FORMAT]),
        ConfigParser.str(raw[app.shareon.core.Keys.AUDIT_TOKEN]), ConfigParser.bool(includePaths),
        identity, warnings,
    )?.also {
        // Only when audit is on: otherwise the value is not used and the warning would be noise.
        if (ConfigParser.bool(includePaths) == null && ConfigParser.str(includePaths) != null)
            warnings += ConfigParser.unknownFlag(app.shareon.core.Keys.AUDIT_INCLUDE_PATHS, it.includePaths)
    }
}
