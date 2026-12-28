package app.shareon

import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.cloud.OAuthApp
import app.shareon.core.cloud.OAuthFlow
import app.shareon.core.cloud.OAuthProvider
import app.shareon.ui.AppViewModel
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Controlled monitor handoff, no sockets/accounts/network. A bounded escape prevents an actual deadlock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class OAuthConfigLockTest {
    @Test fun policyReloadDoesNotWaitForAnOAuthRequestMonitorFromItsInlineCollector() {
        val app = ApplicationProvider.getApplicationContext<ShareonApp>()
        val rm = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        val id = "qa-new-lock-profile"
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", """[{"id":"$id","host":"unused.invalid","share":"synthetic"}]""")
        })
        app.config.reload()
        val vm = AppViewModel(app)
        shadowOf(Looper.getMainLooper()).idle() // establish the real Android Main collector before the interleaving
        val request = OAuthFlow.start(OAuthProvider.DROPBOX, OAuthApp("qa-new-lock-client"))
        vm.javaClass.getDeclaredField("oauthRequest").apply { isAccessible = true }.set(vm, request)
        vm.javaClass.getDeclaredField("signingInConnId").apply { isAccessible = true }.set(vm, id)
        val held = CountDownLatch(1); val release = CountDownLatch(1); val escaped = AtomicBoolean(false)
        val holder = Thread {
            synchronized(request) {
                held.countDown()
                // Only a broken inline reload needs this escape. It is a failure signal, not a retry/sleep.
                if (!release.await(2, TimeUnit.SECONDS)) escaped.set(true)
            }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(held.await(2, TimeUnit.SECONDS))
            shadowOf(rm).setApplicationRestrictions(Bundle().apply {
                putString("connections_json", """[{"id":"$id","status":"delete"}]""")
            })
            app.config.reload()
            assertFalse("reload waited on request while holding config: request->config/config->request inversion is reachable", escaped.get())
        } finally {
            release.countDown(); holder.join(3000)
            shadowOf(Looper.getMainLooper()).idle()
            vm.viewModelScope.cancel()
        }
        assertFalse(holder.isAlive)
    }
}
