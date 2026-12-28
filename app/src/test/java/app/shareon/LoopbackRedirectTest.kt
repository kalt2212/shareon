package app.shareon

import app.shareon.data.LoopbackRedirect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class LoopbackRedirectTest {
    @Test fun receivesTheCodeAndAnswersTheBrowser() {
        val lb = LoopbackRedirect(0)
        var page = ""
        val browser = Thread {
            // A stray request (favicon) must not end the wait.
            runCatching { (URL("http://127.0.0.1:${lb.port}/favicon.ico").openConnection() as HttpURLConnection).apply { connect(); responseCode } }
            val c = URL("http://127.0.0.1:${lb.port}/?code=abc%2F123&state=xyz").openConnection() as HttpURLConnection
            page = c.inputStream.bufferedReader().readText()
        }.apply { start() }
        val params = lb.await(10_000, "xyz") { ok -> if (ok) "LISTO" else "NO" }
        browser.join(5000)
        assertEquals("abc/123", params["code"]); assertEquals("xyz", params["state"])
        assertTrue(page.contains("LISTO"))
    }
}
