package app.shareon

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Credentials
import app.shareon.core.KnownHosts
import app.shareon.core.L
import app.shareon.core.Progress
import app.shareon.core.RemoteEntry
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import app.shareon.ui.BrowserScreen
import app.shareon.ui.Root
import app.shareon.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.Executor

/**
 * ADR-36: the visible ⋮ button on file rows opens the same action sheet as the long press.
 * Renders the real BrowserScreen and acts only through its semantics tree (what TalkBack uses).
 * The sheet lives in its own window, so [sheetTexts] reads only non-activity windows and never the rows behind it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserFileActionsButtonTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val conn = SmbConnection("adr36", "Synthetic ADR-36", "unused.invalid", "synthetic")
    private val files = listOf("A.txt", "B.txt", "C.txt").map { RemoteEntry(it, it, false, 4, 1) }
    private val folder = RemoteEntry("Docs", "Docs", true, 0, 1)

    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private val previousLanguage = L.es
    private val session = MemorySession()

    private inner class MemorySession : RemoteSession {
        override val conn get() = this@BrowserFileActionsButtonTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        @Volatile var downloads = 0
        override fun list(path: String) = if (path.isEmpty()) files + folder else emptyList()
        override fun stat(path: String) = (files + folder).first { it.path == path }
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long { downloads++; out.write(byteArrayOf(1, 2, 3, 4)); return 4 }
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected remote mutation")
        override fun rename(from: String, toName: String): String = error("Unexpected remote mutation")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() {}
    }

    // ---- set-up ------------------------------------------------------------------------------

    private fun render(spanish: Boolean, allowExport: Boolean? = null, withRoot: Boolean = false): AppViewModel {
        L.es = spanish
        if (allowExport != null) {
            shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager)
                .setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", allowExport) })
            app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
        }
        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = session
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val model = AppViewModel(app).also { vm = it }
        model.openConnection(conn)
        waitUntil { model.browser.value.connId == conn.id && !model.browser.value.loading && model.browser.value.entries.size == 4 }
        if (allowExport != null) assertEquals(allowExport, model.policy.allowExport)

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        val screen = model.stack.value.last() as Screen.Browser
        content.setContent { MaterialTheme { if (withRoot) Root(model, onExit = {}) else BrowserScreen(model, screen) } }
        settle()
        return model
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
            Snapshot.sendApplyNotifications()
            content.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
            content.layout(0, 0, 1080, 2400)
        }
    }

    /** Gives a background operation (openFile runs on the IO dispatcher) time to happen, if it was started. */
    private fun drain() = repeat(30) { settle(); Thread.sleep(10) }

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

    /** Merged nodes of the activity window: the browser list. */
    private fun screenNodes() = flatten(checkNotNull(owner(content)).rootSemanticsNode)

    /** Texts of every other window (the ModalBottomSheet dialog); empty when no sheet is open. */
    private fun sheetTexts(): List<String> {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = wmg.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val roots = (wmg.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
        val activityRoot = controller!!.get().window.decorView
        return roots.filter { it !== activityRoot }.mapNotNull(::owner)
            .flatMap { o -> flatten(o.unmergedRootSemanticsNode).flatMap(::texts) }
    }

    private fun row(name: String) = screenNodes().single { name in texts(it) && it.config.contains(SemanticsActions.OnLongClick) }
    private fun actionsLabel(name: String) = if (L.es) "Acciones de «$name»" else "Actions for \"$name\""
    private fun actionsButtons() = screenNodes().filter { d -> descriptions(d).any { it.startsWith(if (L.es) "Acciones de «" else "Actions for \"") } }
    private fun actionsButton(name: String): SemanticsNode {
        val label = actionsLabel(name)
        val found = screenNodes().filter { label in descriptions(it) }
        assertEquals("no node with contentDescription $label", 1, found.size)
        return found.single()
    }
    private fun click(n: SemanticsNode) = assertTrue(checkNotNull(n.config[SemanticsActions.OnClick].action).invoke())

    // ---- T1: guards of today's behaviour (criterion 4) -----------------------------------------

    @Test fun rowTap_opensFile_notSheet() {
        val vm = render(spanish = true)
        click(row("A.txt"))
        waitUntil { session.downloads == 1 && vm.stack.value.last() is Screen.Preview }
        assertEquals("A.txt", (vm.stack.value.last() as Screen.Preview).remotePath)
        settle()
        assertTrue(sheetTexts().isEmpty())
    }

    @Test fun folderTap_entersFolder() {
        val vm = render(spanish = true)
        click(row("Docs"))
        waitUntil { vm.browser.value.path.endsWith("Docs") }
        assertEquals(0, session.downloads)
    }

    private fun longPressOpensSheet(spanish: Boolean) {
        render(spanish)
        val r = row("B.txt")
        assertEquals(if (spanish) "Acciones" else "Actions", r.config[SemanticsActions.OnLongClick].label)
        assertTrue(sheetTexts().isEmpty())
        assertTrue(checkNotNull(r.config[SemanticsActions.OnLongClick].action).invoke())
        settle()
        val sheet = sheetTexts()
        assertTrue("sheet=$sheet", "B.txt" in sheet)
        assertTrue("sheet=$sheet", (if (spanish) "Información" else "Info") in sheet)
        drain()
        assertEquals(0, session.downloads)
    }
    @Test fun rowLongPress_opensSheet_withLabel_es() = longPressOpensSheet(true)
    @Test fun rowLongPress_opensSheet_withLabel_en() = longPressOpensSheet(false)

    // ---- T2: the new button --------------------------------------------------------------------

    private fun buttonPerFile(spanish: Boolean) {
        render(spanish)
        for (name in listOf("A.txt", "B.txt", "C.txt")) {
            val b = actionsButton(name)
            assertEquals(Role.Button, b.config[SemanticsProperties.Role])
            assertTrue(b.config.contains(SemanticsActions.OnClick))
        }
    }
    @Test fun actionsButton_hasLabelPerFile_es() = buttonPerFile(true)
    @Test fun actionsButton_hasLabelPerFile_en() = buttonPerFile(false)

    @Test fun actionsButtonOfB_opensSheetOfB_withoutOpening() {
        val vm = render(spanish = true)
        click(actionsButton("B.txt"))
        settle()
        val sheet = sheetTexts()
        assertTrue("sheet=$sheet", "B.txt" in sheet)
        assertFalse("sheet=$sheet", "A.txt" in sheet)
        assertFalse("sheet=$sheet", "C.txt" in sheet)
        drain()
        assertEquals("the button must not open the file", 0, session.downloads)
        assertTrue(vm.stack.value.none { it is Screen.Preview })
        // Positive control in the same set-up: a normal tap on that row is detected as an open.
        click(row("B.txt"))
        waitUntil { session.downloads == 1 && vm.stack.value.last() is Screen.Preview }
    }

    @Test fun folderRow_hasNoActionsButton() {
        render(spanish = true)
        assertEquals(3, actionsButtons().size)
        assertTrue(actionsButtons().none { d -> descriptions(d).any { it.startsWith("Acciones de «Docs") } })
    }

    private fun sheetFromButton(allowExport: Boolean): List<String> {
        render(spanish = true, allowExport = allowExport)
        click(actionsButton("B.txt"))
        settle()
        return sheetTexts().also { assertTrue("sheet=$it", "B.txt" in it) }
    }
    @Test fun button_respectsExportPolicy_false() {
        val sheet = sheetFromButton(allowExport = false)
        assertFalse("sheet=$sheet", "Descargar en el dispositivo" in sheet)
        assertFalse("sheet=$sheet", "Compartir / abrir en otra app" in sheet)
    }
    @Test fun button_respectsExportPolicy_true() {
        val sheet = sheetFromButton(allowExport = true)
        assertTrue("sheet=$sheet", "Descargar en el dispositivo" in sheet)
        assertTrue("sheet=$sheet", "Compartir / abrir en otra app" in sheet)
    }

    // ---- ADR-41: cancelling «Guardar como» writes nothing and claims no success ------------------

    /** The innermost clickable node of the sheet that holds [label]. */
    private fun sheetAction(label: String): SemanticsNode {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = wmg.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val roots = (wmg.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
        val activityRoot = controller!!.get().window.decorView
        return roots.filter { it !== activityRoot }.mapNotNull(::owner)
            .flatMap { o -> flatten(o.unmergedRootSemanticsNode) }
            .filter { n -> n.config.contains(SemanticsActions.OnClick) && flatten(n).any { label in texts(it) } }
            .minBy { flatten(it).size }
    }

    @Test fun saveAsCancelledWritesNothingAndShowsNoSuccess() {
        val vm = render(spanish = true, allowExport = true)
        click(actionsButton("B.txt"))
        settle()
        click(sheetAction("Descargar en el dispositivo"))
        waitUntil { vm.exportDestination.value != null }
        vm.openPrivacyPolicy()
        assertTrue(vm.effect.value is AppViewModel.Effect.OpenUrl)
        assertEquals("B.txt", vm.exportDestination.value)
        assertTrue(vm.claimExportDestination("B.txt"))
        assertFalse(vm.claimExportDestination("B.txt"))
        vm.finishDownloadTo(null)
        waitUntil { vm.transfer.value == null }
        assertNull(vm.toast.value)
        assertNull(vm.transfer.value)
        assertNull(vm.notice.value)
        assertEquals(1, session.downloads)
    }

    @Test fun savedCopyActionAppearsWithTheConfirmedNameInSpanish() =
        assertSavedCopyAction(true, "Descargado: renombrado.txt", "Abrir copia")

    @Test fun savedCopyActionAppearsWithTheConfirmedNameInEnglish() =
        assertSavedCopyAction(false, "Downloaded: renombrado.txt", "Open saved copy")

    private fun assertSavedCopyAction(spanish: Boolean, message: String, action: String) {
        val vm = render(spanish, withRoot = true)
        val authority = "app.shareon.synthetic.savedcopy"
        val file = File(app.cacheDir, "saved-output.txt")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/plain"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("renombrado.txt")) }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("Unexpected update")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("Unexpected delete")
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val destination = Uri.parse("content://$authority/document/renamed")
        vm.downloadTo(files[1], destination)
        waitUntil { vm.toast.value != null }
        settle()
        val nodes = screenNodes()
        assertTrue(message, nodes.any { message in texts(it) })
        val actionNode = nodes.single { action in texts(it) && it.config.contains(SemanticsActions.OnClick) }
        click(actionNode)
        settle()
        assertEquals(destination, vm.savedCopyToOpen.value?.uri)
        assertFalse(screenNodes().any { action in texts(it) })
        assertEquals(1, session.downloads)
    }

    @Test fun actionsButton_touchTargetAtLeast48dp() {
        render(spanish = true)
        val b = actionsButton("B.txt")
        val min = 48 * controller!!.get().resources.displayMetrics.density
        val t = b.touchBoundsInRoot
        println("ADR36_TOUCH: bounds=${b.boundsInRoot} touchBounds=$t min48dp=${min}px")
        assertTrue("touch width ${t.width} < $min", t.width >= min)
        assertTrue("touch height ${t.height} < $min", t.height >= min)
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        L.es = previousLanguage
    }
}
