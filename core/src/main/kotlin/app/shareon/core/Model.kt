package app.shareon.core

/**
 * Supported protocols. [secure] = the transport is always encrypted (SMB depends on [SmbConnection.encrypt]).
 * [key] is the value used in the managed configuration and in URLs.
 */
enum class Protocol(val key: String, val scheme: String, val defaultPort: Int, val label: String, val secure: Boolean) {
    SMB("smb", "smb", 445, "SMB", false),
    SFTP("sftp", "sftp", 22, "SFTP", true),
    FTPS("ftps", "ftps", 21, "FTPS (TLS)", true),
    FTP("ftp", "ftp", 21, "FTP", false),
    WEBDAVS("webdavs", "davs", 443, "WebDAV (HTTPS)", true),
    WEBDAV("webdav", "dav", 80, "WebDAV (HTTP)", false),
    /** Amazon S3 and compatibles; HTTPS unless [SmbConnection.encrypt] is off (local MinIO). */
    S3("s3", "s3", 443, "S3", false),
    DROPBOX("dropbox", "dropbox", 443, "Dropbox", true),
    GDRIVE("gdrive", "gdrive", 443, "Google Drive", true),
    ONEDRIVE("onedrive", "onedrive", 443, "OneDrive", true),
    BOX("box", "box", 443, "Box", true);

    /** False for account-based services that sign in through the browser (OAuth) instead of a password. */
    val usesPassword: Boolean get() = !isCloud

    /** Account-based storage: fixed API endpoint, sign-in in the browser, no host/port/password. */
    val isCloud: Boolean get() = this == DROPBOX || this == GDRIVE || this == ONEDRIVE || this == BOX

    companion object {
        /** Accepts the managed-config key, a URL scheme or the label, any case. */
        fun parse(s: String?): Protocol? {
            val v = s?.trim()?.lowercase()?.removeSuffix("://") ?: return null
            return entries.firstOrNull { v == it.key || v == it.scheme || v == it.label.lowercase() } ?: when (v) {
                "https", "dav+https", "nextcloud", "owncloud" -> WEBDAVS
                "http", "dav+http" -> WEBDAV
                "ftpes", "ftp+tls" -> FTPS
                "ssh", "scp" -> SFTP
                "cifs", "samba" -> SMB
                "aws", "amazon", "minio", "wasabi", "b2", "backblaze", "r2", "cloudflare", "ceph" -> S3
                "google", "googledrive", "google drive", "drive" -> GDRIVE
                "microsoft", "onedrive for business", "sharepoint" -> ONEDRIVE
                else -> null
            }
        }

        /** Parses a comma/space separated list ("smb, sftp, webdavs"); unknown names are returned in [unknown]. */
        fun parseList(s: String, unknown: MutableList<String>): Set<Protocol> =
            s.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                .mapNotNull { parse(it) ?: run { unknown += it; null } }.toSet()
    }
}

/** One remote connection (SMB, SFTP, FTP(S) or WebDAV), either injected by MDM ([managed] = true) or created by the user. */
data class SmbConnection(
    val id: String,
    val name: String,
    val host: String,
    val share: String,
    val path: String = "",
    val domain: String = "",
    val username: String = "",
    /** Password delivered by MDM. Null/empty = ask the user and keep it in the Keystore. */
    val password: String? = null,
    val port: Int = 445,
    val encrypt: Boolean = true,
    val readOnly: Boolean = false,
    val managed: Boolean = false,
    val protocol: Protocol = Protocol.SMB,
    /**
     * SFTP only: expected server host key fingerprint ("SHA256:..." as printed by ssh-keygen -l). When empty
     * the first key seen is trusted and remembered (trust on first use); a later change is refused.
     */
    val hostKey: String = "",
    /** SFTP: private key (OpenSSH/PEM text) delivered by MDM. User-imported keys live in the Keystore instead. */
    val privateKey: String? = null,
) {
    val hasManagedPassword: Boolean get() = !password.isNullOrEmpty()

    /** Whether the transport is encrypted (SMB: only when SMB3 encryption is required). */
    val isSecure: Boolean get() = if (protocol == Protocol.SMB || protocol == Protocol.S3) encrypt else protocol.secure

    /** smb://host/share/path, sftp://host/path..., for display. [share] is the SMB share or the WebDAV base path. */
    val url: String
        get() = buildString {
            if (protocol.isCloud) {
                // No host: show the signed-in account instead.
                append(protocol.label)
                if (username.isNotEmpty()) append(" · ").append(username)
                val p = Paths.join(share, path)
                if (p.isNotEmpty()) append(" · /").append(p)
                return@buildString
            }
            append(protocol.scheme).append("://").append(host)
            if (port != protocol.defaultPort) append(':').append(port)
            if (share.isNotEmpty()) append('/').append(share)
            if (path.isNotEmpty()) append('/').append(path)
        }
}

/** Policies set by the MDM. Defaults are the ones of the contract (architecture.md). */
data class Policy(
    val lockConnections: Boolean = true,
    val allowUserConnections: Boolean = true,
    val allowUpload: Boolean = true,
    val allowCreateFolder: Boolean = true,
    val allowRename: Boolean = true,
    val allowDelete: Boolean = true,
    val allowExport: Boolean = true,
    val requireAppLock: Boolean = false,
    val configVersion: String = "",
    val supportMessage: String = "",
    /** Protocols the user may use (managed connections with any other protocol are kept and blocked). */
    val allowedProtocols: Set<Protocol> = Protocol.entries.toSet(),
    /** False = no plain FTP, no WebDAV over HTTP and no SMB without encryption. */
    val allowInsecure: Boolean = true,
    /** OAuth apps registered by the company (override the ones built into the app). */
    val oauthApps: Map<Protocol, app.shareon.core.cloud.OAuthApp> = emptyMap(),
    /** Where to send the audit trail (SIEM). Null = audit off: nothing is recorded. */
    val audit: app.shareon.core.audit.AuditSettings? = null,
    /** Explicit opt-in: a remembered TOFU key does not satisfy this configured-fingerprint requirement. */
    val requireSftpHostKey: Boolean = false,
) {
    /** Null when [c] is allowed, otherwise the reason, ready for the UI. */
    fun rejection(c: SmbConnection): String? = when {
        c.protocol !in allowedProtocols -> L.t("El protocolo ${c.protocol.label} no está permitido en este dispositivo.", "The ${c.protocol.label} protocol isn't allowed on this device.")
        // Fail closed: a legacy MD5 pin blocks the connection instead of being ignored (which would fall back to TOFU).
        c.protocol == Protocol.SFTP && HostKeys.isLegacyMd5(c.hostKey) -> HostKeys.pinProblem(c.hostKey)
        requireSftpHostKey && c.protocol == Protocol.SFTP && !HostKeys.isValidFingerprint(c.hostKey) ->
            L.t("Tu empresa exige una huella SSH válida configurada para SFTP.", "Your organization requires a valid configured SSH fingerprint for SFTP.")
        !allowInsecure && !c.isSecure -> L.t("Las conexiones sin cifrar no están permitidas en este dispositivo.", "Unencrypted connections aren't allowed on this device.")
        else -> null
    }
}

/** Result of parsing the managed configuration. */
data class ManagedState(
    val connections: List<SmbConnection>,
    val policy: Policy,
    /** Ids the MDM asked to remove (status = delete). */
    val removedIds: Set<String>,
    /** Problems found while parsing (bad JSON, missing host...). Shown in Diagnostics. */
    val warnings: List<String>,
    /** True when at least one managed key was present. */
    val isManaged: Boolean,
    /** Raw keys as received, password values masked. For Diagnostics. */
    val rawMasked: Map<String, String>,
)

/** A file or folder inside a share. [path] is relative to the share root, '/' separated, no leading slash. */
data class RemoteEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMillis: Long,
    /** Visible for browsing, but cannot be treated as a file, folder or missing item. */
    val typeProblem: ErrorKind? = null,
)

enum class SortOrder { NAME, DATE, SIZE }

fun List<RemoteEntry>.sorted(order: SortOrder, descending: Boolean = false): List<RemoteEntry> {
    val cmp: Comparator<RemoteEntry> = when (order) {
        SortOrder.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        SortOrder.DATE -> compareBy<RemoteEntry> { it.modifiedMillis }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        SortOrder.SIZE -> compareBy<RemoteEntry> { it.size }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    }
    val withDir = compareBy<RemoteEntry> { !it.isDirectory }
    return sortedWith(withDir.then(if (descending) cmp.reversed() else cmp))
}

object Paths {
    /** Characters that cannot be part of an SMB file or folder name (plus control characters). */
    private const val INVALID_NAME_CHARS = "\\/:*?\"<>|"

    /**
     * Normalises "\\a\\b/", "/a//b" -> "a/b". Drops "." and ".." segments: every path in the app is
     * relative to a share root or a sandbox folder, so "..", whether typed by the user, received from
     * the MDM or returned by a hostile server, must never climb above it.
     */
    fun normalize(p: String): String =
        p.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")

    /** True when [name] is a single, safe file or folder name (no separators, no traversal, no control chars). */
    fun isValidName(name: String): Boolean =
        name.isNotEmpty() && name.length <= 255 && name != "." && name != ".." &&
            name.none { it in INVALID_NAME_CHARS || it.code < 0x20 } && name.trim() == name

    /** Last segment of [p] *before* normalisation, so "docs/.." yields ".." (and is rejected), not "docs". */
    fun rawName(p: String): String = p.replace('\\', '/').trimEnd('/').substringAfterLast('/')

    /** Validates a name typed by the user; the message is shown as-is in the UI. */
    fun requireValidName(name: String): String {
        val t = name.trim()
        require(isValidName(t)) { L.t("Nombre no válido: no puede estar vacío ni contener \\ / : * ? \" < > |", "Invalid name: it can't be empty or contain \\ / : * ? \" < > |") }
        return t
    }

    /**
     * Turns a display name coming from another app (a document provider, a photo picker) into a safe
     * file name: separators and forbidden characters become '_', ".." becomes "_". Never throws.
     */
    fun safeFileName(name: String?, fallback: String = L.t("archivo", "file")): String {
        val cleaned = (name ?: "").map { if (it in INVALID_NAME_CHARS || it.code < 0x20) '_' else it }
            .joinToString("").trim().trimEnd('.')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || cleaned.all { it == '_' }) fallback
        else cleaned.take(255)
    }

    fun join(parent: String, child: String): String {
        val a = normalize(parent); val b = normalize(child)
        return when { a.isEmpty() -> b; b.isEmpty() -> a; else -> "$a/$b" }
    }

    fun parent(p: String): String = normalize(p).substringBeforeLast('/', "")

    fun name(p: String): String = normalize(p).substringAfterLast('/')

    /** smbj wants backslashes. */
    fun toSmb(p: String): String = normalize(p).replace('/', '\\')
}
