package app.shareon.core

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class ErrorKind {
    HOST_NOT_FOUND, PORT_BLOCKED, AUTH_FAILED, ACCESS_DENIED, SHARE_NOT_FOUND,
    ENCRYPTION_UNSUPPORTED, NOT_FOUND, ALREADY_EXISTS, NOT_EMPTY, DISCONNECTED, NO_PASSWORD,
    HOST_KEY_MISMATCH, CERTIFICATE, BAD_KEY, NEEDS_SIGN_IN, SIZE_UNAVAILABLE, SIZE_MISMATCH, SYNC_CONFLICT, FTP_UNSAFE_TARGET, FTP_RENAME_UNCERTAIN, FTP_TRANSFER_INTERRUPTED,
    FTP_NAME_UNSUPPORTED, FTP_LIST_INCOMPLETE, FTP_DELETE_CANCELLED, FTP_DELETE_DISCONNECTED,
    FTP_LINK, FTP_UNVERIFIED, FTP_DELETE_BLOCKED, FTP_DELETE_INTERRUPTED, FTP_SYNC_INCOMPLETE,
    EXPORT_EMPTY, EXPORT_CLEARED, EXPORT_INCOMPLETE, S3_REGION_MISMATCH, UNKNOWN
}

/** An error already translated for the user (UI language, see [L]). */
class SmbError(
    val kind: ErrorKind, userMessage: String, technical: String, cause: Throwable? = null,
    /** Only for [ErrorKind.S3_REGION_MISMATCH]: the region the server expects, already validated (see [SmbErrors.s3Region]). */
    val s3Region: String? = null,
) :
    Exception(SmbErrors.scrub(userMessage), cause) {
    val userMessage: String = SmbErrors.scrub(userMessage)
    val technical: String = SmbErrors.scrub(technical).take(600)
    /** Technical detail is already scrubbed of credentials; handy in logs and test reports. */
    override fun toString(): String = "SmbError($kind): $userMessage [$technical]"

    fun withSupport(support: String): String =
        if (support.isBlank()) userMessage else "$userMessage\n\n$support"
}

object SmbErrors {

    /** @param protocol the protocol that failed, when known: the port help for SMB is only for SMB. */
    fun message(kind: ErrorKind, protocol: Protocol? = null): String = when (kind) {
        ErrorKind.HOST_NOT_FOUND -> L.t("No se encuentra el servidor. Revisa el nombre del host o la conexión a Internet.", "Server not found. Check the host name or your Internet connection.")
        ErrorKind.PORT_BLOCKED -> if (protocol == Protocol.SMB)
            L.t("No se puede conectar con ese puerto del servidor. En SMB (445) es habitual que la red móvil o la operadora lo bloquee: prueba con otra WiFi o VPN.", "Can't connect to that server port. For SMB (445), mobile networks and carriers often block it: try another Wi-Fi network or a VPN.")
        else L.t("No se puede conectar con el servidor. Comprueba la red (WiFi, datos o VPN) y que el servidor esté encendido, y vuelve a intentarlo. Si sigue igual, revisa el servidor y el puerto de la conexión.", "Can't connect to the server. Check your network (Wi-Fi, mobile data or VPN) and that the server is on, then try again. If it still fails, check the server and port of this connection.")
        ErrorKind.AUTH_FAILED -> L.t("Usuario o contraseña incorrectos.", "Incorrect user name or password.")
        ErrorKind.ACCESS_DENIED -> L.t("Sin permiso para esta carpeta o acción.", "You don't have permission for this folder or action.")
        ErrorKind.SHARE_NOT_FOUND -> L.t("La carpeta compartida o la ruta base no existe.", "The shared folder or base path doesn't exist.")
        ErrorKind.ENCRYPTION_UNSUPPORTED -> L.t("El servidor no acepta cifrado SMB3. Si es un NAS o un PC de una red de confianza, edita la conexión y desactiva «Exigir cifrado».", "The server doesn't support SMB3 encryption. If it's a NAS or PC on a trusted network, edit the connection and turn off \"Require encryption\".")
        ErrorKind.NOT_FOUND -> L.t("El archivo o la carpeta ya no existe.", "The file or folder no longer exists.")
        ErrorKind.ALREADY_EXISTS -> L.t("Ya existe un elemento con ese nombre.", "An item with that name already exists.")
        ErrorKind.NOT_EMPTY -> L.t("La carpeta no está vacía.", "The folder isn't empty.")
        ErrorKind.DISCONNECTED -> L.t("Se ha perdido la conexión con el servidor. Vuelve a intentarlo.", "The connection to the server was lost. Please try again.")
        ErrorKind.NO_PASSWORD -> L.t("Falta la contraseña de esta conexión.", "This connection has no password.")
        ErrorKind.HOST_KEY_MISMATCH -> L.t("La huella del servidor SSH no coincide con la esperada. Podría ser un ataque (intermediario): no se ha enviado la contraseña. Si el servidor ha cambiado de clave, avisa a quien lo administra.", "The SSH server fingerprint doesn't match the expected one. This could be a man-in-the-middle attack: the password was not sent. If the server's key has changed, contact its administrator.")
        ErrorKind.BAD_KEY -> L.t("No se puede leer la clave privada: el formato no es válido o la frase de paso es incorrecta.", "Can't read the private key: the format is invalid or the passphrase is wrong.")
        ErrorKind.NEEDS_SIGN_IN -> L.t("Hay que iniciar sesión en la cuenta de nuevo.", "You need to sign in to the account again.")
        ErrorKind.CERTIFICATE -> L.t("El certificado del servidor no es válido o no es de confianza (caducado, autofirmado o de otro nombre).", "The server certificate is invalid or untrusted (expired, self-signed or issued for another name).")
        ErrorKind.SIZE_UNAVAILABLE -> L.t("No se pudo comprobar el tamaño del archivo. Conserva el original.", "Couldn't verify the file size. Keep the original.")
        ErrorKind.SIZE_MISMATCH -> L.t("El tamaño de la copia no coincide con el original. Conserva el original y vuelve a intentarlo.", "The copy and original differ in size. Keep the original and try again.")
        ErrorKind.SYNC_CONFLICT -> L.t("Hay copias en conflicto. Revisa ambas antes de sincronizar.", "Conflicting copies. Check both before syncing.")
        ErrorKind.FTP_UNSAFE_TARGET -> L.t("No se puede utilizar este destino de forma segura. Elige otro nombre o carpeta.", "This target cannot be used safely. Choose another name or folder.")
        ErrorKind.FTP_RENAME_UNCERTAIN -> L.t("No se pudo confirmar el cambio de nombre. Comprueba el destino antes de reintentar.", "Could not confirm the rename. Check the destination before retrying.")
        ErrorKind.FTP_TRANSFER_INTERRUPTED -> L.t("La transferencia FTP se interrumpió. Comprueba el destino antes de reintentar.", "FTP transfer interrupted. Check the destination before retrying.")
        ErrorKind.FTP_NAME_UNSUPPORTED -> L.t("Nombre no admitido", "Unsupported name")
        ErrorKind.FTP_LIST_INCOMPLETE -> L.t("Listado incompleto. No se pudieron identificar algunos elementos de esta carpeta.",
            "Incomplete listing. Some items in this folder couldn’t be identified.")
        ErrorKind.FTP_DELETE_CANCELLED -> L.t("Borrado cancelado. No se borró nada.", "Deletion cancelled. Nothing was deleted.")
        ErrorKind.FTP_DELETE_DISCONNECTED -> L.t("Se perdió la conexión al comprobar la carpeta. No se borró nada.",
            "Connection lost while checking the folder. Nothing was deleted.")
        ErrorKind.FTP_LINK -> L.t("Elige el archivo original. ShareOn no abre enlaces.", "Choose the original file. ShareOn can’t open links.")
        ErrorKind.FTP_UNVERIFIED -> L.t("No se pudo comprobar el tipo de elemento.", "Couldn’t verify the item type.")
        ErrorKind.FTP_DELETE_BLOCKED -> L.t("No se borró nada. La carpeta contiene enlaces o no se pudo comprobar todo su contenido.", "Nothing was deleted. The folder contains links or some items couldn’t be verified.")
        ErrorKind.FTP_DELETE_INTERRUPTED -> L.t("Se detuvo el borrado. Puede que se hayan borrado algunos elementos. Comprueba los archivos y carpetas restantes.", "Deletion stopped. Some items may have been deleted. Check the remaining files and folders.")
        ErrorKind.FTP_SYNC_INCOMPLETE -> L.t("Sincronización incompleta. Se omitieron enlaces o elementos sin verificar.", "Sync incomplete. Links or unverified items were skipped.")
        ErrorKind.EXPORT_EMPTY -> L.t("No se ha guardado nada. El documento está vacío.", "Nothing was saved. The document is empty.")
        ErrorKind.EXPORT_CLEARED -> L.t("El documento quedó vacío. Si tenía contenido, ShareOn no puede recuperarlo.", "The document is now empty. If it had any content, ShareOn can’t recover it.")
        ErrorKind.EXPORT_INCOMPLETE -> L.t("No se pudo guardar el archivo. El documento puede estar incompleto.", "The file couldn’t be saved. The document may be incomplete.")
        ErrorKind.S3_REGION_MISMATCH -> s3RegionMessage(null)
        ErrorKind.UNKNOWN -> L.t("No se ha podido completar la operación.", "The operation couldn't be completed.")
    }

    private val s3RegionName = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

    /** The region named by a server, or null when the text does not look like one: peer text is never shown as is. */
    fun s3Region(raw: String?): String? = raw?.trim()?.takeIf { it.length in 2..40 && s3RegionName.matches(it) }

    /** @param region a value returned by [s3Region]. */
    fun s3RegionMessage(region: String?): String =
        L.t("La región de esta conexión no coincide con la del almacenamiento S3.", "This connection's region doesn't match the S3 storage.") +
            (region?.let { L.t(" La correcta es $it.", " The correct region is $it.") } ?: "") +
            L.t(" Edita la conexión y pon el servidor y la región que corresponden.", " Edit the connection and set the matching server and region.")

    fun of(kind: ErrorKind, technical: String, cause: Throwable? = null, protocol: Protocol? = null) =
        SmbError(kind, message(kind, protocol), technical, cause)

    private val secretInText = Regex("""((?:password|passwd|pwd|secret|Npassword)\s*[=:]\s*)(\S+)""", RegexOption.IGNORE_CASE)
    private val uriInText = Regex("""\b[A-Za-z][A-Za-z0-9+.-]*://[^\s<>"]+""")
    private val credentialInText = Regex("""((?<![\w])['"]?(?:password|passwd|pwd|secret|Npassword|passphrase|private_key|access_token|refresh_token|id_token|client_secret|code_verifier|authorization|proxy-authorization|api_key|api-key|x-api-key|cookie|set-cookie)['"]?\s*[=:]\s*)("(?:\\.|[^"\\])*(?:"|(?:\\)?$)|'(?:\\.|[^'\\])*(?:'|(?:\\)?$)|(?:Bearer|Basic)\s+[^\s,;]+|[^\s,;&}\]]+)""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val cookieHeader = Regex("""(\b(?:Cookie|Set-Cookie)\s*:\s*)[^\r\n]+""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val authHeader = Regex("""(\b(?:Proxy-)?Authorization\s*[=:]\s*)[^\r\n]*(?:\r?\n[ \t]+[^\r\n]*)*""", RegexOption.IGNORE_CASE)
    private val authValue = Regex("""(\b(?:Bearer|Basic)\s+)[^\s"',;}\]]+""", RegexOption.IGNORE_CASE)
    private val privateKeyBlock = Regex("""-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----.*?(?:-----END (?:[A-Z0-9]+ )*PRIVATE KEY-----|$)""", RegexOption.DOT_MATCHES_ALL)

    private fun maskLegacyPasswords(s: String?): String = if (s == null) "null" else secretInText.replace(s) { m -> m.groupValues[1] + "••••••" }

    /** Redacts complete URIs and explicit credential fields; arbitrary free text is not a safe log format. */
    fun scrub(s: String?): String {
        var safe = privateKeyBlock.replace(s ?: "null", "[redacted private key]")
        // Digest and other schemes can contain several credential parameters: mask the whole header.
        safe = authHeader.replace(safe) { it.groupValues[1] + "••••••" }
        safe = cookieHeader.replace(safe) { it.groupValues[1] + "••••••" }
        safe = credentialInText.replace(safe) {
            val value = it.groupValues[2]
            val quote = value.firstOrNull()?.takeIf { c -> c == '"' || c == '\'' }
            it.groupValues[1] + if (quote == null) "••••••" else "$quote••••••$quote"
        }
        safe = authValue.replace(safe) { it.groupValues[1] + "••••••" }
        return uriInText.replace(safe, "[redacted URI]")
    }

    /** Walks the cause chain and maps the first recognisable failure. */
    fun map(t: Throwable, protocol: Protocol? = null): SmbError {
        if (t is SmbError) return t
        val chain = generateSequence(t) { it.cause.takeIf { c -> c !== it } }.take(12).toList()
        // Exception messages are shown in Diagnostics: never let a credential through, whatever threw it.
        // Preserve existing category/reconnect decisions independently of output redaction.
        // Every returned SmbError scrubs its displayable fields at construction.
        val technical = chain.joinToString(" <- ") { "${it.javaClass.simpleName}: ${maskLegacyPasswords(it.message)}" }.take(600)

        chain.firstNotNullOfOrNull { it as? SMBApiException }?.let { api ->
            val kind = when (api.status) {
                NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED,
                NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED -> ErrorKind.AUTH_FAILED
                NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_PRIVILEGE_NOT_HELD -> ErrorKind.ACCESS_DENIED
                NtStatus.STATUS_BAD_NETWORK_NAME, NtStatus.STATUS_BAD_NETWORK_PATH -> ErrorKind.SHARE_NOT_FOUND
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
                NtStatus.STATUS_NO_SUCH_FILE, NtStatus.STATUS_NOT_FOUND -> ErrorKind.NOT_FOUND
                NtStatus.STATUS_OBJECT_NAME_COLLISION -> ErrorKind.ALREADY_EXISTS
                NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> ErrorKind.NOT_EMPTY
                NtStatus.STATUS_NOT_SUPPORTED -> if (technical.contains("encrypt", true)) ErrorKind.ENCRYPTION_UNSUPPORTED else ErrorKind.UNKNOWN
                else -> ErrorKind.UNKNOWN
            }
            return of(kind, technical, t)
        }
        for (c in chain) {
            when (c) {
                is javax.net.ssl.SSLHandshakeException, is javax.net.ssl.SSLPeerUnverifiedException,
                is java.security.cert.CertificateException -> return of(ErrorKind.CERTIFICATE, "TLS certificate rejected", t)
                is UnknownHostException -> return of(ErrorKind.HOST_NOT_FOUND, technical, t)
                is ConnectException, is NoRouteToHostException, is SocketTimeoutException -> return of(ErrorKind.PORT_BLOCKED, technical, t, protocol)
            }
        }
        val lower = technical.lowercase()
        return when {
            "encrypt" in lower -> of(ErrorKind.ENCRYPTION_UNSUPPORTED, technical, t)
            "connection refused" in lower || "timed out" in lower -> of(ErrorKind.PORT_BLOCKED, technical, t, protocol)
            "transport" in lower || "closed" in lower || "reset" in lower -> of(ErrorKind.DISCONNECTED, technical, t)
            else -> of(ErrorKind.UNKNOWN, technical, t)
        }
    }
}
