package app.shareon

import android.view.View
import android.view.ViewGroup
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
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
import app.shareon.ui.FileType
import app.shareon.ui.Root
import app.shareon.ui.Screen
import app.shareon.ui.fileTypeOf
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
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.Executor

/**
 * ADR-58: filter the files of a folder by type, from the Sort menu.
 * Renders the real BrowserScreen the way Root does (from the navigation stack) and acts only through semantics.
 * The Sort menu is a popup in its own window, so [menuItem] looks in the non-activity windows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserTypeFilterTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val conn = SmbConnection("adr58", "Synthetic ADR-58", "unused.invalid", "synthetic")
    private val mixed = listOf(
        RemoteEntry("Facturas", "Facturas", true, 0, 1),
        RemoteEntry("contrato.PDF", "contrato.PDF", false, 4, 1),
        RemoteEntry("plano.pdf", "plano.pdf", false, 4, 1),
        RemoteEntry("foto.JPG", "foto.JPG", false, 4, 1),
        RemoteEntry("notas.txt", "notas.txt", false, 4, 1),
        RemoteEntry("datos.xlsx", "datos.xlsx", false, 4, 1),
        RemoteEntry("sin_extension", "sin_extension", false, 4, 1),
        RemoteEntry("video.mp4", "video.mp4", false, 4, 1),
    )
    private val allNames = listOf("Facturas", "contrato.PDF", "datos.xlsx", "foto.JPG", "notas.txt", "plano.pdf", "sin_extension", "video.mp4")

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
        override val conn get() = this@BrowserTypeFilterTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        var root: List<RemoteEntry> = mixed
        @Volatile var listCalls = 0
        override fun list(path: String): List<RemoteEntry> { listCalls++; return if (path.isEmpty()) root else emptyList() }
        override fun stat(path: String) = root.first { it.path == path }
        override fun exists(path: String) = true
        // Only the PDF the regression test previews; its bytes are fake, so the preview falls back to «no preview».
        override fun download(path: String, out: OutputStream, progress: Progress?): Long =
            if (path == "contrato.PDF") "%PDF-fake".toByteArray().also(out::write).size.toLong() else error("Unexpected download")
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected remote mutation")
        override fun rename(from: String, toName: String): String = error("Unexpected remote mutation")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() {}
    }

    // ---- set-up ------------------------------------------------------------------------------

    private fun render(spanish: Boolean = true, root: Boolean = false): AppViewModel {
        L.es = spanish
        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = session
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val model = AppViewModel(app).also { vm = it }
        model.openConnection(conn)
        waitUntil { model.browser.value.connId == conn.id && !model.browser.value.loading && model.browser.value.entries.size == session.root.size }

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        // Same as Root: the screen comes from the stack, so opening a folder hands BrowserScreen a new Screen.Browser.
        content.setContent {
            if (root) { MaterialTheme { Root(model, onExit = {}) }; return@setContent }
            val stack by model.stack.collectAsState()
            MaterialTheme { (stack.last() as? Screen.Browser)?.let { BrowserScreen(model, it) } }
        }
        settle()
        return model
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            settleOnce()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Condition not met within 10 seconds")
    }

    private fun settleOnce() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        frameNanos += 32_000_000L
        frames.sendFrame(frameNanos)
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        if (::content.isInitialized) {
            content.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
            content.layout(0, 0, 1080, 2400)
            // Same size means View.measure is a no-op, and Compose only asks for a redraw: run its own pass.
            composeView(content)?.let { it.javaClass.getMethod("measureAndLayout", Boolean::class.javaPrimitiveType).invoke(it, false) }
        }
    }

    private fun composeView(view: View): View? = when {
        view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView" -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeView(view.getChildAt(it)) }
        else -> null
    }

    private fun settle() = repeat(20) { settleOnce() }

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
    private fun screenTexts() = screenNodes().flatMap(::texts)
    private fun click(n: SemanticsNode) = assertTrue(checkNotNull(n.config[SemanticsActions.OnClick].action).invoke())

    /** Names of the list rows, top to bottom on screen (LazyColumn's semantics order is not the visual order after items come back). */
    private fun rows(): List<String> = screenNodes()
        .filter { it.config.contains(SemanticsActions.OnLongClick) }
        .sortedBy { it.boundsInRoot.top }
        .map { r -> texts(r).first() }

    private fun row(name: String) = screenNodes().single { name in texts(it) && it.config.contains(SemanticsActions.OnLongClick) }

    private fun popupNodes(): List<SemanticsNode> {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val global = wmg.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val roots = (wmg.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
        val activityRoot = controller!!.get().window.decorView
        return roots.filter { it !== activityRoot && it.isAttachedToWindow }.mapNotNull(::owner).flatMap { o -> flatten(o.unmergedRootSemanticsNode) }
    }

    /** Opens «Ordenar» and taps the menu item whose text starts with [label] (the active one carries « ✓»). */
    private fun chooseType(label: String) {
        click(screenNodes().single { (if (L.es) "Ordenar" else "Sort") in descriptions(it) && it.config.contains(SemanticsActions.OnClick) })
        settle()
        val items = popupNodes().filter { n -> n.config.contains(SemanticsActions.OnClick) && flatten(n).any { t -> texts(t).any { it == label || it == "$label ✓" } } }
        assertTrue("no «$label» in the Sort menu: ${popupNodes().flatMap(::texts)}", items.isNotEmpty())
        click(items.minBy { flatten(it).size })
        settle()
    }

    private fun chip(): SemanticsNode? = screenNodes().singleOrNull { n -> texts(n).any { it.startsWith(if (L.es) "Tipo: " else "Type: ") } && n.config.contains(SemanticsActions.OnClick) }

    // ---- classification ------------------------------------------------------------------------

    @Test fun fileTypeOf_classifiesByExtension_ignoringCase() {
        assertEquals(FileType.PDF, fileTypeOf("contrato.PDF"))
        assertEquals(FileType.IMAGE, fileTypeOf("foto.JPG"))
        assertEquals(FileType.DOCUMENT, fileTypeOf("notas.txt"))
        assertEquals(FileType.SPREADSHEET, fileTypeOf("datos.xlsx"))
        assertEquals(FileType.VIDEO, fileTypeOf("video.mp4"))
        assertEquals(FileType.AUDIO, fileTypeOf("cancion.mp3"))
        assertNull(fileTypeOf("sin_extension"))
    }

    // ---- CA1–CA7 -------------------------------------------------------------------------------

    @Test fun ca1_pdfShowsFoldersAndPdfsInNameOrder() {
        render()
        assertEquals(allNames, rows())
        chooseType("PDF")
        assertEquals(listOf("Facturas", "contrato.PDF", "plano.pdf"), rows())
    }

    @Test fun ca1_pdf_en() {
        render(spanish = false)
        chooseType("PDF")
        assertEquals(listOf("Facturas", "contrato.PDF", "plano.pdf"), rows())
        assertTrue(screenTexts().toString(), "Type: PDF" in screenTexts())
    }

    @Test fun ca2_imagesShowsFolderAndPhoto_noExtensionOnlyUnderAll() {
        render()
        chooseType("Imágenes")
        assertEquals(listOf("Facturas", "foto.JPG"), rows())
        for (t in listOf("PDF", "Documentos", "Hojas de cálculo", "Vídeo", "Audio")) {
            chooseType(t)
            assertFalse("$t: ${rows()}", "sin_extension" in rows())
        }
        chooseType("Todos")
        assertEquals(allNames, rows())
    }

    @Test fun ca3_chipShowsTypeAndItsCloseRestoresAll() {
        render()
        val before = rows()
        assertNull(chip())
        chooseType("PDF")
        val c = checkNotNull(chip()) { "no chip: ${screenTexts()}" }
        assertTrue(texts(c).toString(), "Tipo: PDF" in texts(c))
        assertTrue(descriptions(c).toString(), "Quitar filtro" in descriptions(c))
        click(c)
        settle()
        assertNull(chip())
        assertEquals(before, rows())
        assertEquals(8, rows().size)
    }

    @Test fun ca4_searchCombinesWithFilter_andClearingSearchKeepsFilter() {
        val vm = render()
        chooseType("PDF")
        vm.setQuery("contrato"); settle()
        assertEquals(listOf("contrato.PDF"), rows())
        vm.setQuery(""); settle()
        assertTrue(screenTexts().toString(), "Tipo: PDF" in screenTexts())
        assertEquals(listOf("Facturas", "contrato.PDF", "plano.pdf"), rows())
    }

    @Test fun ca5_audioHere_leavesOnlyTheFolder() {
        render()
        chooseType("Audio")
        assertEquals(listOf("Facturas"), rows())
    }

    @Test fun ca5_audioInFolderWithoutAudio_showsMessageAndClearButton() {
        session.root = mixed.filter { !it.isDirectory }
        render()
        chooseType("Audio")
        assertEquals(emptyList<String>(), rows())
        assertTrue(screenTexts().toString(), "Ningún archivo de audio en esta carpeta" in screenTexts())
        val clear = screenNodes().filter { n -> n.config.contains(SemanticsActions.OnClick) && "Quitar filtro" in texts(n) }
        assertEquals(screenTexts().toString(), 1, clear.size)
        click(clear.single())
        settle()
        assertEquals(screenTexts().toString(), allNames - "Facturas", rows())
        assertNull(chip())
    }

    @Test fun ca6_changingTheFilterNeverCallsTheServer() {
        render()
        val before = session.listCalls
        chooseType("PDF"); chooseType("Imágenes"); chooseType("Todos")
        assertEquals(before, session.listCalls)
    }

    @Test fun ca7_openingAFolderResetsTheFilter() {
        val vm = render()
        chooseType("PDF")
        assertTrue("Tipo: PDF" in screenTexts())
        click(row("Facturas"))
        waitUntil { vm.browser.value.path.endsWith("Facturas") && !vm.browser.value.loading }
        settle()
        assertNull("chip still visible: ${screenTexts()}", chip())
        assertTrue(screenTexts().toString(), "Esta carpeta está vacía." in screenTexts())
        vm.back()
        waitUntil { vm.browser.value.path.isEmpty() && !vm.browser.value.loading && vm.browser.value.entries.size == 8 }
        settle()
        assertEquals(screenTexts().toString(), allNames, rows())
        assertNull(chip())
    }

    /** Regression: the filter was lost after previewing a file and coming back with «Atrás». */
    @Test fun previewThenBack_keepsTheFilter() {
        val vm = render(root = true)
        chooseType("PDF")
        click(row("contrato.PDF"))
        waitUntil { vm.stack.value.last() is Screen.Preview }
        settle()
        assertNull("chip on the preview: ${screenTexts()}", chip())
        click(screenNodes().single { "Atrás" in descriptions(it) && it.config.contains(SemanticsActions.OnClick) })
        waitUntil { vm.stack.value.last() is Screen.Browser && !vm.browser.value.loading && vm.browser.value.entries.size == 8 }
        settle()
        assertTrue(screenTexts().toString(), "Tipo: PDF" in screenTexts())
        assertEquals(listOf("Facturas", "contrato.PDF", "plano.pdf"), rows())
    }

    /** CA7 through Root: the state kept for previews must not bring the filter back when going up a folder. */
    @Test fun ca7_throughRoot_folderAndBackUpResetsTheFilter() {
        val vm = render(root = true)
        chooseType("PDF")
        click(row("Facturas"))
        waitUntil { vm.browser.value.path.endsWith("Facturas") && !vm.browser.value.loading }
        settle()
        assertNull("chip inside Facturas: ${screenTexts()}", chip())
        vm.back()
        waitUntil { vm.browser.value.path.isEmpty() && !vm.browser.value.loading && vm.browser.value.entries.size == 8 }
        settle()
        assertNull("chip came back: ${screenTexts()}", chip())
        assertEquals(allNames, rows())
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        L.es = previousLanguage
    }
}
