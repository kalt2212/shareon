package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.TlsMaterial
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

internal fun tlsServer(kind: TlsMaterial.Kind = TlsMaterial.Kind.GOOD) = MockWebServer().apply {
    useHttps(TlsMaterial.context(kind).socketFactory, false)
}

abstract class CloudTlsTest {
    companion object {
        @JvmStatic @BeforeClass fun installTrust() = TlsMaterial.install()
        @JvmStatic @AfterClass fun restoreTrust() = TlsMaterial.restore()
    }
}

class CloudRedirectTest : CloudTlsTest() {
    private val tokens = object : AccessTokens {
        override fun get() = "fixture"
        override fun invalidate() = Unit
    }

    @Test fun downloadRefusesDowngradeOnFirstAndLaterHops() {
        tlsServer().use { source ->
            MockWebServer().use { target ->
                val cloud = CloudHttp(tokens, { _, _ -> ErrorKind.UNKNOWN })
                try {
                    for (secondHop in listOf(false, true)) {
                        if (secondHop) source.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/hop"))
                        source.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/file")))
                        target.enqueue(MockResponse())
                        val request = Request.Builder().url(source.url("/download")).build()
                        assertTrue(runCatching { cloud.execRedirectPlain(request, "download").close() }.isFailure)
                        assertEquals(0, target.requestCount)
                    }
                    assertEquals(3, source.requestCount)
                } finally {
                    cloud.close()
                }
            }
        }
    }

    @Test fun downloadRejectsUntrustedStorageCertificateBeforeAnyRequest() {
        tlsServer().use { source ->
            tlsServer(TlsMaterial.Kind.UNTRUSTED).use { target ->
                source.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/file")))
                target.enqueue(MockResponse())
                val cloud = CloudHttp(tokens, { _, _ -> ErrorKind.UNKNOWN })
                try {
                    val request = Request.Builder().url(source.url("/download")).build()
                    val failure = runCatching { cloud.execRedirectPlain(request, "download").close() }.exceptionOrNull()
                    assertEquals(ErrorKind.CERTIFICATE, app.shareon.core.SmbErrors.map(requireNotNull(failure)).kind)
                    assertEquals(1, source.requestCount)
                    assertEquals(0, target.requestCount)
                } finally {
                    cloud.close()
                }
            }
        }
    }

    @Test fun untrustedChainReceivesNeitherCloudRequestsNorTokenForms() {
        tlsServer(TlsMaterial.Kind.UNTRUSTED).use { target ->
            repeat(3) { target.enqueue(MockResponse().setBody("{}")) }
            val cloud = CloudHttp(tokens, { _, _ -> ErrorKind.UNKNOWN })
            val body = FormBody.Builder().add("fixture", "data").build()
            val request = Request.Builder().url(target.url("/upload")).post(body).build()
            try {
                assertTrue(runCatching { cloud.exec(request, "upload").close() }.isFailure)
                assertTrue(runCatching { cloud.execPlain(request, "upload").close() }.isFailure)
                assertTrue(runCatching { OAuthTokens.post(OkHttpClient(), target.url("/token").toString(), body) }.isFailure)
                assertEquals(0, target.requestCount)
            } finally {
                cloud.close()
            }
        }
    }
}
