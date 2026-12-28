package app.shareon

import app.shareon.data.LoopbackRedirect
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Real receiver on ephemeral loopback sockets; no provider or fixed production listener. */
class OAuthLoopbackValidationTest {
    private val expected = "qa-new-loopback-state"
    private class ObservedListener : ServerSocket() {
        val accepted = java.util.concurrent.LinkedBlockingQueue<Socket>()
        override fun accept(): Socket = super.accept().also { accepted.put(it) }
    }
    private inner class Fixture : AutoCloseable {
        val listeners = mutableListOf<ObservedListener>()
        val receiver = LoopbackRedirect(0) { ObservedListener().also { listeners += it } }
        val listener get() = listeners.first()
        val port = receiver.port
        val executor = Executors.newSingleThreadExecutor()
        private val clients = Collections.synchronizedList(mutableListOf<Socket>())
        fun await(timeoutMs: Long = 5000): Future<Map<String, String>> = executor.submit<Map<String, String>> {
            receiver.await(timeoutMs, expected) { if (it) "QA_OK" else "QA_NO" }
        }
        fun socket(): Socket = Socket("127.0.0.1", port).apply { soTimeout = 1500; clients += this }
        fun send(target: String, method: String = "GET", host: String = "127.0.0.1:$port"): Pair<Int, String> = socket().use { s ->
            s.getOutputStream().apply { write("$method $target HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
            val reply = s.getInputStream().bufferedReader().readText()
            (reply.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0) to reply
        }
        override fun close() {
            receiver.close(); listener.close()
            synchronized(clients) { clients.forEach { runCatching { it.close() } } }
            listener.accepted.forEach { runCatching { it.close() } }
            executor.shutdownNow(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }
    private fun ignored(target: String, status: Int = 400, method: String = "GET", host: ((Int) -> String)? = null) {
        Fixture().use { f ->
            val future = f.await()
            assertEquals(status, f.send(target, method, host?.invoke(f.port) ?: "127.0.0.1:${f.port}").first)
            assertFalse("Untrusted callback must not complete attempt", future.isDone)
            assertEquals(200, f.send("/?code=qa-new-code&state=$expected").first)
            assertEquals("qa-new-code", future.get(2, TimeUnit.SECONDS)["code"])
        }
    }
    @Test fun correctStateAndEncodedCodeCompleteTheRealReceiver() {
        Fixture().use { f ->
            val future = f.await()
            assertEquals(404, f.send("/favicon.ico").first)
            val response = f.send("/?code=qa%2Bnew%2F%E2%82%AC&state=$expected")
            assertEquals(200, response.first); assertTrue(response.second.contains("QA_OK"))
            assertEquals("qa+new/€", future.get(2, TimeUnit.SECONDS)["code"])
        }
    }
    @Test fun wrongStateDoesNotEndThePendingAttempt() = ignored("/?code=qa-new-code&state=qa-unrelated-state")
    @Test fun missingStateDoesNotEndThePendingAttempt() = ignored("/?code=qa-new-code")
    @Test fun authorizationErrorWithoutStateDoesNotEndThePendingAttempt() = ignored("/?error=access_denied")
    @Test fun authorizationErrorWithCorrectStateCompletesAsFailurePage() {
        Fixture().use { f ->
            val future = f.await(); val response = f.send("/?error=access_denied&state=$expected")
            assertEquals(200, response.first); assertTrue(response.second.contains("QA_NO"))
            assertEquals("access_denied", future.get(2, TimeUnit.SECONDS)["error"])
        }
    }
    @Test fun wrongPathDoesNotConsumeAValidState() = ignored("/unregistered?code=qa-new-code&state=$expected", 404)
    @Test fun postMethodCannotSupplyTheCallback() = ignored("/?code=qa-new-code&state=$expected", 405, "POST")
    @Test fun foreignHostHeaderCannotSupplyTheCallback() = ignored("/?code=qa-new-code&state=$expected", host = { "qa-foreign.invalid:$it" })
    @Test fun duplicateStateIsRejectedRatherThanLastValueWinning() = ignored("/?code=qa-new-code&state=qa-unrelated&state=$expected")
    @Test fun duplicateCodeIsRejectedRatherThanLastValueWinning() = ignored("/?code=qa-first&code=qa-second&state=$expected")
    @Test fun codeAndErrorTogetherDoNotConsumeTheAttempt() = ignored("/?code=qa-new-code&error=access_denied&state=$expected")
    @Test fun malformedPercentEncodingDoesNotKillTheListener() = ignored("/?code=qa%ZZ&state=$expected")
    @Test fun malformedUtf8DoesNotBecomeAReplacementCharacterCode() = ignored("/?code=qa%FF&state=$expected")
    @Test fun emptyCodeDoesNotConsumeTheAttempt() = ignored("/?code=&state=$expected")
    @Test fun closeWakesThePendingAwaitWithoutWaitingForTimeout() {
        Fixture().use { f ->
            val future = f.await(60_000)
            assertEquals(404, f.send("/favicon.ico").first)
            f.receiver.close()
            val error = runCatching { future.get(1500, TimeUnit.MILLISECONDS) }.exceptionOrNull()
            assertTrue("Close must terminate await as cancellation, not a future timeout", error?.cause is CancellationException || error is CancellationException)
        }
    }
    @Test fun closeAlsoClosesAnAcceptedIncompleteRequest() {
        Fixture().use { f ->
            val future = f.await(60_000)
            val client = f.socket()
            client.getOutputStream().apply { write("GET /?".toByteArray()); flush() }
            assertNotNull(f.listener.accepted.poll(2, TimeUnit.SECONDS))
            f.receiver.close()
            val ending = runCatching { client.getInputStream().read() }
            assertTrue("A cancelled accepted socket must end with EOF or reset, never a timeout",
                ending.getOrNull() == -1 || (ending.exceptionOrNull() is java.net.SocketException && ending.exceptionOrNull() !is java.net.SocketTimeoutException))
            val error = runCatching { future.get(1500, TimeUnit.MILLISECONDS) }.exceptionOrNull()
            assertTrue(error?.cause is CancellationException || error is CancellationException)
        }
    }
    @Test fun timeoutClosesEphemeralListeningSocket() {
        Fixture().use { f ->
            val error = runCatching { f.await(0).get(2, TimeUnit.SECONDS) }.exceptionOrNull()
            assertNotNull(error); assertTrue(f.listener.isClosed)
        }
    }
    @Test fun concurrentIpv4AndIpv6CallbacksCanClaimOnlyOneResult() {
        Fixture().use { f ->
            val future = f.await()
            assertEquals("IPv6 loopback must be available for this explicit dual-family proof", 2, f.listeners.size)
            val v4 = f.socket(); val v6 = Socket("::1", f.port).apply { soTimeout = 1500 }
            v6.use {
                assertNotNull(f.listeners[0].accepted.poll(2, TimeUnit.SECONDS)); assertNotNull(f.listeners[1].accepted.poll(2, TimeUnit.SECONDS))
                val go = java.util.concurrent.CountDownLatch(1); val pool = Executors.newFixedThreadPool(2)
                try {
                    fun send(s: Socket, code: String, host: String) = pool.submit<Int> {
                        go.await()
                        runCatching {
                            s.getOutputStream().write("GET /?code=$code&state=$expected HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                            s.getOutputStream().flush()
                            s.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
                        }.getOrDefault(0)
                    }
                    val a = send(v4, "qa-ipv4", "127.0.0.1:${f.port}"); val b = send(v6, "qa-ipv6", "[::1]:${f.port}")
                    go.countDown()
                    val results = listOf(a.get(2, TimeUnit.SECONDS), b.get(2, TimeUnit.SECONDS))
                    assertEquals(1, results.count { it == 200 })
                    assertTrue(future.get(2, TimeUnit.SECONDS)["code"] in setOf("qa-ipv4", "qa-ipv6"))
                } finally { go.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS)) }
            }
        }
    }

}
