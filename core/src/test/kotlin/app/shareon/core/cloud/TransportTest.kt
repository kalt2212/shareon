package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.SmbError
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class TransportTest {
    @Test fun cleartextIsRejectedBeforeGettingTokensOrSendingContent() {
        MockWebServer().use { server ->
            repeat(4) { server.enqueue(MockResponse().setBody("{}")) }
            var reads = 0
            val tokens = object : AccessTokens {
                override fun get(): String { reads++; return "fixture" }
                override fun invalidate() = Unit
            }
            val cloud = CloudHttp(tokens, { _, _ -> ErrorKind.UNKNOWN })
            val body = FormBody.Builder().add("fixture", "data").build()
            val request = Request.Builder().url(server.url("/upload")).post(body).build()
            try {
                val attempts = listOf(
                    runCatching { cloud.exec(request, "upload").close() },
                    runCatching { cloud.execPlain(request, "upload").close() },
                    runCatching { cloud.execRedirectPlain(request, "download").close() },
                    runCatching { OAuthTokens.post(OkHttpClient(), server.url("/token").toString(), body) },
                )
                assertEquals(0, server.requestCount)
                assertEquals(0, reads)
                assertEquals(listOf("Cloud requires HTTPS", "Cloud requires HTTPS", "Cloud requires HTTPS", "OAuth requires HTTPS"),
                    attempts.map { (it.exceptionOrNull() as SmbError).technical })
            } finally {
                cloud.close()
            }
        }
    }
}
