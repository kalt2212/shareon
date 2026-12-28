package app.shareon

import android.os.StrictMode
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class ShareonAppStrictModeTest {
    @Test fun debugStartupInstallsLoggingPoliciesForThreadAndVm() {
        ApplicationProvider.getApplicationContext<ShareonApp>()

        val expectedThreadPolicy = StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build()
        val expectedVmPolicy = StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build()

        // Android exposes the effective policy masks in the diagnostic strings.
        assertEquals("Startup thread policy", expectedThreadPolicy.toString(), StrictMode.getThreadPolicy().toString())
        assertEquals("Startup VM policy", expectedVmPolicy.toString(), StrictMode.getVmPolicy().toString())
    }
}
