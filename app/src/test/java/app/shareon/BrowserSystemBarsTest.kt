package app.shareon

import android.graphics.Insets
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.Executor

/**
 * ADR-113: inside a folder, the ⋮ of each row and the add button stay clear of the system navigation bar.
 * Renders the real edge-to-edge BrowserScreen with synthetic bars; the test host never adds padding of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSystemBarsTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val conn = SmbConnection("adr113b", "Synthetic ADR-113", "unused.invalid", "synthetic")
    private val files = (10..39).map { RemoteEntry("file$it.pdf", "file$it.pdf", false, 4, 1) }

    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    private lateinit var viewport: View
    private lateinit var bars: WindowInsets
    private lateinit var safe: Rect
    private var widthPx = 0
    private var heightPx = 0
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private val previousLanguage = L.es

    private inner class MemorySession : RemoteSession {
        override val conn get() = this@BrowserSystemBarsTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        override fun list(path: String) = files
        override fun stat(path: String) = files.first { it.path == path }
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long = error("Unexpected download")
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected remote mutation")
        override fun rename(from: String, toName: String): String = error("Unexpected remote mutation")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() {}
    }

    // ---- set-up ------------------------------------------------------------------------------

    private fun render(spanish: Boolean, landscape: Boolean, navigation: Insets) {
        L.es = spanish
        widthPx = if (landscape) 1600 else 720
        heightPx = if (landscape) 720 else 1600
        val status = Insets.of(0, 48, 0, 0)
        bars = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), status)
            .setInsets(WindowInsets.Type.navigationBars(), navigation)
            .setVisible(WindowInsets.Type.systemBars(), true)
            .build()
        safe = Rect(navigation.left.toFloat(), status.top.toFloat(),
            (widthPx - navigation.right).toFloat(), (heightPx - navigation.bottom).toFloat())

        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = MemorySession()
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val model = AppViewModel(app).also { vm = it }
        model.openConnection(conn)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (model.browser.value.loading || model.browser.value.entries.size != files.size) {
            if (System.nanoTime() > deadline) fail("The folder did not load within 10 seconds")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        activity.window.setDecorFitsSystemWindows(false)
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        // Android can dispatch its own insets during idle: keep a single source at the window boundary.
        viewport = FrameLayout(activity).apply {
            setOnApplyWindowInsetsListener { _, _ -> bars }
            addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        activity.setContentView(viewport)
        val screen = model.stack.value.last() as Screen.Browser
        content.setContent { MaterialTheme { BrowserScreen(model, screen) } }
        settle()
    }

    private fun settle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        viewport.dispatchApplyWindowInsets(bars)
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        frameNanos += 32_000_000L
        frames.sendFrame(frameNanos)
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        // Nothing draws here, so force the layout that a device would run before drawing.
        listOfNotNull(viewport, content, content.getChildAt(0)).forEach { it.forceLayout() }
        viewport.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        viewport.layout(0, 0, widthPx, heightPx)
    }

    // ---- semantics -----------------------------------------------------------------------------

    private fun owner(view: View): SemanticsOwner? {
        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
            return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) owner(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun flatten(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::flatten)
    private fun labels(n: SemanticsNode): List<String> =
        (if (n.config.contains(SemanticsProperties.Text)) n.config[SemanticsProperties.Text].map { it.text } else emptyList()) +
            (if (n.config.contains(SemanticsProperties.ContentDescription)) n.config[SemanticsProperties.ContentDescription] else emptyList())
    private fun screenNodes(): List<SemanticsNode> {
        val root = checkNotNull(owner(content)).rootSemanticsNode
        assertEquals("the screen must fill the synthetic window", widthPx to heightPx, root.size.width to root.size.height)
        return flatten(root)
    }

    /** Nodes of the menus and sheets, which live in their own windows. */
    private fun popupNodes(): List<SemanticsNode> {
        val type = Class.forName("android.view.WindowManagerGlobal")
        val global = type.getMethod("getInstance").invoke(null)
        val roots = type.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<*>
        return roots.filterIsInstance<View>().filter { it !== controller!!.get().window.decorView && it.isAttachedToWindow }
            .mapNotNull(::owner).flatMap { flatten(it.unmergedRootSemanticsNode) }
    }
    private fun popupLabels() = popupNodes().flatMap(::labels)

    private fun button(label: String) = screenNodes().single { it.config.contains(SemanticsActions.OnClick) && label in labels(it) }
    private fun menuLabel(name: String) = L.t("Acciones de «$name»", "Actions for \"$name\"")
    private fun addLabel() = L.t("Añadir", "Add")

    /** The size before clipping: a control cut by an edge would otherwise look safe. */
    private fun measured(n: SemanticsNode) =
        Rect(n.positionInRoot.x, n.positionInRoot.y, n.positionInRoot.x + n.size.width, n.positionInRoot.y + n.size.height)

    private fun assertClearOfBars(label: String, n: SemanticsNode) {
        for (r in listOf(measured(n), n.touchBoundsInRoot)) {
            assertTrue("$label $r is not inside $safe", r.width > 0 && r.height > 0 &&
                r.left >= safe.left && r.top >= safe.top && r.right <= safe.right && r.bottom <= safe.bottom)
        }
    }

    private fun tapCenter(n: SemanticsNode) {
        val center = n.touchBoundsInRoot.center
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, center.x, center.y, 0)
            try { assertTrue("Unhandled touch at $center", content.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        settle()
    }

    // ---- the row menu and the add button ---------------------------------------------------------

    private fun checkRowMenu(spanish: Boolean, landscape: Boolean, navigation: Insets) {
        render(spanish, landscape, navigation)
        val label = menuLabel("file10.pdf")
        assertClearOfBars(label, button(label))
        tapCenter(button(label))
        assertTrue("${popupLabels()}", L.t("Información", "Info") in popupLabels() && "file10.pdf" in popupLabels())
    }

    private fun checkAdd(spanish: Boolean, landscape: Boolean, navigation: Insets) {
        render(spanish, landscape, navigation)
        assertClearOfBars(addLabel(), button(addLabel()))
        tapCenter(button(addLabel()))
        assertTrue("${popupLabels()}", L.t("Subir archivo", "Upload file") in popupLabels())
    }

    /** At the end of the list the add button must not sit on the ⋮ of the last file. */
    private fun checkLastRow(landscape: Boolean, navigation: Insets) {
        render(true, landscape, navigation)
        val list = screenNodes().single { it.config.contains(SemanticsActions.ScrollToIndex) }
        assertTrue(checkNotNull(list.config[SemanticsActions.ScrollToIndex].action).invoke(files.lastIndex))
        settle()
        val label = menuLabel(files.last().name)
        val menu = button(label)
        assertClearOfBars(label, menu)
        assertFalse("${measured(menu)} under ${measured(button(addLabel()))}", measured(menu).overlaps(measured(button(addLabel()))))
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun rowMenu_landscape_barOnTheRight() = checkRowMenu(true, true, Insets.of(0, 0, 96, 0))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun rowMenu_landscape_barOnTheLeft() = checkRowMenu(false, true, Insets.of(96, 0, 0, 0))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun rowMenu_landscape_gestures() = checkRowMenu(true, true, Insets.of(0, 0, 0, 48))

    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun rowMenu_portrait_threeButtons() = checkRowMenu(false, false, Insets.of(0, 0, 0, 96))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun add_landscape_barOnTheRight() = checkAdd(true, true, Insets.of(0, 0, 96, 0))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun add_landscape_barOnTheLeft() = checkAdd(false, true, Insets.of(96, 0, 0, 0))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun add_landscape_gestures() = checkAdd(true, true, Insets.of(0, 0, 0, 48))

    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun add_portrait_threeButtons() = checkAdd(false, false, Insets.of(0, 0, 0, 96))

    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun lastRow_portrait_threeButtons() = checkLastRow(false, Insets.of(0, 0, 0, 96))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun lastRow_landscape_barOnTheRight() = checkLastRow(true, Insets.of(0, 0, 96, 0))

    // ---- the rest of the row and the header with the bar on the left -------------------------------

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun rowAndFilterChip_landscape_barOnTheLeft() {
        render(true, true, Insets.of(96, 0, 0, 0))
        val row = screenNodes().single { it.config.contains(SemanticsActions.OnLongClick) && "file10.pdf" in labels(it) }
        assertClearOfBars("row", row)
        tapCenter(button("Ordenar"))
        val pdf = popupNodes().filter { n -> n.config.contains(SemanticsActions.OnClick) && flatten(n).any { "PDF" in labels(it) } }.minBy { flatten(it).size }
        assertTrue(checkNotNull(pdf.config[SemanticsActions.OnClick].action).invoke())
        settle()
        assertClearOfBars("chip", button("Tipo: PDF"))
    }

    // ---- ADR-121: the selection bar ------------------------------------------------------------------

    private fun checkSelectionBar(landscape: Boolean, navigation: Insets) {
        render(true, landscape, navigation)
        val row = screenNodes().single { it.config.contains(SemanticsActions.OnLongClick) && "file10.pdf" in labels(it) }
        assertTrue(checkNotNull(row.config[SemanticsActions.OnLongClick].action).invoke())
        settle()
        for (label in listOf("Salir de la selección", "Seleccionar todo", "Descargar", "Borrar")) assertClearOfBars(label, button(label))
        tapCenter(button("Seleccionar todo"))
        assertTrue(screenNodes().any { "${files.size} seleccionados" in labels(it) })
        assertClearOfBars("row", screenNodes().single { it.config.contains(SemanticsActions.OnLongClick) && "file10.pdf" in labels(it) })
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun selectionBar_landscape_barOnTheRight() = checkSelectionBar(true, Insets.of(0, 0, 96, 0))

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun selectionBar_landscape_barOnTheLeft() = checkSelectionBar(true, Insets.of(96, 0, 0, 0))

    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun selectionBar_portrait_threeButtons() = checkSelectionBar(false, Insets.of(0, 0, 0, 96))

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        app.local.delete(conn.id)
        L.es = previousLanguage
    }
}
