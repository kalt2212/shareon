package app.shareon.core.audit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Turns events into what each collector expects. Also the on-disk format of the queue ([toJson] / [fromJson]). */
object AuditCodec {
    const val VENDOR = "Shareon"
    private val json = Json { ignoreUnknownKeys = true }
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun isoTime(ms: Long): String = iso.format(Instant.ofEpochMilli(ms))

    /** Flat object, snake_case, empty fields left out. Field names follow common SIEM naming (user, device, path...). */
    fun toJson(e: AuditEvent): JsonObject = buildJsonObject {
        put("id", e.id)
        put("timestamp", isoTime(e.time))
        put("time_ms", e.time)
        put("vendor", VENDOR)
        put("event_type", e.action.key)
        put("event_name", e.action.title)
        put("outcome", e.outcome.key)
        put("severity", e.severity)
        fun opt(k: String, v: String) { if (v.isNotEmpty()) put(k, v) }
        opt("user", e.identity.user); opt("email", e.identity.email)
        opt("device", e.identity.device); opt("serial", e.identity.serial)
        opt("app_version", e.identity.appVersion); opt("platform", e.identity.platform)
        opt("connection_id", e.connectionId); opt("connection_name", e.connectionName)
        opt("protocol", e.protocol); opt("host", e.host); opt("share", e.share)
        opt("path", e.path); opt("target", e.target)
        if (e.size >= 0) put("size", e.size)
        opt("detail", e.detail)
    }

    fun fromJson(o: JsonObject): AuditEvent? {
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val action = AuditAction.of(s("event_type")) ?: return null
        val outcome = AuditOutcome.of(s("outcome")) ?: return null
        return AuditEvent(
            id = s("id"), time = o["time_ms"]?.jsonPrimitive?.longOrNull ?: 0L, action = action, outcome = outcome,
            identity = AuditIdentity(s("user"), s("email"), s("device"), s("serial"), s("app_version"), s("platform").ifEmpty { "android" }),
            connectionId = s("connection_id"), connectionName = s("connection_name"), protocol = s("protocol"), host = s("host"),
            share = s("share"), path = s("path"), target = s("target"), size = o["size"]?.jsonPrimitive?.longOrNull ?: -1L, detail = s("detail"),
        )
    }

    fun parseLine(line: String): AuditEvent? =
        runCatching { (json.parseToJsonElement(line) as? JsonObject)?.let(::fromJson) }.getOrNull()

    /** Request body for an HTTPS collector, with its content type. */
    fun httpBody(events: List<AuditEvent>, format: AuditFormat): Pair<String, String> = when (format) {
        AuditFormat.JSON -> JsonArray(events.map(::toJson)).toString() to "application/json"
        // HEC accepts several envelopes concatenated in one request.
        AuditFormat.SPLUNK_HEC -> events.joinToString("\n") { hec(it).toString() } to "application/json"
        AuditFormat.CEF -> events.joinToString("\n") { cef(it) } to "text/plain; charset=utf-8"
    }

    fun hec(e: AuditEvent): JsonObject = buildJsonObject {
        put("time", e.time / 1000.0)
        if (e.identity.device.isNotEmpty()) put("host", e.identity.device)
        put("source", "shareon")
        put("sourcetype", "shareon:audit")
        put("event", toJson(e))
    }

    /** One ArcSight CEF:0 line. */
    fun cef(e: AuditEvent): String {
        val header = listOf("CEF:0", VENDOR, VENDOR, e.identity.appVersion.ifEmpty { "1" }, e.action.key, e.action.title, e.severity.toString())
            .joinToString("|") { h(it) }
        val ext = buildList {
            add("rt" to e.time.toString())
            add("act" to e.action.key)
            add("outcome" to e.outcome.key)
            add("externalId" to e.id)
            add("suser" to e.identity.user)
            add("suid" to e.identity.email)
            add("shost" to e.identity.device)
            add("deviceExternalId" to e.identity.serial)
            add("dhost" to e.host)
            add("app" to e.protocol)
            add("filePath" to e.path)
            add("fname" to e.path.substringAfterLast('/'))
            add("fsize" to if (e.size >= 0) e.size.toString() else "")
            add("cs1Label" to "share"); add("cs1" to e.share)
            add("cs2Label" to "connection"); add("cs2" to e.connectionName)
            add("cs3Label" to "target"); add("cs3" to e.target)
            add("cs4Label" to "platform"); add("cs4" to e.identity.platform)
            add("msg" to e.detail)
        }.filter { (_, v) -> v.isNotEmpty() }
        // A label without its value is noise: drop csNLabel when csN is empty.
        val keys = ext.map { it.first }.toSet()
        return header + "|" + ext.filter { (k, _) -> !k.endsWith("Label") || k.removeSuffix("Label") in keys }
            .joinToString(" ") { (k, v) -> "$k=${x(v)}" }
    }

    /**
     * RFC 5424 syslog message with the CEF or JSON payload, framed for TLS transport (RFC 5425: "LEN SP MSG").
     * Facility local4 (20), severity mapped from the CEF one.
     */
    fun syslogFrame(e: AuditEvent, format: AuditFormat): String {
        val sev = when { e.severity >= 7 -> 3; e.severity >= 5 -> 4; e.severity >= 3 -> 5; else -> 6 }
        val host = e.identity.device.replace(Regex("[^\\x21-\\x7e]"), "_").take(255).ifEmpty { "-" }
        val payload = if (format == AuditFormat.CEF) cef(e) else toJson(e).toString()
        val msg = "<${20 * 8 + sev}>1 ${isoTime(e.time)} $host shareon - ${e.action.key} - $payload"
        return "${msg.toByteArray(Charsets.UTF_8).size} $msg"
    }

    /** CEF header escaping. */
    private fun h(s: String) = s.replace("\\", "\\\\").replace("|", "\\|").replace(Regex("[\\r\\n]+"), " ")

    /** CEF extension value escaping. */
    private fun x(s: String) = s.replace("\\", "\\\\").replace("=", "\\=").replace("\r", "\\r").replace("\n", "\\n")
}
