package app.shareon.core

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import app.shareon.core.cloud.AccessTokens
import app.shareon.core.cloud.CloudHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class ErrorPrivacyTest {
    @Test fun completeUrisWithApostrophesDoNotLeavePrivateSuffixes() {
        val safe = SmbErrors.scrub("GET https://qa-host.invalid/O'Brien/qa-private-suffix?x=qa-query-value -> HTTP 503")
        assertEquals("GET [redacted URI] -> HTTP 503", safe)
    }

    @Test fun authorizationHeadersAreOpaqueForDigestAndOtherSchemes() {
        val raw = "HTTP 401\nAuthorization: Digest username=\"qa-digest-user\", nonce=\"qa-digest-nonce\", response=\"qa-digest-response\"\nProxy-Authorization: Custom qa-custom-credential\nHTTP 503"
        val safe = SmbErrors.scrub(raw)
        for (marker in listOf("qa-digest-user", "qa-digest-nonce", "qa-digest-response", "qa-custom-credential"))
            assertFalse(marker, safe.contains(marker))
        assertTrue(safe.contains("HTTP 401")); assertTrue(safe.contains("HTTP 503"))
    }

    @Test fun truncatingAnEscapedCredentialCannotExposeItsRemainingWords() {
        val prefix = "{\"access_token\":\"qa first qa-tail "
        val padding = 600 - "IOException: ".length - prefix.length - 1
        val error = SmbErrors.map(IOException(prefix + "x".repeat(padding) + "\\nqa-after-cut\"}"))
        assertFalse(error.technical, error.technical.contains("qa-tail"))
        assertFalse(error.technical, error.technical.contains("first"))
    }

    @Test fun cloudErrorBodyIsClassifiedButNeverReflected() {
        val body = "{\"message\":\"qa-private-server-owner\",\"arbitraryField\":\"qa-unlabelled-value\"}"
        var classified: Pair<Int,String>? = null
        val tokens = object : AccessTokens {
            override fun get(): String = throw AssertionError("No token request allowed")
            override fun invalidate(): Unit = throw AssertionError("No token invalidation allowed")
        }
        val http = CloudHttp(tokens, { code, text -> classified = code to text; ErrorKind.ACCESS_DENIED })
        try {
            val response = Response.Builder().request(Request.Builder().url("http://127.0.0.1/unused").build())
                .protocol(HttpProtocol.HTTP_1_1).code(403).message("Forbidden")
                .body(body.toResponseBody("application/json".toMediaType())).build()
            val failure = runCatching { http.check(response, "upload") }.exceptionOrNull()
            assertTrue(failure is SmbError)
            val error = failure as SmbError
            assertEquals(403 to body, classified)
            assertEquals(ErrorKind.ACCESS_DENIED, error.kind)
            assertEquals("upload -> HTTP 403", error.technical)
            assertFalse(error.toString().contains("qa-private-server-owner"))
            assertFalse(error.toString().contains("qa-unlabelled-value"))
        } finally { http.close() }
    }

    @Test fun redactionDoesNotChangeTypedOrExistingReconnectClassification() {
        val failures = listOf(
            java.net.UnknownHostException("https://qa-host.invalid/private") to ErrorKind.HOST_NOT_FOUND,
            java.net.ConnectException("https://qa-host.invalid/private") to ErrorKind.PORT_BLOCKED,
            javax.net.ssl.SSLHandshakeException("https://qa-host.invalid/private") to ErrorKind.CERTIFICATE,
            IOException("failure at https://qa-host.invalid/reset-private") to ErrorKind.DISCONNECTED,
            IOException("unexpected end of stream on https://qa-host.invalid/private") to ErrorKind.UNKNOWN,
        )
        for ((cause, expected) in failures) {
            val error = SmbErrors.map(cause)
            assertEquals(expected, error.kind); assertSame(cause, error.cause)
            assertFalse(error.technical.contains("qa-host")); assertFalse(error.technical.contains("private"))
        }
    }

    @Test fun directErrorFieldsAndIncompleteQuotedValuesAreSafe() {
        val error = SmbError(ErrorKind.UNKNOWN, "Invalid content://qa-provider/private-doc",
            """HTTP 500 {"access_token":"qa-truncated-value""")
        assertEquals("Invalid [redacted URI]", error.userMessage)
        assertEquals(error.userMessage, error.message)
        assertFalse(error.technical.contains("qa-truncated-value"))
        assertTrue(error.technical.contains("HTTP 500"))
        assertFalse(SmbErrors.of(ErrorKind.UNKNOWN, "x".repeat(800) + " password=qa-long-value").technical.contains("qa-long-value"))
        assertEquals(600, SmbErrors.of(ErrorKind.UNKNOWN, "x".repeat(800)).technical.length)
    }

    @Test fun credentialFieldsAndHeadersAreMaskedWithoutDroppingTheStatus() {
        val raw = """HTTP 403 {"password":"qa quoted pass", "access_token":"qa-access", "refresh_token":"qa-refresh", "client_secret":"qa-secret"}
Authorization: Bearer qa-bearer
Proxy-Authorization: Basic qa-basic
Cookie: session=qa-cookie; extra=qa-cookie-extra
private_key="qa-key-value"
-----BEGIN PRIVATE KEY-----
qa-private-key-body
-----END PRIVATE KEY-----"""
        val safe = SmbErrors.scrub(raw)
        for (marker in listOf("qa quoted pass", "qa-access", "qa-refresh", "qa-secret", "qa-bearer", "qa-basic", "qa-cookie", "qa-key-value", "qa-private-key-body"))
            assertFalse(marker, safe.contains(marker))
        assertTrue(safe, safe.contains("HTTP 403"))
        assertEquals(safe, SmbErrors.scrub(safe))
    }

    @Test fun typedErrorsRemoveCompleteUrisWithoutChangingCauseOrKind() {
        val cause = IOException("original synthetic cause")
        val error = SmbErrors.of(ErrorKind.DISCONNECTED,
            "PUT https://qa-user:qa-pass@qa-server.invalid/private-project?access_token=qa-token#qa-fragment -> HTTP 503", cause)
        assertEquals("PUT [redacted URI] -> HTTP 503", error.technical)
        assertEquals(ErrorKind.DISCONNECTED, error.kind)
        assertSame(cause, error.cause)
        for (marker in listOf("qa-user", "qa-pass", "qa-server", "private-project", "qa-token", "qa-fragment"))
            assertFalse(marker, error.toString().contains(marker))
    }
}
