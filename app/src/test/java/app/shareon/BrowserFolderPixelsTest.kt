package app.shareon

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Credentials
import app.shareon.core.ErrorKind
import app.shareon.core.KnownHosts
import app.shareon.core.Progress
import app.shareon.core.RemoteEntry
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.core.SmbErrors
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import app.shareon.ui.Root
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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
import java.util.concurrent.Semaphore

/**
 * ADR-112: opening a folder loaded it, but the screen kept the pixels of the previous list while taps acted on the new one.
 *
 * The semantics tree was right all along, so these tests compare pixels: what is on screen after moving between folders
 * must equal the same state drawn from scratch in another window. Frames are recorded the way the device does it, through
 * View.updateDisplayListIfDirty, so only what was invalidated is drawn again. View.draw(Canvas) would redraw everything
 * and hide the bug.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = ShareonApp::class, qualifiers = "w360dp-h640dp-xhdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserFolderPixelsTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private var conn = SmbConnection("adr112", "Synthetic ADR-112", "unused.invalid", "synthetic")
    private val folder = RemoteEntry("Contracts", "Contracts", true, 0, 1)
    private val rootList = listOf(folder) + (1..7).map { RemoteEntry("root-$it.txt", "root-$it.txt", false, 4, 1) }
    private val folderList = listOf(RemoteEntry("Level 1.pdf", "Contracts/Level 1.pdf", false, 4, 1))

    private val frameClock = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frameClock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private val session = MemorySession()
    private val windows = mutableListOf<ActivityController<ComponentActivity>>()
    private var model: AppViewModel? = null

    private inner class MemorySession : RemoteSession {
        override val conn get() = this@BrowserFolderPixelsTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        @Volatile var inFolder: () -> List<RemoteEntry> = { folderList }
        @Volatile var listCalls = 0
        override fun list(path: String): List<RemoteEntry> { listCalls++; return if (path.isEmpty()) rootList else inFolder() }
        override fun stat(path: String): RemoteEntry = error("Unexpected stat")
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?): Long = error("Unexpected download")
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected remote mutation")
        override fun rename(from: String, toName: String): String = error("Unexpected remote mutation")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected remote mutation")
        override fun close() {}
    }

    // ---- set-up --------------------------------------------------------------------------------

    /** Opens the connection, whose home folder is [path], and shows the real Root. */
    private fun open(path: String = ""): AppViewModel {
        conn = conn.copy(path = path)
        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = session
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val vm = AppViewModel(app).also { model = it }
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        vm.openConnection(conn)
        window(vm)
        waitLoaded(vm)
        return vm
    }

    private fun window(vm: AppViewModel): ComponentActivity {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { windows += it }
        controller.get().setContentView(ComposeView(controller.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { MaterialTheme { Root(vm, onExit = {}) } }
        })
        return controller.get()
    }

    private val screen get() = windows.first().get()

    private fun frames(count: Int) = repeat(count) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        frameNanos += 16_000_000L
        frameClock.sendFrame(frameNanos)
        dispatcher.scheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        windows.forEach { View::class.java.getMethod("updateDisplayListIfDirty").invoke(it.get().window.decorView) }
    }

    /** Waits for the listing and then for the refresh indicator to leave. */
    private fun waitLoaded(vm: AppViewModel) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (vm.browser.value.loading) {
            assertTrue("Listing did not finish within 10 seconds", System.nanoTime() < deadline)
            frames(1)
            Thread.sleep(5)
        }
        frames(90)
    }

    // ---- pixels --------------------------------------------------------------------------------

    private fun pixels(activity: ComponentActivity, fromRow: Int = 0): IntArray {
        val decor = activity.window.decorView
        // Otherwise Robolectric falls back to View.draw(Canvas), which hides the bug.
        assertEquals("Hardware capture unavailable", true, View::class.java.getMethod("canHaveDisplayList").invoke(decor))
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(activity.window, bitmap, {}, Handler(Looper.getMainLooper()))
        val rows = decor.height - fromRow
        return IntArray(decor.width * rows).also { bitmap.getPixels(it, 0, decor.width, 0, fromRow, decor.width, rows) }
    }

    private fun different(a: IntArray, b: IntArray) = a.indices.count { a[it] != b[it] }

    /** The screen must show [vm]'s current state, exactly as a new window draws it. */
    private fun assertScreenIsCurrent(vm: AppViewModel, fromRow: Int = 0) {
        val fresh = window(vm)
        frames(90)
        val stale = different(pixels(screen, fromRow), pixels(fresh, fromRow))
        windows.removeAt(windows.lastIndex).pause().stop().destroy()
        assertEquals("pixels on screen that do not belong to «${vm.browser.value.path}»", 0, stale)
    }

    private fun openFolder(vm: AppViewModel) {
        vm.openFolder(folder)
        waitLoaded(vm)
        assertEquals("Contracts", vm.browser.value.path)
    }

    // ---- moving between folders ----------------------------------------------------------------

    @Test fun openingAFolder_drawsItsList() {
        val vm = open()
        val before = pixels(screen)
        openFolder(vm)
        assertScreenIsCurrent(vm)
        assertNotEquals("the capture did not change at all", 0, different(before, pixels(screen)))
    }

    @Test fun goingBack_drawsTheParentList() {
        val vm = open("Contracts")
        val before = pixels(screen)
        assertTrue(vm.back())
        waitLoaded(vm)
        assertEquals("", vm.browser.value.path)
        assertScreenIsCurrent(vm)
        assertNotEquals("the capture did not change at all", 0, different(before, pixels(screen)))
    }

    @Test fun openingBackAndOpeningAgain_drawsEachList() {
        val vm = open()
        openFolder(vm)
        val inside = pixels(screen)
        vm.back()
        waitLoaded(vm)
        assertScreenIsCurrent(vm)
        openFolder(vm)
        assertScreenIsCurrent(vm)
        assertEquals(0, different(inside, pixels(screen)))
    }

    // ---- other outcomes of opening a folder ------------------------------------------------------

    @Test fun openingAnEmptyFolder_drawsTheEmptyMessage() {
        session.inFolder = { emptyList() }
        val vm = open()
        openFolder(vm)
        assertScreenIsCurrent(vm)
    }

    @Test fun openingAFolderThatFails_drawsTheError() {
        session.inFolder = { throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "synthetic") }
        val vm = open()
        openFolder(vm)
        assertEquals(ErrorKind.ACCESS_DENIED, vm.browser.value.error?.kind)
        assertScreenIsCurrent(vm)
    }

    @Test fun whileASlowFolderLoads_thePreviousListIsGone() {
        val gate = Semaphore(0)
        session.inFolder = { gate.acquire(); folderList }
        val vm = open()
        vm.openFolder(folder)
        frames(60)
        assertTrue(vm.browser.value.loading)
        // Below the spinner, whose phase is not the same in both windows.
        assertScreenIsCurrent(vm, fromRow = screen.window.decorView.height / 2)
        gate.release()
        waitLoaded(vm)
        assertScreenIsCurrent(vm)
    }

    @Test fun pullingToRefreshInsideAFolder_drawsTheNewList() {
        val vm = open()
        openFolder(vm)
        val calls = session.listCalls
        // The reload takes a few frames, as on a network: Material 3 leaves the indicator out if it ends within one.
        val gate = Semaphore(0)
        session.inFolder = { gate.acquire(); folderList + RemoteEntry("Level 2.pdf", "Contracts/Level 2.pdf", false, 4, 1) }
        val decor = screen.window.decorView
        val x = decor.width / 2f
        val start = SystemClock.uptimeMillis()
        fun touch(action: Int, y: Float) = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0).let { decor.dispatchTouchEvent(it); it.recycle() }
        touch(MotionEvent.ACTION_DOWN, 300f)
        for (y in 340..1140 step 40) { frames(1); touch(MotionEvent.ACTION_MOVE, y.toFloat()) }
        frames(1)
        touch(MotionEvent.ACTION_UP, 1140f)
        frames(40)
        assertTrue("the pull did not reload", vm.browser.value.loading)
        gate.release()
        waitLoaded(vm)
        assertEquals(calls + 1, session.listCalls)
        assertEquals(2, vm.browser.value.entries.size)
        assertScreenIsCurrent(vm)
    }

    @After fun cleanup() {
        windows.forEach { it.pause().stop().destroy() }
        recomposer.cancel(); scope.cancel(); model?.viewModelScope?.cancel()
    }
}
