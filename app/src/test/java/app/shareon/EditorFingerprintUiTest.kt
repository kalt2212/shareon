package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.core.Protocol
import app.shareon.core.SmbConnection
import app.shareon.ui.AppViewModel
import app.shareon.ui.EditorScreen
import app.shareon.ui.Screen
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

/** Exercises the production editor's rendered semantics; no account, socket or device is used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class EditorFingerprintUiTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    // Fresh dispatch/frames per test avoid cached Android handlers/Choreographer across Robolectric resets.
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val compositionScope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(compositionScope.coroutineContext)

    private fun policy(required: Boolean) {
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager)
            .setApplicationRestrictions(Bundle().apply { putBoolean("require_sftp_host_key", required) })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        settle()
    }

    private fun settle() {
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            dispatcher.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            frames.sendFrame(System.nanoTime())
            dispatcher.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            if (::content.isInitialized) {
                content.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
                content.layout(0, 0, 1080, 2400)
            }
        }
    }

    private fun open(protocol: Protocol) {
        val connection = SmbConnection("user-ui-fixture", "fixture", "unused.invalid", "fixture", protocol = protocol,
            port = protocol.defaultPort, hostKey = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        app.local.upsert(connection)
        val model = AppViewModel(app).also { vm = it }
        model.push(Screen.Editor(connection.id))
        val editor = model.stack.value.last() as Screen.Editor
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        compositionScope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        content.setContent { MaterialTheme { EditorScreen(model, editor) } }
        settle()
    }

    private fun texts(): Set<String> {
        fun owner(view: View): SemanticsOwner? {
            if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
                return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) owner(view.getChildAt(i))?.let { return it }
            return null
        }
        val result = mutableSetOf<String>()
        fun visit(node: SemanticsNode) {
            if (node.config.contains(SemanticsProperties.Text)) result += node.config[SemanticsProperties.Text].map { it.text }
            node.children.forEach(::visit)
        }
        visit(checkNotNull(owner(content)) { "Production Compose editor must be attached" }.unmergedRootSemanticsNode)
        return result
    }

    private fun awaitText(expected: String) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (expected !in texts() && System.nanoTime() < deadline) {
            settle()
            Thread.sleep(10) // Allow StateFlow/recomposer dispatch between synthetic frames.
        }
        assertTrue("Expected rendered text: $expected; current=${texts()}", expected in texts())
    }

    private fun tracksPolicy(spanish: Boolean) {
        L.es = spanish
        policy(false)
        open(Protocol.SFTP)
        val optional = if (spanish) "Huella del servidor (opcional)" else "Server fingerprint (optional)"
        val required = if (spanish) "Huella del servidor (obligatoria)" else "Server fingerprint (required)"
        val optionalHint = if (spanish) "SHA256:… de ssh-keygen -l. Vacío = se confía en la primera y se avisa si cambia"
            else "SHA256:… from ssh-keygen -l. Empty = trust the first one and warn if it changes"
        val requiredHint = if (spanish) "Usa una huella SSH verificada por tu administrador (SHA256:…). No puede estar vacía; TOFU no basta."
            else "Use an SSH fingerprint verified by your administrator (SHA256:…). It cannot be empty; TOFU is not sufficient."
        assertTrue("Initial optional label must render", optional in texts())
        assertTrue(optionalHint in texts())
        val editorBefore = vm!!.stack.value.last()
        policy(true)
        assertEquals("The same editor stays open", editorBefore, vm!!.stack.value.last())
        awaitText(required)
        assertTrue(requiredHint in texts())
        assertFalse(optional in texts())
        assertFalse(optionalHint in texts())
        policy(false)
        assertEquals(editorBefore, vm!!.stack.value.last())
        awaitText(optional)
        assertTrue(optionalHint in texts())
        assertFalse(required in texts())
        assertFalse(requiredHint in texts())
    }

    @Test fun spanishSftpFingerprintTextTracksPolicyWhileEditorStaysOpen() = tracksPolicy(true)
    @Test fun englishSftpFingerprintTextTracksPolicyWhileEditorStaysOpen() = tracksPolicy(false)

    @Test fun nonSftpEditorDoesNotShowFingerprintField() {
        L.es = false
        policy(true)
        open(Protocol.SMB)
        assertTrue("Normal SMB editor must render", "Shared folder (share)" in texts())
        assertTrue(texts().none { "fingerprint" in it.lowercase() || "TOFU" in it })
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel()
        compositionScope.cancel()
        vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
    }
}
