package app.shareon.core.cloud

import app.shareon.core.ErrorKind
import app.shareon.core.SmbError
import app.shareon.core.TokenStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64

/** All endpoints are fresh ephemeral loopback servers; all values below are new synthetic markers. */
class OAuthValidationTest : CloudTlsTest() {
    private fun response(body: String = """{"access_token":"qa-new-access","refresh_token":"qa-new-refresh","expires_in":3600}""") =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)
    private fun provider(server: MockWebServer) = OAuthProvider.DROPBOX.copy(tokenUrl = server.url("/synthetic-token").toString())
    private val app = OAuthApp("qa-new-client")
    private fun assertRejected(block: () -> Unit): SmbError {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("Expected typed OAuth rejection, got ${error?.javaClass?.simpleName ?: "success"}", error is SmbError)
        return error as SmbError
    }
    private fun form(body: String) = body.split('&').associate { part ->
        URLDecoder.decode(part.substringBefore('='), "UTF-8") to URLDecoder.decode(part.substringAfter('='), "UTF-8")
    }

    @Test fun validStateExchangesOnlyItsOwnPkceVerifier() {
        tlsServer().use { server ->
            server.enqueue(response())
            val p = provider(server); val request = OAuthFlow.start(p, app)
            val other = OAuthFlow.start(p, app)
            val store = TokenStore.Memory()
            OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store)
            val sent = form(server.takeRequest().body.readUtf8())
            assertEquals(request.verifier, sent["code_verifier"])
            assertNotEquals(other.verifier, sent["code_verifier"])
            assertEquals("qa-new-code", sent["code"])
            assertEquals(request.url.toHttpUrl().queryParameter("redirect_uri"), sent["redirect_uri"])
            assertTrue(store.get()!!.contains("qa-new-access"))
        }
    }
    @Test fun pkceUsesS256AndFreshStateAndVerifierPerAttempt() {
        for (p in listOf(OAuthProvider.DROPBOX, OAuthProvider.ONEDRIVE)) {
            val request = OAuthFlow.start(p, app); val next = OAuthFlow.start(p, app)
            assertNotEquals(request.state, next.state); assertNotEquals(request.verifier, next.verifier)
            assertTrue(request.verifier!!.matches(Regex("[A-Za-z0-9._~-]{43,128}")))
            val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(request.verifier!!.toByteArray(Charsets.US_ASCII)))
            val url = request.url.toHttpUrl()
            assertEquals("S256", url.queryParameter("code_challenge_method")); assertEquals(expected, url.queryParameter("code_challenge"))
        }
    }
    private fun badState(state: (OAuthRequest) -> String?) {
        tlsServer().use { server ->
            val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            assertEquals(ErrorKind.NEEDS_SIGN_IN, assertRejected { OAuthFlow.finish(p, app, request, "qa-new-code", state(request), store) }.kind)
            assertEquals(0, server.requestCount); assertNull(store.get())
        }
    }
    @Test fun missingStateNeverPostsOrStores() = badState { null }
    @Test fun differentStateNeverPostsOrStores() = badState { "qa-unrelated-state" }
    @Test fun anotherAttemptStateNeverPostsOrStores() = badState { OAuthFlow.start(OAuthProvider.DROPBOX, app).state }

    @Test fun attemptCannotSendVerifierToAnotherProviderEndpoint() {
        tlsServer().use { first -> tlsServer().use { other ->
            other.enqueue(response())
            val p = provider(first); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            assertRejected { OAuthFlow.finish(p.copy(tokenUrl = other.url("/other").toString()), app, request, "qa-new-code", request.state, store) }
            assertEquals(0, other.requestCount); assertNull(store.get())
        } }
    }
    @Test fun attemptCannotBeRedeemedWithAnotherClientConfiguration() {
        tlsServer().use { server ->
            server.enqueue(response()); val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            assertRejected { OAuthFlow.finish(p, OAuthApp("qa-other-client"), request, "qa-new-code", request.state, store) }
            assertEquals(0, server.requestCount); assertNull(store.get())
        }
    }
    @Test fun completedAttemptCannotBeRedeemedTwice() {
        tlsServer().use { server ->
            server.enqueue(response()); server.enqueue(response())
            val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store)
            val saved = store.get()
            assertRejected { OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store) }
            assertEquals(1, server.requestCount); assertEquals(saved, store.get())
        }
    }
    @Test fun tokenEndpointRedirectCannotForwardCodeVerifierOrClientSecret() {
        tlsServer().use { source -> tlsServer().use { target ->
            source.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target.url("/untrusted-destination")))
            target.enqueue(response())
            val p = provider(source); val configured = OAuthApp("qa-new-client", "qa-new-secret")
            val request = OAuthFlow.start(p, configured); val store = TokenStore.Memory()
            assertRejected { OAuthFlow.finish(p, configured, request, "qa-new-code", request.state, store) }
            assertEquals(0, target.requestCount); assertNull(store.get())
        } }
    }
    @Test fun untrustedTokenEndpointErrorTextIsNotExposed() {
        tlsServer().use { server ->
            val marker = "qa-new-sensitive-error-canary"
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"$marker"}"""))
            val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            val error = assertRejected { OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store) }
            assertFalse(error.technical.contains(marker)); assertNull(store.get())
        }
    }
    @Test fun malformedTokenJsonIsTypedAndDoesNotRetainResponseFragments() {
        tlsServer().use { server ->
            val marker = "qa-new-sensitive-json-canary"
            server.enqueue(response("{\"access_token\":\"$marker"))
            val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            val error = assertRejected { OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store) }
            assertFalse(error.technical.contains(marker))
            assertFalse(generateSequence<Throwable>(error) { it.cause }.any { it.message.orEmpty().contains(marker) })
            assertNull(store.get())
        }
    }
    private fun invalidResponse(body: String) {
        tlsServer().use { server ->
            server.enqueue(response(body)); val p = provider(server); val request = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            assertRejected { OAuthFlow.finish(p, app, request, "qa-new-code", request.state, store) }; assertNull(store.get())
        }
    }
    @Test fun blankAccessTokenIsNotStored() = invalidResponse("""{"access_token":"","expires_in":3600}""")
    @Test fun nonStringAccessTokenIsNotStored() = invalidResponse("""{"access_token":123,"expires_in":3600}""")
    @Test fun malformedExpiryIsNotTreatedAsInfiniteLifetime() = invalidResponse("""{"access_token":"qa-new-access","expires_in":"invalid"}""")
    @Test fun negativeExpiryIsNotTreatedAsInfiniteLifetime() = invalidResponse("""{"access_token":"qa-new-access","expires_in":-1}""")
    @Test fun overflowingExpiryIsNotStored() = invalidResponse("""{"access_token":"qa-new-access","expires_in":9223372036854775807}""")
    @Test fun zeroLifetimeIsExpiredAtTheClockNotInfinite() {
        val store = TokenStore.Memory()
        OAuthTokens.save(store, Json.parseToJsonElement("""{"access_token":"qa-new-access","expires_in":0}""").jsonObject, null, now = { 10_000L })
        assertEquals("10000", Json.parseToJsonElement(store.get()!!).jsonObject["expires_at"]!!.jsonPrimitive.content)
    }
    @Test fun omittedLifetimePreservesUnknownExpiryContract() {
        val store = TokenStore.Memory()
        OAuthTokens.save(store, Json.parseToJsonElement("""{"access_token":"qa-new-access"}""").jsonObject, null, now = { 10_000L })
        assertEquals("0", Json.parseToJsonElement(store.get()!!).jsonObject["expires_at"]!!.jsonPrimitive.content)
    }
    @Test fun cancelledAttemptNeverPostsOrStores() {
        tlsServer().use { server ->
            server.enqueue(response()); val p = provider(server); val req = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            req.cancel()
            assertRejected { OAuthFlow.finish(p, app, req, "qa-new-code", req.state, store) }
            assertEquals(0, server.requestCount); assertNull(store.get())
        }
    }
    @Test fun cancellationDuringTokenExchangeCannotPersistTheLateResponse() {
        tlsServer().use { server ->
            val entered = java.util.concurrent.CountDownLatch(1); val reply = java.util.concurrent.CountDownLatch(1)
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    entered.countDown(); check(reply.await(3, java.util.concurrent.TimeUnit.SECONDS)); return response()
                }
            }
            val p = provider(server); val req = OAuthFlow.start(p, app); val store = TokenStore.Memory()
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Throwable?> { runCatching { OAuthFlow.finish(p, app, req, "qa-new-code", req.state, store) }.exceptionOrNull() }
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                req.cancel(); reply.countDown()
                assertNotNull(result.get(3, java.util.concurrent.TimeUnit.SECONDS)); assertNull(store.get())
            } finally { reply.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)) }
        }
    }
    @Test fun redirect308CannotForwardARefreshToken() {
        tlsServer().use { source -> tlsServer().use { target ->
            source.enqueue(MockResponse().setResponseCode(308).setHeader("Location", target.url("/other"))); target.enqueue(response())
            val store = TokenStore.Memory("""{"refresh_token":"qa-new-refresh","expires_at":1}""")
            assertRejected { OAuthTokens(store, provider(source), app, now = { 10_000L }).get() }
            assertEquals(0, target.requestCount)
        } }
    }
    @Test fun ephemeralRedirectIsBoundToAuthorizationAndTokenExchange() {
        tlsServer().use { server ->
            server.enqueue(response()); val p = provider(server)
            val redirect = "http://127.0.0.1:${server.port}/"
            val req = OAuthFlow.start(p, app, redirect)
            OAuthFlow.finish(p, app, req, "qa-new-code", req.state, TokenStore.Memory())
            assertEquals(redirect, req.url.toHttpUrl().queryParameter("redirect_uri"))
            assertEquals(redirect, form(server.takeRequest().body.readUtf8())["redirect_uri"])
        }
    }

    @Test fun malformedHttpStatusCannotLeakExternalText() {
        tlsServer().use { server ->
            // A malformed status line is an HTTP/1.1 fixture. HTTP/2 rejects it on the server.
            server.protocols = listOf(okhttp3.Protocol.HTTP_1_1)
            val marker = "qa-new-status-canary"
            server.enqueue(MockResponse().setStatus(marker))
            val p = provider(server); val req = OAuthFlow.start(p, app)
            val error = assertRejected { OAuthFlow.finish(p, app, req, "qa-new-code", req.state, TokenStore.Memory()) }
            assertFalse(generateSequence<Throwable>(error) { it.cause }.any { it.message.orEmpty().contains(marker) })
        }
    }

    @Test fun sanitizedTlsFailuresKeepTheirCertificateCategory() {
        for (failure in listOf(javax.net.ssl.SSLHandshakeException("qa-new-tls-canary"), javax.net.ssl.SSLPeerUnverifiedException("qa-new-name-canary"))) {
            val http = okhttp3.OkHttpClient.Builder().addInterceptor { throw failure }.build()
            val p = OAuthProvider.DROPBOX; val req = OAuthFlow.start(p, app)
            val error = assertRejected { OAuthFlow.finish(p, app, req, "qa-new-code", req.state, TokenStore.Memory(), http) }
            assertEquals(ErrorKind.CERTIFICATE, error.kind)
            assertNull(error.cause); assertFalse(error.technical.contains("canary"))
        }
    }

}
