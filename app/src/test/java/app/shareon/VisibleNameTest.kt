package app.shareon

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.ui.AppViewModel
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADR-111: people read "ShareOn", with a capital O, on the launcher and on the page that ends the sign-in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class VisibleNameTest {
    @Test fun theLauncherShowsShareOn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("ShareOn", context.applicationInfo.loadLabel(context.packageManager).toString())
    }

    @Test fun theSignInPageSaysShareOnInSpanish() = assertSignInPageSaysShareOn(spanish = true)

    @Test fun theSignInPageSaysShareOnInEnglish() = assertSignInPageSaysShareOn(spanish = false)

    private fun assertSignInPageSaysShareOn(spanish: Boolean) {
        val previousLanguage = L.es
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<ShareonApp>())
        try {
            L.es = spanish
            val donePage = AppViewModel::class.java.getDeclaredMethod("donePage", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            for (ok in listOf(true, false)) {
                val page = donePage.invoke(vm, ok) as String
                assertTrue(page, "<title>ShareOn</title>" in page)
                assertFalse(page, "Shareon" in page)
            }
        } finally {
            L.es = previousLanguage
            vm.viewModelScope.cancel()
        }
    }
}
