package app.shareon.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Simulated S3 servers: what the user reads when the region is wrong (ADR-120). */
class S3RegionMismatchTest {
    private val server = MockWebServer()
    private var language = false

    @Before fun start() { language = L.es; L.es = true; server.start() }
    @After fun stop() { L.es = language; server.shutdown() }

    private val conn get() = SmbConnection("fixture", "S3", server.hostName, "qa-bucket", domain = "us-east-1",
        username = "qa-key-id", encrypt = false, port = server.port, protocol = Protocol.S3)

    private fun body(code: String, extra: String = "") =
        "<?xml version=\"1.0\"?><Error><Code>$code</Code><Message>qa-server-text</Message>$extra</Error>"

    private fun reply(status: Int, code: String? = null, extra: String = "", bucketRegion: String? = null) =
        MockResponse().setResponseCode(status).apply {
            code?.let { setBody(body(it, extra)) }
            bucketRegion?.let { setHeader("x-amz-bucket-region", it) }
        }

    private fun emptyBucket() = MockResponse().setBody("<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>")

    private fun openError(response: MockResponse): SmbError {
        server.enqueue(response)
        return runCatching { S3Session.open(conn, "qa-secret", 5).close() }.exceptionOrNull() as SmbError
    }

    private fun assertMismatch(error: SmbError, region: String?) {
        assertEquals("S3_REGION_MISMATCH", error.kind.name)
        assertTrue(error.userMessage, error.userMessage.contains("La región de esta conexión no coincide"))
        if (region == null) assertFalse(error.userMessage, error.userMessage.contains("La correcta es"))
        else assertTrue(error.userMessage, error.userMessage.contains("La correcta es $region."))
        assertFalse(error.toString(), error.toString().contains("qa-server-text"))
    }

    @Test fun permanentRedirectNamesTheRegionFromTheHeader() =
        assertMismatch(openError(reply(301, "PermanentRedirect", bucketRegion = "eu-west-1")), "eu-west-1")

    @Test fun temporaryRedirectNamesTheRegionFromTheHeader() =
        assertMismatch(openError(reply(307, "TemporaryRedirect", bucketRegion = "eu-south-2")), "eu-south-2")

    @Test fun permanentRedirectSentWith307IsAlsoAMismatch() =
        assertMismatch(openError(reply(307, "PermanentRedirect")), null)

    @Test fun redirectWithoutRegionStillExplainsTheMismatch() =
        assertMismatch(openError(reply(301, "PermanentRedirect")), null)

    @Test fun malformedAuthorizationNamesTheRegionFromTheBody() =
        assertMismatch(openError(reply(400, "AuthorizationHeaderMalformed", "<Region>eu-central-1</Region>")), "eu-central-1")

    @Test fun messageIsAlsoInEnglish() {
        L.es = false
        val message = openError(reply(301, "PermanentRedirect", bucketRegion = "eu-west-1")).userMessage
        assertTrue(message, message.contains("region doesn't match"))
        assertTrue(message, message.contains("The correct region is eu-west-1."))
    }

    /** HEAD replies have no body: the header is the only hint. */
    @Test fun headRepliesUseTheHeaderAlone() {
        server.enqueue(emptyBucket())
        S3Session.open(conn, "qa-secret", 5).use { session ->
            for (status in listOf(301, 400)) {
                server.enqueue(reply(status, bucketRegion = "eu-west-1"))
                assertMismatch(runCatching { session.stat("file.txt") }.exceptionOrNull() as SmbError, "eu-west-1")
            }
        }
    }

    @Test fun textThatIsNotARegionIsNeverShown() {
        for (odd in listOf("qa-host.invalid", "https://qa-host.invalid/x", "call qa support", "a".repeat(80))) {
            val error = openError(reply(301, "PermanentRedirect", bucketRegion = odd))
            assertMismatch(error, null)
            assertFalse(error.toString(), error.toString().contains(odd))
        }
    }

    @Test fun diagnosticsShowsTheSameMessageAsTheSession() {
        val replies = listOf(
            { reply(301, "PermanentRedirect", bucketRegion = "eu-west-1") },
            { reply(307, "TemporaryRedirect") },
            { reply(400, "AuthorizationHeaderMalformed", "<Region>eu-central-1</Region>") },
        )
        for (next in replies) {
            val direct = openError(next())
            // The TCP step opens and closes a connection without sending a request.
            server.enqueue(next())
            val report = Diagnostics.run(conn, "qa-secret")
            assertEquals("S3_REGION_MISMATCH", report.error?.kind?.name)
            assertEquals(direct.userMessage, report.error?.userMessage)
            assertEquals(direct.userMessage + "\nS3_REGION_MISMATCH", report.steps.last().detail)
            assertFalse(report.toString().contains("qa-server-text"))
        }
    }

    @Test fun otherFailuresKeepTheirMessages() {
        val cases = listOf(
            reply(403, "SignatureDoesNotMatch", bucketRegion = "us-east-1") to ErrorKind.AUTH_FAILED,
            reply(403, "InvalidAccessKeyId") to ErrorKind.AUTH_FAILED,
            reply(400, "AuthorizationHeaderMalformed") to ErrorKind.AUTH_FAILED,
            // The region is already the expected one: something else is malformed.
            reply(400, "AuthorizationHeaderMalformed", "<Region>us-east-1</Region>") to ErrorKind.AUTH_FAILED,
            reply(404, "NoSuchBucket") to ErrorKind.SHARE_NOT_FOUND,
            reply(403, "AccessDenied", bucketRegion = "eu-west-1") to ErrorKind.ACCESS_DENIED,
            // A plain redirect (for example a proxy sending HTTP to HTTPS) says nothing about regions.
            reply(301) to ErrorKind.SHARE_NOT_FOUND,
        )
        for ((response, kind) in cases) {
            val error = openError(response)
            assertEquals(kind, error.kind)
            assertEquals(SmbErrors.message(kind), error.userMessage)
        }
    }

    @Test fun neverFollowsTheRedirectNorRetriesWithAnotherRegion() {
        MockWebServer().use { other ->
            other.start()
            assertMismatch(openError(reply(307, "TemporaryRedirect", bucketRegion = "eu-west-1")
                .setHeader("Location", other.url("/qa-bucket/").toString())), "eu-west-1")
            assertEquals(0, other.requestCount)
            assertEquals(1, server.requestCount)
            val authorization = server.takeRequest().getHeader("Authorization").orEmpty()
            assertTrue(authorization.contains("/us-east-1/s3/aws4_request"))
        }
    }
}
