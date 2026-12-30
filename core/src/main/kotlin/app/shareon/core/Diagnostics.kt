package app.shareon.core

import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CancellationException

data class DiagStep(val name: String, val ok: Boolean, val detail: String, val millis: Long)

data class DiagReport(val steps: List<DiagStep>, val error: SmbError?) {
    val ok: Boolean get() = error == null && steps.all { it.ok }
}

/**
 * Connection test in the order a support person would check it:
 * DNS -> TCP port -> SMB negotiate -> authentication -> share (+ encryption check) -> list the start folder.
 * Stops at the first failure and explains it in plain language (Spanish or English, see [L]). Never includes the password in any detail.
 */
object Diagnostics {

    fun run(
        conn: SmbConnection, password: String?, tcpTimeoutMs: Int = 5000, knownHosts: KnownHosts = KnownHosts.Memory(),
        creds: Credentials = Credentials(password),
        rejection: () -> String? = { null },
    ): DiagReport {
        val steps = mutableListOf<DiagStep>()
        rejection()?.let { reason ->
            return DiagReport(listOf(DiagStep(L.t("Política", "Policy"), false, reason, 0)), SmbErrors.of(ErrorKind.ACCESS_DENIED, reason))
        }
        var failure: SmbError? = null
        fun <T> step(name: String, failureKind: ErrorKind? = null, block: () -> Pair<T, String>): T? {
            val t0 = System.currentTimeMillis()
            return try {
                rejection()?.let { throw SmbErrors.of(ErrorKind.ACCESS_DENIED, it) }
                val (v, detail) = block()
                steps += DiagStep(name, true, detail, System.currentTimeMillis() - t0); v
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // Keep the stage-specific DNS/TCP categories without parsing localized messages.
                val mapped = SmbErrors.map(e)
                val kind = failureKind ?: mapped.kind
                // Recreate only the two fixed pin instructions. Never relay exception or peer text.
                val pinProblem = if (kind == ErrorKind.HOST_KEY_MISMATCH && conn.protocol == Protocol.SFTP &&
                    conn.hostKey.isNotBlank()) HostKeys.pinProblem(conn.hostKey) else null
                // The S3 region is the only server value kept: it was validated when the error was created.
                val region = mapped.s3Region.takeIf { kind == ErrorKind.S3_REGION_MISMATCH }
                val message = pinProblem ?: if (region != null) SmbErrors.s3RegionMessage(region) else SmbErrors.message(kind, conn.protocol)
                val error = SmbError(kind, message, kind.name, s3Region = region)
                failure = error
                steps += DiagStep(name, false, error.userMessage + "\n" + kind.name, System.currentTimeMillis() - t0)
                null
            }
        }
        fun fail() = DiagReport(steps, checkNotNull(failure))

        if (conn.protocol.isCloud) {
            val s = step(L.t("Cuenta de ${conn.protocol.label}", "${conn.protocol.label} account")) {
                val s = Remote.open(conn, creds.copy(password = password), knownHosts, 15)
                s to "${s.protocolInfo}${if (conn.username.isNotEmpty()) " · ${conn.username}" else ""}"
            } ?: return fail()
            try {
                step(L.t("Listar carpeta inicial", "List start folder")) { Unit to L.n(s.list(conn.path).size, "elemento" to "item", "elementos" to "items") } ?: return fail()
            } finally { s.close() }
            return DiagReport(steps, null)
        }

        if (conn.port !in 1..65535) {
            steps += DiagStep(L.t("Puerto", "Port"), false, L.t("Puerto no válido: ${conn.port}", "Invalid port: ${conn.port}"), 0)
            return DiagReport(steps, SmbErrors.of(ErrorKind.UNKNOWN, "invalid port ${conn.port}"))
        }

        val addrs = step("DNS", ErrorKind.HOST_NOT_FOUND) {
            val a = InetAddress.getAllByName(conn.host)
            a to a.joinToString { it.hostAddress ?: "?" }
        } ?: return fail()

        step("TCP ${conn.port}", ErrorKind.PORT_BLOCKED) {
            Socket().use { s -> s.connect(InetSocketAddress(addrs.first(), conn.port), tcpTimeoutMs) }
            Unit to L.t("Puerto ${conn.port} abierto", "Port ${conn.port} open")
        } ?: return fail()

        val hasKey = !(creds.privateKey ?: conn.privateKey).isNullOrBlank()
        if (conn.protocol.usesPassword && conn.username.isNotEmpty() && password.isNullOrEmpty() && !hasKey) {
            steps += DiagStep(L.t("Autenticación", "Authentication"), false, SmbErrors.message(ErrorKind.NO_PASSWORD), 0)
            return DiagReport(steps, SmbErrors.of(ErrorKind.NO_PASSWORD, "no password"))
        }

        if (conn.protocol != Protocol.SMB) {
            val s = step(L.t("Inicio de sesión ${conn.protocol.label}", "${conn.protocol.label} sign-in")) {
                val s = Remote.open(conn, creds.copy(password = password), knownHosts, 15)
                val user = conn.username.ifEmpty { L.t("anónimo", "anonymous") }
                val yes = if (s.isEncrypted) L.t("sí", "yes") else "no"
                s to L.t("${s.protocolInfo} · usuario $user · cifrado: $yes", "${s.protocolInfo} · user $user · encrypted: $yes")
            } ?: return fail()
            try {
                step(L.t("Listar carpeta inicial", "List start folder")) { val n = s.list(conn.path).size; Unit to L.n(n, "elemento" to "item", "elementos" to "items") } ?: return fail()
            } finally { s.close() }
            return DiagReport(steps, null)
        }

        val client = SMBClient(SmbConfigs.build(conn.encrypt, 15))
        val pwChars = (password ?: "").toCharArray()
        try {
            val connection = step(L.t("Negociación SMB", "SMB negotiation")) {
                val c = client.connect(conn.host, conn.port)
                c to L.t("Dialecto ", "Dialect ") + c.connectionContext.negotiatedProtocol.dialect.name
            } ?: return fail()

            val session = step(L.t("Autenticación", "Authentication")) {
                val auth = if (conn.username.isEmpty()) AuthenticationContext.guest()
                else AuthenticationContext(conn.username, pwChars, conn.domain.ifEmpty { null })
                val s = connection.authenticate(auth)
                s to L.t("Usuario ", "User ") + "${conn.domain.ifEmpty { "-" }}\\${conn.username.ifEmpty { L.t("invitado", "guest") }}"
            } ?: return fail()

            val share = step(L.t("Carpeta compartida", "Shared folder")) {
                val sh = session.connectShare(conn.share) as? DiskShare
                    ?: throw SmbErrors.of(ErrorKind.SHARE_NOT_FOUND, "${conn.share} is not a disk share")
                val enc = SmbEncryption.isEncrypted(session, sh)
                if (conn.encrypt && !enc) {
                    throw SmbErrors.of(ErrorKind.ENCRYPTION_UNSUPPORTED, "policy requires encryption; server negotiated clear text")
                }
                sh to "${conn.share} · " + L.t("cifrado SMB3: ", "SMB3 encryption: ") + (if (enc) L.t("sí", "yes") else "no")
            } ?: return fail()

            step(L.t("Listar carpeta inicial", "List start folder")) {
                val n = share.list(Paths.toSmb(conn.path)).count { it.fileName != "." && it.fileName != ".." }
                Unit to L.n(n, "elemento" to "item", "elementos" to "items")
            } ?: return fail()
            runCatching { share.close() }; runCatching { session.close() }; runCatching { connection.close() }
        } finally {
            runCatching { client.close() }
            pwChars.fill('\u0000')
        }
        return DiagReport(steps, null)
    }
}
