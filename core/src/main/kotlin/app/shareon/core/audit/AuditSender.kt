package app.shareon.core.audit

import app.shareon.core.androidProfileStore
import app.shareon.core.platformTrust
import app.shareon.core.ProfileSocketFactory
import java.security.KeyStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Delivers one batch. Throws on failure; the batch then stays queued. */
fun interface AuditSender {
    fun send(events: List<AuditEvent>)
}

/** Thrown when the collector refuses the batch because of its size (413): the shipper retries with smaller ones. */
class AuditTooLargeException : IOException("413 Payload Too Large")

class HttpAuditSender(
    private val settings: AuditSettings,
    client: OkHttpClient = DEFAULT_CLIENT,
) : AuditSender {
    private val transport = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    override fun send(events: List<AuditEvent>) {
        val (body, type) = AuditCodec.httpBody(events, settings.format)
        val req = Request.Builder().url(settings.endpoint).post(body.toRequestBody(type.toMediaType()))
            .header("User-Agent", "Shareon/${settings.identity.appVersion.ifEmpty { "1" }} (${settings.identity.platform})")
            .apply { settings.authHeader()?.let { (k, v) -> header(k, v) } }
            .build()
        if (!req.url.isHttps && req.url.host !in AuditSettings.LOOPBACK) throw IOException("Audit requires HTTPS")
        transport.newCall(req).execute().use { r ->
            if (r.code == 413) throw AuditTooLargeException()
            // Only the status: a collector's error page could echo the token back.
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
        }
    }

    companion object {
        val DEFAULT_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).build()
        }
    }
}

/**
 * Syslog over TLS (RFC 5425), the usual input of QRadar, ArcSight, rsyslog/syslog-ng relays and the Sentinel
 * AMA forwarder. The server certificate is checked against the device trust store (company CAs pushed by the MDM
 * included) and the host name verified.
 */
class SyslogTlsSender(
    private val settings: AuditSettings,
    private val factory: SocketFactory = SSLSocketFactory.getDefault(),
) : AuditSender {
    override fun send(events: List<AuditEvent>) {
        factory.createSocket().use { s ->
            s.soTimeout = 30_000
            s.connect(InetSocketAddress(settings.host, settings.port), 15_000)
            if (s is SSLSocket) {
                s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                s.startHandshake()
            }
            val out = s.getOutputStream().buffered()
            events.forEach { out.write(AuditCodec.syslogFrame(it, settings.format).toByteArray(Charsets.UTF_8)) }
            out.flush()
        }
    }
}

fun senderFor(settings: AuditSettings): AuditSender = when (settings.transport) {
    AuditTransport.HTTPS -> HttpAuditSender(settings)
    AuditTransport.SYSLOG_TLS -> SyslogTlsSender(settings)
}

/** Called only for the current collector from managed restrictions. Never share its client with cloud. */
fun managedSenderFor(settings: AuditSettings): AuditSender = managedSenderFor(settings, ::androidProfileStore)

internal fun managedSenderFor(settings: AuditSettings, store: () -> KeyStore): AuditSender {
    if (settings.endpoint.startsWith("http://", ignoreCase = true)) return senderFor(settings)
    // Resolve inside send so an unavailable store leaves the verified batch queued.
    val sender by lazy {
        try {
            val sockets = ProfileSocketFactory { platformTrust(store()) }
            when (settings.transport) {
                AuditTransport.HTTPS -> HttpAuditSender(settings,
                    HttpAuditSender.DEFAULT_CLIENT.newBuilder().sslSocketFactory(sockets, platformTrust(store())).build())
                AuditTransport.SYSLOG_TLS -> SyslogTlsSender(settings, sockets)
            }
        } catch (_: Exception) {
            throw IOException("Profile trust unavailable")
        }
    }
    return AuditSender { events ->
        try {
            sender.send(events)
        } catch (_: javax.net.ssl.SSLException) {
            throw IOException("Audit TLS rejected")
        }
    }
}

data class FlushResult(val sent: Int, val remaining: Int, val error: String?) {
    /** User-facing delivery result; kept separate from diagnostic transport details. */
    fun userSummary(): String = error?.let { app.shareon.core.L.t("No se han podido enviar. Revisa la conectividad y configuración del colector.", "Couldn't send. Review collector connectivity and configuration.") }
        ?: app.shareon.core.L.t("$sent eventos enviados", "$sent events sent")
}

/** Drains [log] through [sender] in batches, oldest first. Stops at the first failure (the rest is kept). */
object AuditShipper {
    fun flush(
        log: AuditLog, sender: AuditSender, batch: Int = 200, maxBatches: Int = 50,
        verify: ((AuditEvent, String?) -> Boolean)? = null,
    ): FlushResult {
        var sent = 0
        var size = batch
        repeat(maxBatches) {
            val entries = log.peekEntries(size)
            if (entries.isEmpty()) return FlushResult(sent, 0, null)
            val events = entries.map { it.event }
            try {
                if (verify != null && entries.any { !verify(it.event, it.proof) }) {
                    throw IOException("Could not verify audit batch provenance")
                }
                sender.send(events)
            } catch (e: AuditTooLargeException) {
                if (size == 1) {
                    // A single event the collector will never take: drop it rather than block the queue forever.
                    try {
                        log.remove(events)
                        log.dropped++
                    } catch (e: IOException) {
                        return FlushResult(sent, log.size(), "Could not update audit queue")
                    }
                    return@repeat
                }
                size = maxOf(1, size / 2); return@repeat
            } catch (e: Exception) {
                return FlushResult(sent, log.size(), "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(200))
            }
            sent += events.size
            try {
                log.remove(events)
            } catch (e: IOException) {
                return FlushResult(sent, log.size(), "Could not update audit queue")
            }
        }
        return FlushResult(sent, log.size(), null)
    }
}
