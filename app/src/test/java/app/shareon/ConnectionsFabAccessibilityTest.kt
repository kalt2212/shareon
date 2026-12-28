package app.shareon

import android.app.Application
import android.graphics.Insets
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.core.ManagedState
import app.shareon.core.Policy
import app.shareon.core.SmbConnection
import app.shareon.ui.AppViewModel
import app.shareon.ui.ConnectionItem
import app.shareon.ui.ConnectionsContent
import app.shareon.ui.ConnectionsScreen
import app.shareon.ui.Screen
import app.shareon.ui.ShareonTheme
import app.shareon.ui.addressWithBreaks
import app.shareon.ui.effectiveFolder
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.annotation.GraphicsMode

/** Renders the actual screen/library and checks the merged name; no matcher adds semantics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionsFabAccessibilityTest {
    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private var previousLanguage: Boolean? = null

    private var widthPx = 1080
    private var heightPx = 2400
    private var bars: WindowInsets? = null
    private lateinit var viewport: View

    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            // Publish the synthetic window before the frame that measures the screen.
            bars?.let { viewport.dispatchApplyWindowInsets(it) }
            dispatcher.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            frameNanos += 32_000_000L
            frames.sendFrame(frameNanos)
            dispatcher.scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            // On a device, layout left pending by a recomposition runs when the view draws.
            // Nothing draws here, so force it or new nodes keep a zero size. requestLayout() would also
            // reach the window, which then lays the screen out at its own smaller size and drops rows.
            listOfNotNull(viewport, content, content.getChildAt(0)).forEach { it.forceLayout() }
            viewport.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            viewport.layout(0, 0, widthPx, heightPx)
        }
    }
    private fun owner(view: View): SemanticsOwner? {
        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
            return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) owner(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun texts(n: SemanticsNode): List<String> = if (n.config.contains(SemanticsProperties.Text))
        n.config[SemanticsProperties.Text].map { it.text } else emptyList()
    private fun descriptions(n: SemanticsNode): List<String> = if (n.config.contains(SemanticsProperties.ContentDescription))
        n.config[SemanticsProperties.ContentDescription] else emptyList()
    private fun pathToText(n: SemanticsNode, expected: String): List<SemanticsNode>? {
        if (expected in texts(n)) return listOf(n)
        for (child in n.children) pathToText(child, expected)?.let { return listOf(n) + it }
        return null
    }
    private fun flatten(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::flatten)
    private fun render(screen: @Composable () -> Unit): SemanticsOwner {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        if (bars != null) activity.window.setDecorFitsSystemWindows(false)
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        viewport = bars?.let { fixture ->
            // Android can dispatch its own insets during idle. Keep a single source
            // at the window boundary and let Compose consume it without host padding.
            FrameLayout(activity).apply {
                setOnApplyWindowInsetsListener { _, _ -> fixture }
                addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        } ?: content
        activity.setContentView(viewport)
        content.setContent { ShareonTheme { screen() } }
        settle()
        return checkNotNull(owner(content))
    }

    // ADR-113: exercise the full edge-to-edge screen. Never pad the test host.
    private fun tapCenter(node: SemanticsNode) {
        val center = node.touchBoundsInRoot.center
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, center.x, center.y, 0)
            try {
                assertTrue("Unhandled touch at $center", content.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        settle()
    }

    private fun menuWindows(): List<View> {
        val type = Class.forName("android.view.WindowManagerGlobal")
        val global = type.getMethod("getInstance").invoke(null)
        val roots = type.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<*>
        return roots.filterIsInstance<View>().filter { root ->
            root !== controller!!.get().window.decorView && owner(root)?.let { popup ->
                flatten(popup.unmergedRootSemanticsNode).any { L.t("Editar", "Edit") in texts(it) }
            } == true
        }
    }

    private fun checkBars(spanish: Boolean, landscape: Boolean, navigation: Insets, scale: Float, portraitWidth: Int = 720) {
        widthPx = if (landscape) 1600 else portraitWidth
        heightPx = if (landscape) 720 else 1600
        val density = Density(2f, fontScale = scale)
        val status = Insets.of(0, 48, 0, 0)
        bars = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), status)
            .setInsets(WindowInsets.Type.navigationBars(), navigation)
            .setVisible(WindowInsets.Type.systemBars(), true)
            .build()
        val safe = Rect(navigation.left.toFloat(), status.top.toFloat(),
            (widthPx - navigation.right).toFloat(), (heightPx - navigation.bottom).toFloat())
        val app = ApplicationProvider.getApplicationContext<ShareonApp>()
        previousLanguage = L.es
        L.es = spanish
        val model = AppViewModel(app).also { vm = it }
        lateinit var input: InputModeManager
        val semantics = render {
            input = LocalInputModeManager.current
            CompositionLocalProvider(LocalDensity provides density) { ConnectionsScreen(model) }
        }
        fun inside(label: String, rect: Rect) {
            assertTrue("$label $rect outside $safe", rect.width > 0 && rect.height > 0 &&
                rect.left >= safe.left && rect.top >= safe.top && rect.right <= safe.right && rect.bottom <= safe.bottom)
        }
        fun target(label: String): SemanticsNode {
            // The synthetic window is viewport-local. A translation cannot fix a wrong width.
            val root = semantics.rootSemanticsNode
            assertEquals(widthPx, root.size.width)
            assertEquals(heightPx, root.size.height)
            assertEquals(0, content.left)
            assertEquals(0, content.top)
            assertEquals(0f, root.positionInRoot.x, 0f)
            assertEquals(0f, root.positionInRoot.y, 0f)
            val button = flatten(semantics.rootSemanticsNode).single {
                it.config.contains(SemanticsActions.OnClick) && label in (texts(it) + descriptions(it))
            }
            assertEquals(Role.Button, button.config[SemanticsProperties.Role])
            val touch = button.touchBoundsInRoot
            inside(label, touch)
            inside(label, button.boundsInRoot)
            assertTrue("$label smaller than 48 dp: $touch", touch.width >= 48 * density.density && touch.height >= 48 * density.density)
            return button
        }
        val add = L.t("Añadir conexión", "Add connection")
        fun checkAdd() {
            val button = target(add)
            // A clipped node can look safe. Check the original measured rectangle too.
            val origin = button.positionInRoot
            inside(add, Rect(origin.x, origin.y, origin.x + button.size.width, origin.y + button.size.height))
            val text = checkNotNull(pathToText(semantics.unmergedRootSemanticsNode, add)).last()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(checkNotNull(text.config[SemanticsActions.GetTextLayoutResult].action).invoke(layouts))
            val layout = layouts.single()
            val textInput = layout.layoutInput
            assertEquals(add, textInput.text.text)
            assertFalse(layout.didOverflowHeight)
            inside(add, text.boundsInRoot)

            // Compose 1.8 rebuilds simple text semantics at the maximum constraint.
            // Reuse the shaped input at the measured width so centering and wrapping
            // belong to the visible label, not to the wider semantics paragraph.
            val size = layout.size
            val visible = MultiParagraph(
                intrinsics = layout.multiParagraph.intrinsics,
                constraints = textInput.constraints.copy(maxWidth = size.width),
                maxLines = textInput.maxLines,
                overflow = textInput.overflow,
            )
            assertFalse(visible.didExceedMaxLines)
            assertTrue(visible.height <= size.height)
            for (paragraph in listOf(layout.multiParagraph, visible)) {
                assertTrue(paragraph.lineCount > 0)
                for (line in 0 until paragraph.lineCount) {
                    assertTrue(paragraph.getLineWidth(line) <= size.width)
                    assertFalse(paragraph.isLineEllipsized(line))
                }
                val last = paragraph.lineCount - 1
                assertEquals(add.length, paragraph.getLineEnd(last))
                assertEquals(add.length, paragraph.getLineEnd(last, visibleEnd = true))
            }
            val textOrigin = text.positionInRoot
            val measured = Rect(textOrigin.x, textOrigin.y, textOrigin.x + size.width, textOrigin.y + size.height)
            val boundsToCheck = listOf(measured, text.boundsInRoot, button.boundsInRoot, safe)
            for (i in add.indices) {
                val box = visible.getBoundingBox(i).translate(textOrigin)
                // Android can round the two edges of a trailing space differently at a soft wrap.
                assertTrue(if (add[i] == ' ') box.width >= -1f else box.width > 0f)
                assertTrue(box.height > 0f)
                for (bounds in boundsToCheck) {
                    assertTrue("Clipped glyph $i", box.left >= bounds.left && box.top >= bounds.top &&
                        box.right <= bounds.right && box.bottom <= bounds.bottom)
                }
            }
            tapCenter(button)
            assertTrue(model.stack.value.last() is Screen.Editor)
            assertTrue(model.back())
            settle()
        }

        assertTrue(model.connections.value.isEmpty())
        checkAdd()
        val c = SmbConnection("adr113", "Operaciones Norte", "north.invalid", "demo")
        app.local.upsert(c)
        try {
            settle()
            assertEquals(c.id, model.connections.value.single().conn.id)
            checkAdd()
            val menuLabel = L.t("Más opciones de ${c.name}", "More options for ${c.name}")
            val menu = target(menuLabel)
            // The scrollable row may extend below the viewport with large text.
            val row = flatten(semantics.rootSemanticsNode).single {
                it.config.contains(SemanticsActions.OnClick) && L.t("Abrir ${c.name}", "Open ${c.name}") in descriptions(it)
            }
            assertFalse(menu.touchBoundsInRoot.overlaps(row.touchBoundsInRoot))
            tapCenter(menu)
            assertEquals(listOf(Screen.Connections), model.stack.value)
            val popup = menuWindows().single()
            // Keyboard focus is testable here. TalkBack focus needs a device.
            assertTrue(input.requestInputMode(InputMode.Keyboard))
            popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            settle()
            assertTrue(menuWindows().isEmpty())
            assertTrue(target(menuLabel).config[SemanticsProperties.Focused])
            assertEquals(listOf(Screen.Connections), model.stack.value)
        } finally {
            app.local.delete(c.id)
        }
    }

    // ADC API 34: the old 347 px FAB ended at x=1568, 64 px inside the right bar starting at 1504.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun adcRightBarDoesNotCoverAddOrMenu() = checkBars(false, true, Insets.of(0, 0, 96, 0), 1f)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun landscapeLeftBarLargeSpanish() = checkBars(true, true, Insets.of(96, 0, 0, 0), 2f)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun landscapeGesturesLargeEnglish() = checkBars(false, true, Insets.of(0, 0, 0, 48), 2f)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun portraitThreeButtonsLargeSpanish() = checkBars(true, false, Insets.of(0, 0, 0, 96), 2f)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w360dp-h800dp-port-xhdpi")
    fun portraitGesturesEnglish() = checkBars(false, false, Insets.of(0, 0, 0, 48), 1f)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w320dp-h800dp-port-xhdpi")
    fun narrowGesturesLargeSpanish() = checkBars(true, false, Insets.of(0, 0, 0, 48), 2f, portraitWidth = 640)

    @Test fun folderUsesLastPathOrShareWithoutInventingARoot() {
        val c = SmbConnection("n", "Norte", "north.invalid", "cuentas/Archivo")
        assertEquals("Archivo", effectiveFolder(c))
        assertEquals("Marzo", effectiveFolder(c.copy(path = "/2026/Marzo/")))
        assertNull(effectiveFolder(c.copy(share = "", path = "/")))
    }

    @Test fun wrappingPreservesTheAddressAndKeepsTheSchemeTogether() {
        val original = "sftp://norte.ops.example:2222/Cierres"
        val display = addressWithBreaks(original)
        assertEquals("sftp://​norte.​ops.​example:​2222/​Cierres", display)
        assertEquals(original, display.replace("​", ""))
    }

    private fun checkRows(spanish: Boolean) {
        previousLanguage = L.es
        L.es = spanish
        val north = SmbConnection("n", "Operaciones logísticas Norte", "north.invalid", "demo", path = "2026/Cierres mensuales", managed = true, readOnly = true)
        val south = north.copy(id = "s", name = "Operaciones logísticas Sur", host = "south.invalid", encrypt = false)
        val rows = listOf(north, south).map { ConnectionItem(it, editable = false, deletable = false, locked = true) }
        val managed = ManagedState(listOf(north, south), Policy(allowUserConnections = false), emptySet(), emptyList(), true, emptyMap())
        val opened = mutableListOf<String>()
        var menuId: String? = null
        val density = Density(1080f / 320f, fontScale = 2f)
        val semantics = render {
            CompositionLocalProvider(LocalDensity provides density) {
                ConnectionsContent(rows, managed, onOpen = { opened.add(it.id) }, onAdd = { fail("Managed policy forbids adding") }) { item, expanded, _ ->
                    if (expanded) SideEffect { menuId = item.conn.id }
                }
            }
        }
        val nodes = flatten(semantics.rootSemanticsNode)
        val actions = nodes.filter { it.config.contains(SemanticsActions.OnClick) }
        assertEquals("Only open and menu per destination", 4, actions.size)
        assertFalse(nodes.any { L.t("Añadir conexión", "Add connection") in texts(it) })
        for (c in listOf(north, south)) {
            val row = actions.single { L.t("Abrir ${c.name}", "Open ${c.name}") in descriptions(it) }
            val status = row.config[SemanticsProperties.StateDescription]
            assertTrue(status.startsWith("Cierres mensuales, ${c.url}, "))
            assertFalse(status.contains('​'))
            val security = if (c.encrypt) L.t("Cifrado", "Encrypted") else L.t("Sin cifrar", "Not encrypted")
            for (label in listOf(c.url, "SMB", "MDM", security, L.t("Solo lectura", "Read-only"), L.t("Bloqueada por tu empresa", "Locked by your organization"))) {
                assertTrue(status, status.contains(label))
            }
            assertTrue(checkNotNull(row.config[SemanticsActions.OnClick].action).invoke())
        }
        assertEquals(listOf("n", "s"), opened)
        val menu = actions.single { L.t("Más opciones de ${south.name}", "More options for ${south.name}") in descriptions(it) }
        val target = 48 * density.density
        assertTrue(menu.size.width >= target && menu.size.height >= target)
        assertTrue(checkNotNull(menu.config[SemanticsActions.OnClick].action).invoke())
        settle()
        assertEquals("s", menuId)
        assertEquals(listOf("n", "s"), opened)
    }

    @Test fun spanishManagedRowsSeparateOpeningAndOptions() = checkRows(true)
    @Test fun englishManagedRowsSeparateOpeningAndOptions() = checkRows(false)

    private fun checkFab(spanish: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        previousLanguage = L.es
        L.es = spanish
        val label = if (spanish) "Añadir conexión" else "Add connection"
        val model = AppViewModel(app).also { vm = it }
        val semantics = render { ConnectionsScreen(model) }
        // The visible Text identifies the add button without adding tags, names, roles or clicks in test.
        val path = checkNotNull(pathToText(semantics.unmergedRootSemanticsNode, label)) { "Visible production add text must exist" }
        val unmergedButton = path.asReversed().first { it.config.contains(SemanticsActions.OnClick) }
        val merged = flatten(semantics.rootSemanticsNode)
        val button = merged.single { it.id == unmergedButton.id }
        val names = descriptions(button) + texts(button)
        println("FAB_SEMANTICS: language=${if (spanish) "es" else "en"}; visible=$label; mergedNames=$names; role=${button.config[SemanticsProperties.Role]}; clearingAncestors=${path.count { it.config.isClearingSemantics }}")
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertTrue(button.config.contains(SemanticsActions.OnClick))
        assertEquals("The add button needs exactly one localized accessible name", listOf(label), names)
        assertEquals("No redundant independently named descendant", 1, merged.count { label in (descriptions(it) + texts(it)) })
        val before = model.stack.value.size
        assertTrue(checkNotNull(button.config[SemanticsActions.OnClick].action).invoke())
        assertEquals(before + 1, model.stack.value.size)
        assertTrue(model.stack.value.last() is Screen.Editor)
    }
    @Test fun spanishAddConnectionHasOneMergedNameAndOpensEditor() = checkFab(true)
    @Test fun englishAddConnectionHasOneMergedNameAndOpensEditor() = checkFab(false)
    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        previousLanguage?.let { L.es = it }
    }
}
