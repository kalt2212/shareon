package app.shareon.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Digest algorithm choice (ADR-80): SHA-256 whenever offered, MD5 only as a flagged last resort. */
class HttpAuthDigestTest {
    private val server = MockWebServer().apply { start() }
    @After fun stop() = server.shutdown()

    private val user = "qa-digest-user"
    private val password = "qa-digest-password"
    private fun challenge(algorithm: String?) =
        "Digest realm=\"qa\", nonce=\"qa-nonce\", qop=\"auth\"" + (algorithm?.let { ", algorithm=$it" } ?: "")
    private val multistatus = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/</d:href>""" +
        """<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response></d:multistatus>"""

    private fun open(vararg challenges: String?): WebDavSession {
        server.enqueue(MockResponse().setResponseCode(401).apply { challenges.forEach { addHeader("WWW-Authenticate", challenge(it)) } })
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        return WebDavSession.open(c, password)
    }

    /** The Authorization header the client signed, checked against RFC 7616 with the given hash. */
    private fun signedWith(hash: String): Map<String, String> {
        server.takeRequest()
        val auth = server.takeRequest().getHeader("Authorization")!!
        assertTrue(auth.startsWith("Digest "))
        val p = HttpAuth.parseParams(auth.substring(7))
        fun h(s: String) = MessageDigest.getInstance(hash).digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        val ha1 = h("$user:qa:$password"); val ha2 = h("PROPFIND:${p["uri"]}")
        assertEquals(h("$ha1:qa-nonce:${p["nc"]}:${p["cnonce"]}:auth:$ha2"), p["response"])
        return p
    }

    @Test fun sha256WinsWhenTheServerOffersBoth() {
        for (order in listOf(arrayOf("MD5", "SHA-256"), arrayOf("SHA-256", "MD5"), arrayOf(null, "SHA-256"))) {
            open(*order).use { s ->
                assertEquals("SHA-256", signedWith("SHA-256")["algorithm"])
                assertFalse(s.protocolInfo.contains("MD5"))
            }
        }
    }

    @Test fun md5OnlyServerStillWorksButIsFlaggedWithoutSecretsOrAddresses() {
        for (alg in listOf("MD5", null)) {
            open(alg).use { s ->
                signedWith("MD5")
                val info = s.protocolInfo
                assertTrue(info.contains("MD5"))
                for (secret in listOf(user, password, server.hostName, server.port.toString(), "qa-nonce")) assertFalse(info.contains(secret))
            }
        }
    }

    private fun params(vararg kv: String) = mapOf("realm" to "qa", "nonce" to "n") + kv.toList().chunked(2).associate { it[0] to it[1] }

    @Test fun challengesWithoutNonceOrRealmAreSkipped() {
        val md5 = params("algorithm", "MD5", "qop", "auth")
        assertEquals(md5, HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256", "qop", "auth") - "nonce")))
        assertEquals(md5, HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256", "qop", "auth") - "realm")))
    }

    @Test fun aStaleOfferOfAnotherContextDoesNotReplaceTheCurrentOne() {
        server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", challenge("SHA-256")))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        server.enqueue(MockResponse().setResponseCode(401)
            .addHeader("WWW-Authenticate", challenge("MD5").replace("qa-nonce", "qa-nonce-2") + ", stale=true"))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        WebDavSession.open(c, password).use { s ->
            assertEquals(ErrorKind.AUTH_FAILED, (runCatching { s.list("") }.exceptionOrNull() as SmbError).kind)
            assertFalse(s.protocolInfo.contains("MD5"))
        }
        assertEquals(3, server.requestCount)
    }

    @Test fun unsupportedAlgorithmsAreNeverSignedAsMd5() {
        assertNull(HttpAuth.strongestDigest(listOf(params("algorithm", "SHA-512-256", "qop", "auth"))))
        assertEquals("SHA-256-sess", HttpAuth.strongestDigest(listOf(
            params("algorithm", "SHA-512-256"), params("algorithm", "MD5"), params("algorithm", "SHA-256-sess", "qop", "auth"),
        ))!!["algorithm"])
    }

    @Test fun challengesWithoutAuthQopAreSkipped() {
        val md5 = params("algorithm", "MD5", "qop", "auth")
        assertEquals(md5, HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256", "qop", "auth-int"))))
        assertEquals("SHA-256", HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256", "qop", "auth-int, auth")))!!["algorithm"])
        assertEquals("SHA-256", HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256")))!!["algorithm"])
        // -sess needs the cnonce, which is only sent with qop: without qop it cannot be answered.
        assertEquals(md5, HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256-sess"))))
        assertEquals("SHA-256-sess", HttpAuth.strongestDigest(listOf(md5, params("algorithm", "SHA-256-sess", "qop", "auth")))!!["algorithm"])
    }

    @Test fun severalChallengesInOneHeaderFieldAreSeparated() {
        for (second in listOf("MD5", "SHA-512-256")) {
            server.enqueue(MockResponse().setResponseCode(401)
                .addHeader("WWW-Authenticate", "${challenge("SHA-256")}, ${challenge(second)}"))
            server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
            val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
            WebDavSession.open(c, password).use { s ->
                assertEquals("SHA-256", signedWith("SHA-256")["algorithm"]); assertFalse(s.protocolInfo.contains("MD5"))
            }
        }
    }

    @Test fun sessChallengeKeepsOneClientNonceForEveryRequest() {
        server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", challenge("SHA-256-sess")))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        WebDavSession.open(c, password).use { s -> s.list("") }
        server.takeRequest()
        val signed = (1..2).map { HttpAuth.parseParams(server.takeRequest().getHeader("Authorization")!!.substring(7)) }
        assertTrue(signed[0]["cnonce"]!!.isNotEmpty())
        assertEquals(signed[0]["cnonce"], signed[1]["cnonce"])
        fun h(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        for (p in signed) {   // RFC 7616 §3.4.2: -sess HA1 = H(H(user:realm:password):nonce:cnonce)
            val ha1 = h("${h("$user:qa:$password")}:qa-nonce:${p["cnonce"]}"); val ha2 = h("PROPFIND:${p["uri"]}")
            assertEquals(h("$ha1:qa-nonce:${p["nc"]}:${p["cnonce"]}:auth:$ha2"), p["response"])
        }
        assertEquals(listOf("00000001", "00000002"), signed.map { it["nc"] })
    }

    @Test fun staleRefreshWinsOverAFreshStrongerChallenge() {
        server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", challenge("MD5")))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        server.enqueue(MockResponse().setResponseCode(401)
            .addHeader("WWW-Authenticate", challenge("MD5").replace("qa-nonce", "qa-nonce-2") + ", stale=true")
            .addHeader("WWW-Authenticate", challenge("SHA-256").replace("qa-nonce", "qa-nonce-3")))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        WebDavSession.open(c, password).use { s -> s.list("") }
        repeat(3) { server.takeRequest() }
        assertEquals("qa-nonce-2", HttpAuth.parseParams(server.takeRequest().getHeader("Authorization")!!.substring(7))["nonce"])
    }

    @Test fun aFieldStartingWithDigestStillVetoesBasic() {
        server.enqueue(MockResponse().setResponseCode(401)
            .addHeader("WWW-Authenticate", "Basic realm=\"qa\"").addHeader("WWW-Authenticate", "DigestX realm=\"qa\""))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        assertEquals(ErrorKind.AUTH_FAILED, (runCatching { WebDavSession.open(c, password) }.exceptionOrNull() as SmbError).kind)
        assertEquals(1, server.requestCount)
    }

    @Test fun basicLaterInAFieldIsNotUsed() {
        server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Bearer realm=\"qa\", Basic realm=\"qa\""))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        val e = runCatching { WebDavSession.open(c, password) }.exceptionOrNull() as SmbError
        assertEquals(ErrorKind.AUTH_FAILED, e.kind); assertEquals(1, server.requestCount)
    }

    @Test fun unsupportedDigestOfferNeverFallsBackToBasic() {
        server.enqueue(MockResponse().setResponseCode(401)
            .addHeader("WWW-Authenticate", challenge("SHA-512-256")).addHeader("WWW-Authenticate", "Basic realm=\"qa\""))
        val c = SmbConnection("qa", "qa", server.hostName, "", username = user, port = server.port, protocol = Protocol.WEBDAV)
        val e = runCatching { WebDavSession.open(c, password) }.exceptionOrNull() as SmbError
        assertEquals(ErrorKind.AUTH_FAILED, e.kind)
        assertEquals(1, server.requestCount)   // no second request, so no Basic credentials were sent
    }
}
