package app.shareon

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.ui.AppViewModel
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADR-148: "Privacy policy" opens the page of the ShareOn website, whatever the language of the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class PrivacyLinkTest {
    @Test fun privacyPolicyOpensThePageOfTheWebsiteInSpanish() = assertOpensTheWebsitePolicy(spanish = true)

    @Test fun privacyPolicyOpensThePageOfTheWebsiteInEnglish() = assertOpensTheWebsitePolicy(spanish = false)

    private fun assertOpensTheWebsitePolicy(spanish: Boolean) {
        val previousLanguage = L.es
        val vm = AppViewModel(ApplicationProvider.getApplicationContext<ShareonApp>())
        try {
            L.es = spanish
            vm.openPrivacyPolicy()
            assertEquals(AppViewModel.Effect.OpenUrl("https://shareon.securecontacts.app/privacidad"), vm.effect.value)
        } finally {
            L.es = previousLanguage
            vm.viewModelScope.cancel()
        }
    }
}
