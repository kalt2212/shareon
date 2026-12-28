package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.core.RemoteEntry
import app.shareon.ui.AppViewModel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class AuditAndroidTest {

    @Before fun spanish() { L.es = true }

    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val rm get() = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager

    private fun push(b: Bundle) {
        shadowOf(rm).setApplicationRestrictions(b)
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The auditor writes on its own thread. */
    private fun waitQueued(n: Int) {
        val end = System.currentTimeMillis() + 5000
        while (app.auditor.log.size() < n && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    private val file = RemoteEntry("Nóminas.pdf", "rrhh/Nóminas.pdf", false, 10, 0)

    @Test fun noEndpointRecordsNothing() {
        push(Bundle().apply { putBoolean("allow_export", false) })
        AppViewModel(app).share(file)
        Thread.sleep(200)
        assertEquals(0, app.auditor.log.size())
    }

    @Test fun blockedExportIsQueuedAndDeliveredToTheSiem() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            server.start()
            push(Bundle().apply {
                putString("audit_endpoint", server.url("/cef").toString()); putString("audit_format", "cef"); putString("audit_token", "s3cr3t")
                putBoolean("allow_export", false); putString("user_name", "adri"); putString("device_serial", "SN1"); putString("config_version", "7")
            })
            AppViewModel(app).share(file)
            waitQueued(2)   // config_applied + export_share

            val queued = app.auditor.log.peek(10)
            assertEquals(listOf("config_applied", "export_share"), queued.map { it.action.key })
            assertEquals("blocked", queued[1].outcome.key)
            assertEquals("rrhh/Nóminas.pdf", queued[1].path)
            assertEquals("adri", queued[1].identity.user)

            val r = app.auditor.flushNow()
            assertNull(r.error)
            assertEquals(0, app.auditor.log.size())
            val req = server.takeRequest()
            assertEquals("Bearer s3cr3t", req.getHeader("Authorization"))
            val lines = req.body.readUtf8().lines()
            assertTrue(lines[1], lines[1].startsWith("CEF:0|Shareon|Shareon|") && "act=export_share" in lines[1] && "outcome=blocked" in lines[1] && "suser=adri" in lines[1])
            assertEquals("••••••", app.config.state.value.rawMasked["audit_token"])
        }
    }

    @Test fun turningAuditOffWipesTheQueue() {
        push(Bundle().apply { putString("audit_endpoint", "https://siem.invalid/in"); putBoolean("allow_export", false); putBoolean("audit_include_paths", false) })
        AppViewModel(app).share(file)
        waitQueued(2)
        assertTrue(app.auditor.log.peek(10).last().path.startsWith("sha256:"))
        push(Bundle().apply { putBoolean("allow_export", false) })
        Thread.sleep(300)
        assertEquals(0, app.auditor.log.size())
    }
}
