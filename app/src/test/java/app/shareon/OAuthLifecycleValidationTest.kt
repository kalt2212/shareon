package app.shareon

import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Policy
import app.shareon.core.cloud.OAuthApp
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import app.shareon.core.TokenStore
import app.shareon.data.CloudAuth
import app.shareon.ui.AppViewModel
import app.shareon.ui.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Synthetic OS boundary, in-memory credentials and paused follow-up dispatcher: no SDK login/API traffic. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class OAuthLifecycleValidationTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val stores = mutableMapOf<String, TokenStore.Memory>()
    private lateinit var cloud: CloudAuth
    private lateinit var vm: AppViewModel
    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        restrictions()
        cloud = CloudAuth(app, app.secrets, { app.config.state.value.policy }, { stores.getOrPut(it) { TokenStore.Memory() } })
        ShareonApp::class.java.getDeclaredField("cloud").apply { isAccessible = true }.set(app, cloud)
        vm = AppViewModel(app)
    }
    @After fun cleanup() { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    private fun restrictions(block: Bundle.() -> Unit = {}) {
        val rm = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        shadowOf(rm).setApplicationRestrictions(Bundle().apply(block)); app.config.reload()
    }
    private fun conn(id: String = "qa-new-draft", protocol: Protocol = Protocol.GDRIVE) = SmbConnection(id, "QA", "", "", protocol = protocol)
    private fun begin(c: SmbConnection) = vm.prepareGoogleSignIn(c) {}
    private fun callback(id: String, token: String) = vm.onGoogleAuthorized(id, token, null)
    private fun bound(c: SmbConnection, active: () -> Boolean = { true }) = cloud.boundStore(c, active)
    @Test fun lateGoogleResultCannotBeAssignedToTheNextAttempt() {
        val a = begin(conn("qa-a")); begin(conn("qa-b")); callback(a, "qa-new-token-a")
        assertNull(stores["qa-b"]?.get()); assertNull(stores["qa-a"]?.get())
    }
    @Test fun rejectedOldCallbackDoesNotConsumeTheCurrentGoogleAttempt() {
        val a = begin(conn("qa-a")); val b = begin(conn("qa-b"))
        callback(a, "qa-new-token-a"); callback(b, "qa-new-token-b")
        assertTrue(stores["qa-b"]?.get().orEmpty().contains("qa-new-token-b"))
    }
    @Test fun duplicateGoogleCallbackCannotReplaceTheSavedToken() {
        val id = begin(conn()); callback(id, "qa-new-token-first"); callback(id, "qa-new-token-second")
        assertTrue(stores["qa-new-draft"]?.get().orEmpty().contains("qa-new-token-first"))
    }
    @Test fun closingTheEditorRejectsALateGoogleCallback() {
        vm.push(Screen.Editor(null)); val editor = vm.stack.value.last() as Screen.Editor
        val c = conn(editor.draftId!!); val id = begin(c)
        assertTrue(vm.back()); callback(id, "qa-new-late-token")
        assertNull(stores[c.id]?.get())
    }
    @Test fun googleCallbackAfterProtocolRevocationCannotPersist() {
        val id = begin(conn()); restrictions { putStringArray("allowed_protocols", arrayOf("smb")) }
        callback(id, "qa-new-late-token"); assertNull(stores["qa-new-draft"]?.get())
    }
    @Test fun googleCallbackAfterSignOutCannotPersist() {
        val c = conn(); val id = begin(c); app.invalidateCredentials(c.id)
        callback(id, "qa-new-late-token"); assertNull(stores[c.id]?.get())
    }
    @Test fun currentDraftAndItsBoundStoreRemainUsable() {
        val c = conn(protocol = Protocol.DROPBOX); val store = bound(c)
        store.put("qa-new-value"); assertEquals("qa-new-value", store.get())
    }
    @Test fun protocolRevocationRejectsPreviouslyCapturedStore() {
        val c = conn(protocol = Protocol.DROPBOX); val store = bound(c)
        restrictions { putStringArray("allowed_protocols", arrayOf("smb")) }
        assertTrue(runCatching { store.put("qa-new-value") }.isFailure); assertNull(stores[c.id]?.get())
    }
    @Test fun oauthClientChangeRejectsPreviouslyCapturedStore() {
        restrictions { putString("oauth_dropbox_app_key", "qa-first-client") }
        val c = conn(protocol = Protocol.DROPBOX); val store = bound(c)
        restrictions { putString("oauth_dropbox_app_key", "qa-second-client") }
        assertTrue(runCatching { store.put("qa-new-value") }.isFailure); assertNull(stores[c.id]?.get())
    }
    @Test fun disallowingUserConnectionsRejectsDraftStore() {
        val c = conn(protocol = Protocol.DROPBOX); val store = bound(c)
        restrictions { putBoolean("allow_user_connections", false) }
        assertTrue(runCatching { store.put("qa-new-value") }.isFailure); assertNull(stores[c.id]?.get())
    }
    @Test fun changedSavedConnectionRejectsCapturedStoreButUnchangedEditedDraftWorks() {
        val c = conn(protocol = Protocol.DROPBOX); app.local.upsert(c)
        val edited = c.copy(name = "QA edited draft"); val store = bound(edited)
        store.put("qa-initial"); app.local.upsert(c.copy(protocol = Protocol.BOX))
        assertTrue(runCatching { store.put("qa-late") }.isFailure); assertEquals("qa-initial", stores[c.id]?.get())
    }
    @Test fun cancellationRejectsCapturedStoreBeforeAnyWrite() {
        var active = true; val c = conn(protocol = Protocol.DROPBOX); val store = bound(c) { active }
        active = false; assertTrue(runCatching { store.put("qa-late") }.isFailure); assertNull(stores[c.id]?.get())
    }
    @Test fun tokensAndStoreCaptureOneClientSnapshotAcrossPolicyReload() {
        val c = conn(protocol = Protocol.DROPBOX)
        val a = Policy(oauthApps = mapOf(Protocol.DROPBOX to OAuthApp("qa-client-a")))
        val b = a.copy(oauthApps = mapOf(Protocol.DROPBOX to OAuthApp("qa-client-b")))
        var reads = 0
        val auth = CloudAuth(app, app.secrets, { if (++reads == 1) a else b }, { TokenStore.Memory("""{"access_token":"qa-cache-token","expires_at":0}""") })
        val tokens = auth.tokensFor(c)!!
        assertTrue("A token object configured for A must not use a store captured under B", runCatching { tokens.get() }.isFailure)
    }

    @Test fun googleAttemptIdsAreNotReusedByANewViewModel() {
        val old = begin(conn("qa-before-process"))
        vm.viewModelScope.cancel(); vm = AppViewModel(app)
        val fresh = begin(conn("qa-after-process"))
        assertNotEquals("A restored OS callback from an old VM must not collide with a new attempt", old, fresh)
        callback(old, "qa-old-process-token"); assertNull(stores["qa-after-process"]?.get())
    }

}
