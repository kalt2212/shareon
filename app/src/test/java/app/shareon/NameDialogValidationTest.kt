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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Credentials
import app.shareon.core.KnownHosts
import app.shareon.core.L
import app.shareon.core.Paths
import app.shareon.core.Progress
import app.shareon.core.RemoteEntry
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import app.shareon.ui.BrowserScreen
import app.shareon.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * ADR-57: «Nueva carpeta» and «Renombrar» flag an invalid name inside the dialog, keep what was typed and
 * never send it to the server. Renders the real BrowserScreen and acts only through the semantics tree
 * (what TalkBack uses). The dialog, the add menu and the action sheet live in their own windows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class NameDialogValidationTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val conn = SmbConnection("adr57", "Synthetic ADR-57", "unused.invalid", "synthetic")
    private val files = listOf(RemoteEntry("foto.jpg", "foto.jpg", false, 4, 1))

    private var controller: ActivityController<ComponentActivity>? = null
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    // Effects (LaunchedEffect) get their own queue, run after the main looper has attached any new window: on a
    // device the dialog's window is attached before its LaunchedEffect asks the text field for focus.
    private val effects = StandardTestDispatcher()
    private val recomposer = Recomposer(scope.coroutineContext + effects)
    private var frameNanos = 0L
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    private val previousLanguage = L.es
    private val session = MemorySession()

    private inner class MemorySession : RemoteSession {
        override val conn get() = this@NameDialogValidationTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        val mkdirCalls = CopyOnWriteArrayList<String>()
        val renameCalls = CopyOnWriteArrayList<Pair<String, String>>()
        override fun list(path: String) = if (path.isEmpty()) files else emptyList()
        override fun stat(path: String) = files.first { it.path == path }
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long = error("Unexpected download")
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String) { mkdirCalls += path }
        override fun rename(from: String, toName: String): String { renameCalls += from to toName; return toName }
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() {}
    }

    // ---- set-up ------------------------------------------------------------------------------

    private fun render(spanish: Boolean) {
        L.es = spanish
        // An audit endpoint makes the auditor queue events, so a FAILURE caused by the dialog would be visible.
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager)
            .setApplicationRestrictions(Bundle().apply { putString("audit_endpoint", "https://siem.invalid/cef"); putString("audit_format", "cef") })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()

        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = session
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val model = AppViewModel(app).also { vm = it }
        model.openConnection(conn)
        waitUntil { model.browser.value.connId == conn.id && !model.browser.value.loading && model.browser.value.entries.size == files.size }

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        val screen = model.stack.value.last() as Screen.Browser
        content.setContent { MaterialTheme { BrowserScreen(model, screen) } }
        settle()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Condition not met within 10 seconds")
    }

    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            dispatcher.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            frameNanos += 32_000_000L
            frames.sendFrame(frameNanos)
            dispatcher.scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            effects.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            content.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
            content.layout(0, 0, 1080, 2400)
            // The dialog and popups are other windows: lay them out too, or their semantics stay stale.
            for (r in otherRoots()) { r.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST)); r.layout(0, 0, r.measuredWidth, r.measuredHeight) }
        }
    }

    /** Gives a background operation (mutations run on the IO dispatcher, the auditor on its own thread) time to happen. */
    private fun drain() = repeat(30) { settle(); Thread.sleep(10) }

    private fun events() = app.auditor.log.peek(100)
    private fun failures() = events().filter { it.outcome == AuditOutcome.FAILURE }

    // ---- semantics -----------------------------------------------------------------------------

    private fun owner(view: View): SemanticsOwner? {
        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
            return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) owner(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun flatten(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::flatten)
    private fun texts(n: SemanticsNode) = if (n.config.contains(SemanticsProperties.Text)) n.config[SemanticsProperties.Text].map { it.text } else emptyList()
    private fun descriptions(n: SemanticsNode) = if (n.config.contains(SemanticsProperties.ContentDescription)) n.config[SemanticsProperties.ContentDescription] else emptyList()

    private fun screenNodes() = flatten(checkNotNull(owner(content)).rootSemanticsNode)

    /** Root views of every window except the activity: popups, the action sheet and the dialog. */
    private fun otherRoots(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = wmg.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val roots = (wmg.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
        val activityRoot = controller?.get()?.window?.decorView
        return roots.filter { it !== activityRoot }
    }
    private fun windows(): List<List<SemanticsNode>> = otherRoots().mapNotNull(::owner).map { flatten(it.unmergedRootSemanticsNode) }
    private fun windowNodes(): List<SemanticsNode> = windows().flatten()
    private fun windowTexts() = windowNodes().flatMap(::texts)

    /** The name dialog's window (the one with a text field), or empty when it is closed. */
    private fun dialogNodes(): List<SemanticsNode> = windows().filter { w -> w.any { it.config.contains(SemanticsProperties.EditableText) } }.flatten()
    private fun dialogTexts() = dialogNodes().flatMap(::texts)
    private fun dialogOpen() = dialogNodes().isNotEmpty()

    /** The innermost clickable node outside the activity window that holds [label]. */
    private fun windowAction(label: String, nodes: List<SemanticsNode> = windowNodes()): SemanticsNode =
        nodes.filter { n -> n.config.contains(SemanticsActions.OnClick) && flatten(n).any { label in texts(it) } }
            .minByOrNull { flatten(it).size } ?: error("no clickable «$label» in ${windowTexts()}")

    private fun dialogButton(label: String) = windowAction(label, dialogNodes())
    private fun field(): SemanticsNode = dialogNodes().single { it.config.contains(SemanticsProperties.EditableText) }
    private fun fieldError(): String? = field().config.getOrElseNullable(SemanticsProperties.Error) { null }
    private fun isDisabled(n: SemanticsNode) = n.config.contains(SemanticsProperties.Disabled)
    private fun click(n: SemanticsNode) = assertTrue(checkNotNull(n.config[SemanticsActions.OnClick].action).invoke())

    /** Presses like a user would: a disabled button does nothing, whatever its OnClick says. */
    private fun press(n: SemanticsNode) {
        if (!isDisabled(n) && n.config.contains(SemanticsActions.OnClick)) n.config[SemanticsActions.OnClick].action?.invoke()
        drain()
    }

    private fun type(text: String) {
        assertTrue(checkNotNull(field().config[SemanticsActions.SetText].action).invoke(AnnotatedString(text)))
        settle()
        drain()
        assertEquals(text, field().config[SemanticsProperties.EditableText].text)
    }

    private fun message(name: String): String = checkNotNull(runCatching { Paths.requireValidName(name) }.exceptionOrNull()?.message)
    private val create get() = L.t("Crear", "Create")
    private val newFolder get() = L.t("Nueva carpeta", "New folder")
    private val renameLabel get() = L.t("Renombrar", "Rename")

    private fun openNewFolder() {
        click(screenNodes().single { L.t("Añadir", "Add") in descriptions(it) })
        settle()
        click(windowAction(newFolder))
        settle()
        assertTrue("dialog=${dialogTexts()}", newFolder in dialogTexts())
    }

    private fun openRename(name: String) {
        click(screenNodes().single { L.t("Acciones de «$name»", "Actions for \"$name\"") in descriptions(it) })
        settle()
        click(windowAction(renameLabel))
        settle()
        assertEquals(name, field().config[SemanticsProperties.EditableText].text)
    }

    // ---- CA1: the message shows under the field and «Crear» is disabled ---------------------------

    private fun invalidNameShowsMessageAndDisables(spanish: Boolean) {
        render(spanish)
        openNewFolder()
        type("Informe 3/12")
        assertTrue("dialog=${dialogTexts()}", message("Informe 3/12") in dialogTexts())
        assertTrue("«$create» must be disabled", isDisabled(dialogButton(create)))
    }
    @Test fun ca1_newFolder_invalidName_showsMessage_disablesCreate_es() = invalidNameShowsMessageAndDisables(true)
    @Test fun ca1_newFolder_invalidName_showsMessage_disablesCreate_en() = invalidNameShowsMessageAndDisables(false)

    // ---- CA2: pressing it sends nothing and records no failure -----------------------------------

    @Test fun ca2_newFolder_invalidName_pressDoesNothing() {
        render(spanish = true)
        openNewFolder()
        type("Informe 3/12")
        val button = dialogButton(create)
        assertTrue("«$create» must be disabled", isDisabled(button))
        // Calls OnClick itself, as press() skips disabled buttons: the guard must hold even if the action is reached.
        click(button)
        Thread.sleep(300)
        drain()
        assertEquals(emptyList<String>(), session.mkdirCalls)
        assertTrue("the dialog must stay open, windows=${windowTexts()}", dialogOpen() && newFolder in dialogTexts())
        assertEquals("Informe 3/12", field().config[SemanticsProperties.EditableText].text)
        assertEquals("failures=${failures()}", emptyList<Any>(), failures())
        assertEquals(null, vm!!.notice.value)
    }

    // ---- CA6: TalkBack reads our message, not only a generic «invalid input» ---------------------

    @Test fun ca6_errorIsExposedToAccessibility() {
        render(spanish = true)
        openNewFolder()
        type("Informe 3/12")
        assertEquals(message("Informe 3/12"), fieldError())
    }

    // ---- CA3: fixing the name clears the error and creates the folder ------------------------------

    @Test fun ca3_fixingTheName_clearsError_andCreates() {
        render(spanish = true)
        openNewFolder()
        type("Informe 3/12")
        type("Informe 3-12")
        assertFalse("dialog=${dialogTexts()}", message("Informe 3/12") in dialogTexts())
        assertEquals(null, fieldError())
        val button = dialogButton(create)
        assertFalse(isDisabled(button))
        press(button)
        waitUntil { session.mkdirCalls.isNotEmpty() }
        assertEquals(listOf("Informe 3-12"), session.mkdirCalls)
        drain()
        assertFalse("the dialog must close, windows=${windowTexts()}", dialogOpen())
        // Positive control of the audit oracle used in CA2: the success is recorded.
        waitUntil { events().any { it.action == AuditAction.CREATE_FOLDER && it.outcome == AuditOutcome.SUCCESS } }
        assertEquals(emptyList<Any>(), failures())
    }

    // ---- CA4: same in «Renombrar» --------------------------------------------------------------------

    @Test fun ca4_rename_invalidThenFixed() {
        render(spanish = true)
        openRename("foto.jpg")
        type("foto?.jpg")
        assertTrue("dialog=${dialogTexts()}", message("foto?.jpg") in dialogTexts())
        assertEquals(message("foto?.jpg"), fieldError())
        press(dialogButton(renameLabel))
        assertEquals(emptyList<Pair<String, String>>(), session.renameCalls)
        type("foto-1.jpg")
        assertEquals(null, fieldError())
        val button = dialogButton(renameLabel)
        assertFalse(isDisabled(button))
        press(button)
        waitUntil { session.renameCalls.isNotEmpty() }
        assertEquals(listOf("foto.jpg" to "foto-1.jpg"), session.renameCalls)
    }

    // ---- CA5: no regressions -----------------------------------------------------------------------

    @Test fun ca5_surroundingSpacesAreAcceptedAsToday() {
        render(spanish = true)
        openNewFolder()
        type(" acta.pdf")
        assertEquals(null, fieldError())
        val button = dialogButton(create)
        assertFalse(isDisabled(button))
        press(button)
        waitUntil { session.mkdirCalls.isNotEmpty() }
        assertEquals(listOf("acta.pdf"), session.mkdirCalls)
    }

    @Test fun ca5_emptyField_disablesWithoutError() {
        render(spanish = true)
        openNewFolder()
        assertTrue(isDisabled(dialogButton(create)))
        assertEquals(null, fieldError())
        assertFalse(dialogTexts().any { it == message("") })
        type("x")
        type("   ")
        assertTrue(isDisabled(dialogButton(create)))
        assertEquals(null, fieldError())
        assertFalse(dialogTexts().any { it == message("") })
    }

    @Test fun ca5_renameStillSelectsUpToTheExtension() {
        render(spanish = true)
        openRename("foto.jpg")
        val selection = field().config[SemanticsProperties.TextSelectionRange]
        assertNotNull(selection)
        assertEquals(TextRange(0, 4), selection)
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        L.es = previousLanguage
    }
}
