package app.shareon.core

import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditCodec
import app.shareon.core.audit.AuditEvent
import app.shareon.core.audit.AuditFormat
import app.shareon.core.audit.AuditIdentity
import app.shareon.core.audit.AuditLog
import app.shareon.core.audit.AuditOutcome
import app.shareon.core.audit.AuditSender
import app.shareon.core.audit.AuditSettings
import app.shareon.core.audit.AuditShipper
import app.shareon.core.audit.AuditTransport
import app.shareon.core.audit.HttpAuditSender
import app.shareon.core.audit.SyslogTlsSender
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import javax.net.SocketFactory
import kotlin.concurrent.thread

class AuditTest {

    @Before fun spanish() { L.es = true }

    private val who = AuditIdentity(user = "adri", email = "adri@empresa.es", device = "Pixel de Adri", serial = "SN1", appVersion = "1.1.0")

    private fun ev(i: Int = 0, action: AuditAction = AuditAction.EXPORT_SHARE, outcome: AuditOutcome = AuditOutcome.SUCCESS) = AuditEvent(
        id = "e$i", time = 1_761_650_000_000L + i, action = action, outcome = outcome, identity = who,
        connectionId = "managed-1", connectionName = "Azure", protocol = "smb", host = "cuenta.file.core.windows.net",
        share = "share1", path = "docs/Nóminas|2026=final.pdf", size = 1234, detail = "línea1\nlínea2",
    )

    private fun tmp(): File = Files.createTempDirectory("audit").toFile()

    // ---- settings -----------------------------------------------------------------------------

    @Test fun noEndpointMeansAuditOff() {
        val s = ConfigParser.parse(mapOf("smb_host" to "srv", "smb_share" to "s"))
        assertNull(s.policy.audit)
        assertEquals(Policy(), s.policy.copy(allowedProtocols = Protocol.entries.toSet()))
    }

    @Test fun parsesEndpointFormatTokenAndIdentity() {
        val s = ConfigParser.parse(mapOf(
            "audit_endpoint" to "https://siem.empresa.es/ingest", "audit_format" to "CEF", "audit_token" to "abc",
            "audit_include_paths" to "false", "user_name" to "adri", "user_email" to "a@e.es", "device_serial" to "SN9",
        ), fallbackDeviceName = "Pixel", appVersion = "1.1.0")
        val a = s.policy.audit!!
        assertEquals(AuditTransport.HTTPS, a.transport)
        assertEquals(AuditFormat.CEF, a.format)
        assertFalse(a.includePaths)
        assertEquals(AuditIdentity("adri", "a@e.es", "Pixel", "SN9", "1.1.0"), a.identity)
        assertEquals("Authorization" to "Bearer abc", a.authHeader())
        assertEquals("••••••", s.rawMasked["audit_token"])
        assertTrue(s.warnings.isEmpty())
    }

    @Test fun syslogTlsDefaultsToCefAndPort6514() {
        val a = ConfigParser.parse(mapOf("audit_endpoint" to "tls://qradar.local")).policy.audit!!
        assertEquals(AuditTransport.SYSLOG_TLS, a.transport)
        assertEquals(AuditFormat.CEF, a.format)
        assertEquals("qradar.local", a.host)
        assertEquals(6514, a.port)
        assertEquals(1514, ConfigParser.parse(mapOf("audit_endpoint" to "syslog+tls://10.0.0.5:1514")).policy.audit!!.port)
    }

    @Test fun refusesUnencryptedEndpoints() {
        for (e in listOf("http://siem.empresa.es/in", "udp://10.0.0.1:514", "tcp://10.0.0.1:514", "no es url")) {
            val s = ConfigParser.parse(mapOf("audit_endpoint" to e))
            assertNull(e, s.policy.audit)
            assertTrue(e, s.warnings.any { "audit_endpoint" in it })
        }
        assertNotNull(ConfigParser.parse(mapOf("audit_endpoint" to "http://localhost:8080/x")).policy.audit)
    }

    @Test fun authHeaderForms() {
        fun h(t: String, f: AuditFormat = AuditFormat.JSON) =
            AuditSettings("https://x", AuditTransport.HTTPS, f, t).authHeader()
        assertEquals("Authorization" to "Splunk abc", h("abc", AuditFormat.SPLUNK_HEC))
        assertEquals("Authorization" to "Basic dXNlcjpwYXNz", h("Basic dXNlcjpwYXNz"))
        assertEquals("DD-API-KEY" to "k123", h("DD-API-KEY: k123"))
        assertEquals("Authorization" to "Bearer user:pass", h("user:pass"))
        assertNull(AuditSettings("https://x", AuditTransport.HTTPS, AuditFormat.JSON, " ").authHeader())
    }

    // ---- formats ------------------------------------------------------------------------------

    @Test fun jsonRoundTripsThroughTheQueueFormat() {
        val e = ev(3, AuditAction.DELETE, AuditOutcome.BLOCKED)
        val o = AuditCodec.toJson(e)
        assertEquals("file_delete", o["event_type"]!!.jsonPrimitive.content)
        assertEquals("blocked", o["outcome"]!!.jsonPrimitive.content)
        assertEquals("7", o["severity"]!!.jsonPrimitive.content)
        assertEquals("2025-10-28T11:13:20.003Z", o["timestamp"]!!.jsonPrimitive.content)
        assertEquals(e, AuditCodec.parseLine(o.toString()))
        assertNull(AuditCodec.parseLine("{roto"))
    }

    @Test fun cefEscapesHeaderAndExtension() {
        val line = AuditCodec.cef(ev().copy(identity = who.copy(appVersion = "1|2")))
        assertTrue(line, line.startsWith("CEF:0|Shareon|Shareon|1\\|2|export_share|File shared to another app|6|"))
        assertTrue(line, "filePath=docs/Nóminas|2026\\=final.pdf" in line)
        assertTrue(line, "fname=Nóminas|2026\\=final.pdf" in line)
        assertTrue(line, "msg=línea1\\nlínea2" in line)
        assertTrue(line, "suser=adri" in line && "shost=Pixel de Adri" in line && "dhost=cuenta.file.core.windows.net" in line)
        assertFalse("single line", '\n' in line)
        assertFalse("no empty target label", "cs3Label" in line)
    }

    @Test fun splunkHecEnvelope() {
        val (body, type) = AuditCodec.httpBody(listOf(ev(1), ev(2)), AuditFormat.SPLUNK_HEC)
        assertEquals("application/json", type)
        val objs = body.lines().map { Json.parseToJsonElement(it) as JsonObject }
        assertEquals(2, objs.size)
        assertEquals("shareon:audit", objs[0]["sourcetype"]!!.jsonPrimitive.content)
        assertEquals("e2", (objs[1]["event"] as JsonObject)["id"]!!.jsonPrimitive.content)
    }

    @Test fun syslogFrameHasOctetCountingAndPriority() {
        val f = AuditCodec.syslogFrame(ev(0, AuditAction.DELETE, AuditOutcome.BLOCKED), AuditFormat.CEF)
        val len = f.substringBefore(' ').toInt()
        val msg = f.substringAfter(' ')
        assertEquals(len, msg.toByteArray(Charsets.UTF_8).size)
        assertTrue(msg, msg.startsWith("<163>1 2025-10-28T11:13:20.000Z Pixel_de_Adri shareon - file_delete - CEF:0|"))
    }

    // ---- queue --------------------------------------------------------------------------------

    @Test fun queuePersistsAndIsBounded() {
        val dir = tmp()
        val log = AuditLog(File(dir, "audit.jsonl"), maxEvents = 3)
        (1..5).forEach { log.append(ev(it)) }
        assertEquals(3, log.size())
        assertEquals(2L, log.dropped)
        val reopened = AuditLog(File(dir, "audit.jsonl"), maxEvents = 3)
        assertEquals(listOf("e3", "e4", "e5"), reopened.peek(10).map { it.id })
        reopened.remove(reopened.peek(2))
        assertEquals(listOf("e5"), AuditLog(File(dir, "audit.jsonl")).peek(10).map { it.id })
    }

    @Test fun boundedQueueAndRewriteRetainLocalProofs() {
        val file = File(tmp(), "audit.jsonl")
        val log = AuditLog(file, maxEvents = 2)
        (1..3).forEach { log.append(ev(it), "fixture-proof-$it") }
        val reopened = AuditLog(file)
        assertTrue(reopened.hasOnlyVerifiedEvents { event, proof ->
            proof == "fixture-proof-${event.id.removePrefix("e")}"
        })
        reopened.remove(reopened.peek(1))
        assertEquals(listOf("e3"), AuditLog(file).peek(10).map { it.id })
        assertTrue(AuditLog(file).hasOnlyVerifiedEvents { _, proof -> proof == "fixture-proof-3" })
    }

    @Test fun failedQueueRewriteKeepsCacheAndDiskInAgreement() {
        val file = File(tmp(), "audit.jsonl")
        val log = AuditLog(file).apply { append(ev(1), "fixture-proof") }
        val expected = log.peek(10)
        val temp = File(file.path + ".tmp")
        assertTrue(temp.mkdir())
        val delivered = mutableListOf<AuditEvent>()

        val result = AuditShipper.flush(log, AuditSender { delivered += it })

        assertEquals(expected, delivered)
        assertEquals(1, result.sent)
        assertEquals("Could not update audit queue", result.error)
        assertEquals(expected, log.peek(10))
        assertEquals(expected, AuditLog(file).peek(10))
        assertTrue(log.hasOnlyVerifiedEvents { _, proof -> proof == "fixture-proof" })
        assertTrue(temp.delete())
    }

    @Test fun failedCounterCleanupReloadsTheDeletedQueueFromDisk() {
        val file = File(tmp(), "audit.jsonl")
        val log = AuditLog(file).apply { append(ev(1)) }
        val counter = File(file.path + ".dropped")
        assertTrue(counter.mkdir())
        File(counter, "fixture").writeText("fixture")

        assertFalse(log.clear())

        assertEquals(0, log.size())
        assertEquals(0, AuditLog(file).size())
        assertTrue(counter.deleteRecursively())
        assertTrue(log.clear())
    }

    // ---- delivery -----------------------------------------------------------------------------

    @Test fun collectorRedirectKeepsBatchAndNeverForwardsCredentials() {
        for (code in listOf(302, 307, 308)) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", server.url("/other")))
                server.enqueue(MockResponse())
                val settings = AuditSettings(server.url("/ingest").toString(), AuditTransport.HTTPS, AuditFormat.JSON, "fixture", identity = who)
                val log = AuditLog(File(tmp(), "queue")).apply { append(ev(1)) }
                val result = AuditShipper.flush(log, HttpAuditSender(settings))
                assertEquals("HTTP $code", 1, server.requestCount)
                assertEquals("IOException: HTTP $code", result.error)
                assertEquals(listOf(ev(1)), log.peek(1))
            }
        }
    }

    @Test fun senderRejectsNonLoopbackHttpEvenForDirectSettings() {
        var calls = 0
        val client = okhttp3.OkHttpClient.Builder().addInterceptor {
            calls++
            throw java.io.IOException("unexpected request")
        }.build()
        val settings = AuditSettings("http://collector.invalid/", AuditTransport.HTTPS, AuditFormat.JSON, "fixture", identity = who)
        val log = AuditLog(File(tmp(), "queue")).apply { append(ev()) }
        val result = AuditShipper.flush(log, HttpAuditSender(settings, client))
        assertEquals(0, calls)
        assertEquals(1, result.remaining)
        assertNotNull(result.error)
    }

    @Test fun httpsDeliveryKeepsEventsUntilAccepted() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(200))
            server.start()
            val settings = AuditSettings(server.url("/ingest").toString(), AuditTransport.HTTPS, AuditFormat.JSON, "t0k", identity = who)
            val log = AuditLog(File(tmp(), "a.jsonl")).apply { append(ev(1)); append(ev(2)) }

            val r1 = AuditShipper.flush(log, HttpAuditSender(settings))
            assertEquals(0, r1.sent); assertEquals(2, r1.remaining); assertEquals("IOException: HTTP 503", r1.error)

            val r2 = AuditShipper.flush(log, HttpAuditSender(settings))
            assertEquals(2, r2.sent); assertEquals(0, r2.remaining); assertNull(r2.error)

            server.takeRequest()
            val req = server.takeRequest()
            assertEquals("Bearer t0k", req.getHeader("Authorization"))
            assertEquals(listOf("e1", "e2"), (Json.parseToJsonElement(req.body.readUtf8()) as JsonArray).map { (it as JsonObject)["id"]!!.jsonPrimitive.content })
        }
    }

    @Test fun payloadTooLargeSplitsTheBatch() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(413))
            repeat(2) { server.enqueue(MockResponse().setResponseCode(200)) }
            server.start()
            val settings = AuditSettings(server.url("/").toString(), AuditTransport.HTTPS, AuditFormat.CEF)
            val log = AuditLog(File(tmp(), "a.jsonl")).apply { (1..4).forEach { append(ev(it)) } }
            val r = AuditShipper.flush(log, HttpAuditSender(settings), batch = 4)
            assertEquals(4, r.sent); assertEquals(0, log.size())
            server.takeRequest()
            assertEquals(2, server.takeRequest().body.readUtf8().lines().size)
        }
    }

    @Test fun syslogSenderWritesFramedMessages() {
        ServerSocket(0).use { ss ->
            var received = ""
            val t = thread { ss.accept().use { received = it.getInputStream().readBytes().toString(Charsets.UTF_8) } }
            val settings = AuditSettings("tls://127.0.0.1:${ss.localPort}", AuditTransport.SYSLOG_TLS, AuditFormat.JSON, identity = who)
            SyslogTlsSender(settings, SocketFactory.getDefault()).send(listOf(ev(1), ev(2)))
            t.join(5000)
            val first = AuditCodec.syslogFrame(ev(1), AuditFormat.JSON)
            assertTrue(received.startsWith(first))
            assertEquals(first + AuditCodec.syslogFrame(ev(2), AuditFormat.JSON), received)
        }
    }

    @Test fun hashedPathsAreStableAndOpaque() {
        val h = AuditSettings.hashPath("docs/Nóminas.pdf")
        assertTrue(h.startsWith("sha256:") && h.length == 7 + 24)
        assertEquals(h, AuditSettings.hashPath("docs/Nóminas.pdf"))
        assertFalse("Nóminas" in h)
    }

    /** ADR-40: an unrecognised yes/no warns, only when audit is on, and never repeats the text received. */
    @Test fun unrecognizedIncludePathsWarnsOnlyWhenAuditIsOn() {
        val on = ConfigParser.parse(mapOf("audit_endpoint" to "https://siem.invalid/in", "audit_include_paths" to "ture"))
        assertTrue(on.policy.audit!!.includePaths)
        assertEquals(listOf("audit_include_paths: valor no reconocido, se usa true"), on.warnings)

        val off = ConfigParser.parse(mapOf("audit_include_paths" to "ture"))
        assertNull(off.policy.audit)
        assertTrue(off.warnings.isEmpty())
    }
}
