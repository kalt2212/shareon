package app.shareon

import android.content.Context
import android.content.RestrictionsManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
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
import androidx.compose.ui.state.ToggleableState
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Credentials
import app.shareon.core.ErrorKind
import app.shareon.core.KnownHosts
import app.shareon.core.L
import app.shareon.core.Progress
import app.shareon.core.Protocol
import app.shareon.core.RemoteEntry
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import app.shareon.core.SmbErrors
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditEvent
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.Auditor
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * ADR-121: mark several files and download or delete them at once.
 * Renders the real BrowserScreen over the real ViewModel, auditor and Storage Access Framework calls; only the
 * server and the document provider are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSelectionTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private var conn = SmbConnection("adr121", "Synthetic ADR-121", "unused.invalid", "synthetic")
    private val folder = RemoteEntry("Docs", "Docs", true, 0, 1)
    private val session = MemorySession()

    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var auditor: Auditor
    private lateinit var content: ComposeView
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private val previousLanguage = L.es

    private inner class MemorySession : RemoteSession {
        val entries = CopyOnWriteArrayList(listOf("A.txt", "B.txt", "C.txt").map { RemoteEntry(it, it, false, 4, 1) } + folder)
        val deleted = CopyOnWriteArrayList<String>()
        val downloads = CopyOnWriteArrayList<String>()
        var onDelete: (RemoteEntry) -> Unit = {}
        var onDownload: (String) -> Unit = {}
        override val conn get() = this@BrowserSelectionTest.conn
        override val protocolInfo = "memory-only"
        override val isEncrypted = true
        override val isConnected = true
        override fun list(path: String): List<RemoteEntry> = if (path.isEmpty()) entries.toList() else emptyList()
        override fun stat(path: String) = entries.first { it.path == path }
        override fun exists(path: String) = entries.any { it.path == path }
        override fun download(path: String, out: OutputStream, progress: Progress?): Long {
            downloads += path
            progress?.invoke(0, 4)
            onDownload(path)
            out.write("NEW ".toByteArray())
            progress?.invoke(4, 4)
            return 4
        }
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected mkdir")
        override fun rename(from: String, toName: String): String = error("Unexpected rename")
        /** Like the real sessions: only FTP asks while it empties a folder. */
        override fun deleteTree(entry: RemoteEntry, proceed: () -> Boolean) {
            if (conn.protocol != Protocol.FTPS) return delete(entry)
            onDelete(entry)
            if (!proceed()) throw SmbErrors.of(ErrorKind.FTP_DELETE_INTERRUPTED, "synthetic")
            deleted += entry.path
        }
        override fun delete(entry: RemoteEntry) {
            onDelete(entry)
            deleted += entry.path
            entries.removeIf { it.path == entry.path }
        }
        override fun close() {}
    }

    // ---- set-up ------------------------------------------------------------------------------

    private fun policy(vararg off: String) {
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(Bundle().apply {
            putString("audit_endpoint", "https://siem.invalid/events")
            off.forEach { putBoolean(it, false) }
        })
        app.config.reload()
    }

    private fun render(spanish: Boolean = true, vararg off: String): AppViewModel {
        L.es = spanish
        auditor = Auditor(app, Executor { it.run() })
        ShareonApp::class.java.getDeclaredField("auditor").apply { isAccessible = true }.set(app, auditor)
        policy(*off)
        val manager = SessionManager({ Credentials() }, KnownHosts.Memory(), Executor { it.run() })
        @Suppress("UNCHECKED_CAST")
        val pool = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(manager) as MutableMap<String, RemoteSession>
        pool[conn.id] = session
        ShareonApp::class.java.getDeclaredField("sessions").apply { isAccessible = true }.set(app, manager)
        app.local.upsert(conn)
        val model = AppViewModel(app).also { vm = it }
        model.openConnection(conn)
        waitUntil { !model.browser.value.loading && model.browser.value.entries.size == 4 }

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        val screen = model.stack.value.last() as Screen.Browser
        content.setContent { MaterialTheme { BrowserScreen(model, screen) } }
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

    private fun settle() = repeat(20) {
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

    /** The end of a group operation: a summary in a message or in a dialog, and nothing still running. */
    private fun waitSummary(model: AppViewModel) {
        waitUntil { model.transfer.value == null && (model.toast.value != null || model.notice.value != null) && !model.browser.value.loading }
        settle()
    }

    private fun events(action: AuditAction): List<AuditEvent> = auditor.log.peek(50).filter { it.action == action }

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
    private fun screenNodes() = flatten(checkNotNull(owner(content)).rootSemanticsNode)
    private fun screenLabels() = screenNodes().flatMap(::labels)

    /** Nodes of the dialogs and sheets, which live in their own windows. */
    private fun popupNodes(): List<SemanticsNode> {
        val type = Class.forName("android.view.WindowManagerGlobal")
        val global = type.getMethod("getInstance").invoke(null)
        val roots = type.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<*>
        return roots.filterIsInstance<View>().filter { it !== controller!!.get().window.decorView && it.isAttachedToWindow }
            .mapNotNull(::owner).flatMap { flatten(it.unmergedRootSemanticsNode) }
    }
    private fun popupLabels() = popupNodes().flatMap(::labels)

    private fun row(name: String) = screenNodes().single { name in labels(it) && it.config.contains(SemanticsActions.OnLongClick) }
    private fun button(label: String): SemanticsNode? = screenNodes().singleOrNull { label in labels(it) && it.config.contains(SemanticsActions.OnClick) }
    private fun click(n: SemanticsNode?) {
        assertTrue(checkNotNull(checkNotNull(n) { "Missing control. Screen: ${screenLabels()}" }.config[SemanticsActions.OnClick].action).invoke())
        settle()
    }
    private fun longPress(name: String) {
        assertTrue(checkNotNull(row(name).config[SemanticsActions.OnLongClick].action).invoke())
        settle()
    }
    private fun clickInDialog(label: String) = click(popupNodes()
        .filter { n -> n.config.contains(SemanticsActions.OnClick) && flatten(n).any { label in labels(it) } }.minByOrNull { flatten(it).size })
    private fun marked(name: String): ToggleableState? = row(name).config.let {
        if (it.contains(SemanticsProperties.ToggleableState)) it[SemanticsProperties.ToggleableState] else null
    }

    // ---- marking -------------------------------------------------------------------------------

    private fun longPressMarks(spanish: Boolean) {
        val model = render(spanish)
        assertEquals(L.t("Seleccionar", "Select"), row("B.txt").config[SemanticsActions.OnLongClick].label)
        assertNull("outside the mode a row is not a checkbox", marked("B.txt"))
        longPress("B.txt")
        assertTrue("no action sheet: ${popupLabels()}", popupLabels().isEmpty())
        assertTrue("${screenLabels()}", L.t("1 seleccionado", "1 selected") in screenLabels())
        assertEquals(ToggleableState.On, marked("B.txt"))
        assertEquals(ToggleableState.Off, marked("A.txt"))
        click(row("Docs"))
        assertTrue("${screenLabels()}", L.t("2 seleccionados", "2 selected") in screenLabels())
        assertEquals("a tap marks the folder instead of opening it", "", model.browser.value.path)
        click(row("Docs")); click(row("B.txt"))
        assertNull("unmarking the last one leaves the mode", marked("B.txt"))
        assertTrue(session.downloads.isEmpty())
    }
    @Test fun longPressMarksAndTapsToggle_es() = longPressMarks(true)
    @Test fun longPressMarksAndTapsToggle_en() = longPressMarks(false)

    @Test fun selectAllMarksOnlyWhatTheSearchShows() {
        val model = render()
        longPress("A.txt"); click(button("Seleccionar todo"))
        assertTrue("${screenLabels()}", "4 seleccionados" in screenLabels())
        click(button("Salir de la selección"))
        model.setQuery("txt"); settle()
        longPress("A.txt"); click(button("Seleccionar todo"))
        assertTrue("${screenLabels()}", "3 seleccionados" in screenLabels())
    }

    @Test fun closeAndBackLeaveTheModeWithoutLeavingTheFolder() {
        val model = render()
        longPress("A.txt"); click(button("Salir de la selección"))
        assertNull(marked("A.txt"))
        longPress("A.txt")
        assertTrue(model.back()); settle()
        assertNull(marked("A.txt"))
        assertTrue("Back must not leave the folder", model.stack.value.last() is Screen.Browser)
        assertTrue(model.back())
        assertTrue(model.stack.value.last() is Screen.Connections)
    }

    @Test fun marksDoNotFollowIntoAnotherFolder() {
        val model = render()
        longPress("A.txt")
        model.goToPath("Docs"); waitUntil { !model.browser.value.loading }
        model.goToPath(""); waitUntil { !model.browser.value.loading && model.browser.value.entries.size == 4 }
        settle()
        assertNull(marked("A.txt"))
    }

    // ---- deleting ------------------------------------------------------------------------------

    @Test fun deleteAsksOnceWithTheCountAndAuditsEachFile() {
        val model = render()
        longPress("A.txt"); click(row("B.txt")); click(row("Docs"))
        click(button("Borrar"))
        assertTrue("${popupLabels()}", "¿Eliminar 3 elementos?" in popupLabels())
        assertTrue("${popupLabels()}", popupLabels().any { "2 archivos y 1 carpeta" in it && "con todo su contenido" in it })
        assertTrue(session.deleted.isEmpty())
        clickInDialog("Cancelar")
        assertTrue(session.deleted.isEmpty())
        assertEquals("cancelling keeps the marks", ToggleableState.On, marked("A.txt"))

        click(button("Borrar")); clickInDialog("Eliminar")
        waitSummary(model)
        assertEquals(setOf("A.txt", "B.txt", "Docs"), session.deleted.toSet())
        assertEquals("3 elementos eliminados", model.toast.value?.text)
        assertEquals(listOf("C.txt"), model.browser.value.entries.map { it.name })

        // Each event is the one the single delete records.
        model.consumeToast()
        model.delete(session.entries.single()); waitSummary(model)
        val events = events(AuditAction.DELETE)
        assertEquals(setOf("A.txt", "B.txt", "Docs", "C.txt"), events.map { it.path }.toSet())
        assertEquals(4, events.size)
        assertEquals(1, events.map { it.copy(id = "", time = 0, path = "") }.toSet().size)
        assertEquals(AuditOutcome.SUCCESS, events.first().outcome)
    }

    @Test fun deleteSummaryNamesWhatFailedAndContinues() {
        val model = render(spanish = false)
        session.onDelete = { if (it.name == "B.txt") throw SmbErrors.of(ErrorKind.ACCESS_DENIED, "synthetic") }
        model.deleteAll(session.entries.filter { !it.isDirectory })
        waitSummary(model)
        assertEquals(listOf("A.txt", "C.txt"), session.deleted.sorted())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Deleted: 2 of 3" in message && "B.txt" in message && "A.txt" !in message)
        assertEquals(mapOf("A.txt" to AuditOutcome.SUCCESS, "B.txt" to AuditOutcome.FAILURE, "C.txt" to AuditOutcome.SUCCESS),
            events(AuditAction.DELETE).associate { it.path to it.outcome })
        assertEquals("ACCESS_DENIED", events(AuditAction.DELETE).single { it.path == "B.txt" }.detail)
    }

    /** Repeating a wrong password for every file could lock the account; a lost server would time out every time. */
    @Test fun aConnectionErrorStopsTheGroup() {
        val model = render()
        session.onDelete = { if (it.name == "B.txt") throw SmbErrors.of(ErrorKind.AUTH_FAILED, "synthetic") }
        model.deleteAll(session.entries.filter { !it.isDirectory })
        waitSummary(model)
        assertEquals(listOf("A.txt"), session.deleted.toList())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Eliminados: 1 de 3" in message && "Sin intentar: 1" in message)
        assertEquals(2, events(AuditAction.DELETE).size)
    }

    @Test fun cancelStopsBeforeTheNextFile() {
        val model = render()
        session.onDelete = { checkNotNull(model.transfer.value?.cancel).invoke() }
        model.deleteAll(session.entries.filter { !it.isDirectory })
        waitSummary(model)
        assertEquals(listOf("A.txt"), session.deleted.toList())
        assertTrue(checkNotNull(model.notice.value).message, "Sin intentar: 2" in model.notice.value!!.message)
    }

    @Test fun theConfirmationCountsFilesAndFoldersApart() {
        render(spanish = false)
        longPress("Docs"); click(button("Delete"))
        assertTrue("${popupLabels()}", popupLabels().any { it.startsWith("1 folder.") && "everything inside" in it })
        clickInDialog("Cancel"); click(row("Docs"))
        longPress("A.txt"); click(row("B.txt")); click(button("Delete"))
        assertTrue("${popupLabels()}", popupLabels().any { it.startsWith("2 files.") && "folder" !in it })
    }

    /** Most servers delete a folder in one request: a Cancel button would do nothing. */
    @Test fun aSingleFolderOffersNoCancelAndSaysWhy() {
        val model = render()
        val release = CountDownLatch(1)
        session.onDelete = { check(release.await(20, TimeUnit.SECONDS)) }
        try {
            model.deleteAll(listOf(folder))
            waitUntil { model.transfer.value != null }
            settle()
            assertNull("${screenLabels()}", button("Cancelar"))
            assertNull(model.transfer.value?.cancel)
            assertTrue("${screenLabels()}", "Una carpeta que ya se está borrando no se puede detener." in screenLabels())
        } finally { release.countDown() }
        waitSummary(model)
        assertEquals("1 elemento eliminado", model.toast.value?.text)
    }

    @Test fun stoppingDuringAFolderKeepsTheRestAndSaysTheFolderIsGone() {
        val model = render()
        val stopped = CountDownLatch(1)
        session.onDelete = { check(stopped.await(20, TimeUnit.SECONDS)) }
        try {
            model.deleteAll(listOf(folder) + session.entries.take(2))
            waitUntil { model.transfer.value != null }
            settle()
            assertNull("${screenLabels()}", button("Cancelar"))
            click(button("No borrar el resto"))
            assertNull("a second press would do nothing", button("No borrar el resto"))
            assertTrue("${screenLabels()}", "Se detendrá al terminar este elemento." in screenLabels())
        } finally { stopped.countDown() }
        waitSummary(model)
        assertEquals(listOf("Docs"), session.deleted.toList())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Eliminados: 1 de 3" in message && "Sin intentar: 2" in message &&
            "«Docs» ya se estaba borrando y se ha eliminado con todo su contenido." in message)
    }

    @Test fun anFtpFolderIsCancelledMidwayAndAudited() {
        conn = conn.copy(protocol = Protocol.FTPS)
        val model = render()
        session.onDelete = {
            assertNull("a real Cancel", model.transfer.value?.cancelLabel)
            checkNotNull(model.transfer.value?.cancel).invoke()
        }
        model.deleteAll(listOf(folder, session.entries.first()))
        waitSummary(model)
        assertTrue(session.deleted.isEmpty())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Eliminados: 0 de 2" in message && "• Docs: " in message && "Sin intentar: 1" in message)
        val event = events(AuditAction.DELETE).single()
        assertEquals(listOf("Docs", "FTP_DELETE_INTERRUPTED"), listOf(event.path, event.detail))
        assertEquals(AuditOutcome.FAILURE, event.outcome)
    }

    private fun deleteForbidden(detail: String, vararg off: String) {
        val model = render(true, *off)
        longPress("A.txt")
        assertNull("${screenLabels()}", button("Borrar"))
        model.deleteAll(session.entries.take(2))
        waitSummary(model)
        assertTrue(session.deleted.isEmpty())
        assertEquals("Tu empresa no permite esta acción", model.toast.value?.text)
        assertEquals(listOf("A.txt", "B.txt"), events(AuditAction.DELETE).map { it.path })
        assertTrue(events(AuditAction.DELETE).all { it.outcome == AuditOutcome.BLOCKED && it.detail == detail })
    }
    @Test fun allowDeleteFalseCannotBeBypassed() = deleteForbidden("policy", "allow_delete")
    @Test fun readOnlyCannotBeBypassed() { conn = conn.copy(readOnly = true); deleteForbidden("read_only") }

    @Test fun deletePolicyWithdrawnHalfwayBlocksTheRest() {
        val model = render()
        session.onDelete = { policy("allow_delete") }
        model.deleteAll(session.entries.filter { !it.isDirectory })
        waitSummary(model)
        assertEquals(listOf("A.txt"), session.deleted.toList())
        assertEquals(listOf(AuditOutcome.SUCCESS, AuditOutcome.BLOCKED, AuditOutcome.BLOCKED), events(AuditAction.DELETE).map { it.outcome })
    }

    // ---- downloading ---------------------------------------------------------------------------

    private lateinit var phone: SyncSafTest.ProjectDocuments
    private fun phoneFolder(): Uri {
        val authority = "app.shareon.synthetic.downloads"
        phone = SyncSafTest.ProjectDocuments(File(app.cacheDir, "downloads-${UUID.randomUUID()}").apply { mkdirs() })
        val info = ProviderInfo().apply {
            this.authority = authority; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission
        }
        phone.attachInfo(app, info)
        ShadowContentResolver.registerProviderInternal(authority, SyncSafTest.LegacyQueryBridge(phone).apply { attachInfo(app, info) })
        return DocumentsContract.buildTreeDocumentUri(authority, "root")
    }

    @Test fun downloadPicksOneFolderAndNeverOverwrites() {
        val model = render()
        val target = phoneFolder()
        phone.put("a.TXT", "OLD")
        longPress("A.txt"); click(row("B.txt"))
        click(button("Descargar"))
        assertEquals(AppViewModel.Effect.PickDownloadFolder, model.effect.value)
        assertTrue("nothing is fetched before choosing the folder", session.downloads.isEmpty())

        model.finishDownloadAll(null); settle()
        assertTrue(session.downloads.isEmpty())
        assertEquals("cancelling the picker keeps the marks", ToggleableState.On, marked("A.txt"))

        click(button("Descargar"))
        model.finishDownloadAll(target)
        waitSummary(model)
        assertEquals("2 archivos descargados", model.toast.value?.text)
        assertEquals(listOf("A (1).txt", "B.txt", "a.TXT"), phone.names())
        assertEquals("OLD", phone.text("a.TXT"))
        assertEquals("NEW ", phone.text("A (1).txt"))
        assertNull(marked("A.txt"))
        val events = events(AuditAction.EXPORT_SAVE)
        assertEquals(listOf("A.txt", "B.txt"), events.map { it.path })
        assertTrue("$events", events.all { it.outcome == AuditOutcome.SUCCESS && it.size == 4L && it.target == target.authority })
        assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.startsWith("export-") })
    }

    @Test fun downloadSummaryNamesWhatFailedAndLeavesNoEmptyFile() {
        val model = render()
        val target = phoneFolder()
        session.onDownload = { if (it == "B.txt") throw SmbErrors.of(ErrorKind.NOT_FOUND, "synthetic") }
        model.downloadAll(session.entries.filter { !it.isDirectory })
        model.finishDownloadAll(target)
        waitSummary(model)
        assertEquals(listOf("A.txt", "C.txt"), phone.names())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Descargados: 2 de 3" in message && "B.txt" in message)
        assertEquals(listOf(AuditOutcome.SUCCESS, AuditOutcome.FAILURE, AuditOutcome.SUCCESS), events(AuditAction.EXPORT_SAVE).map { it.outcome })
    }

    @Test fun aFileThatCannotBeWrittenIsRemovedFromThePhone() {
        val model = render()
        val target = phoneFolder()
        phone.denyNewOutput = true
        model.downloadAll(session.entries.take(1))
        model.finishDownloadAll(target)
        waitSummary(model)
        assertTrue("${phone.names()}", phone.names().isEmpty())
        assertTrue("A.txt" in checkNotNull(model.notice.value).message)
    }

    /** [mode] is how the document is open when the user presses Cancel: "wt" while writing, "r" while verifying. */
    private fun cancelWhileSaving(mode: String) {
        val model = render()
        val target = phoneFolder()
        phone.put("old.txt", "OLD")
        phone.onOpen = { if (it == mode) model.transfer.value?.cancel?.invoke() }
        model.downloadAll(session.entries.take(2))
        model.finishDownloadAll(target)
        waitSummary(model)
        assertEquals("nothing half saved", listOf("old.txt"), phone.names())
        assertEquals(listOf("A.txt"), session.downloads.toList())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Descargados: 0 de 2" in message && "• A.txt: Cancelado" in message && "Sin intentar: 1" in message)
        val event = events(AuditAction.EXPORT_SAVE).single()
        assertEquals("A.txt", event.path)
        assertEquals(AuditOutcome.FAILURE, event.outcome)
        assertEquals("EXPORT_EMPTY", event.detail)
        assertTrue(app.previewDir.walkTopDown().none { it.isFile && it.name.startsWith("export-") })
    }
    @Test fun cancelWhileWritingToThePhone() = cancelWhileSaving("wt")
    @Test fun cancelWhileVerifyingTheCopy() = cancelWhileSaving("r")

    /** A group and a single download record an interrupted fetch the same way. */
    @Test fun cancelWhileFetchingIsAuditedLikeTheSingleDownload() {
        val model = render()
        val target = phoneFolder()
        session.onDownload = { model.transfer.value?.cancel?.invoke() }
        model.downloadAll(session.entries.take(2))
        model.finishDownloadAll(target)
        waitSummary(model)
        assertTrue(phone.names().isEmpty())
        val message = checkNotNull(model.notice.value).message
        assertTrue(message, "Descargados: 0 de 2" in message && "• A.txt: Cancelado" in message && "Sin intentar: 1" in message)
        val group = events(AuditAction.EXPORT_SAVE).single()
        assertEquals(listOf("A.txt", "cancelled"), listOf(group.path, group.detail))
        assertEquals(AuditOutcome.FAILURE, group.outcome)

        session.onDownload = { model.viewModelScope.cancel() }
        model.downloadTo(session.entries.first(), target)
        waitUntil { events(AuditAction.EXPORT_SAVE).size == 2 }
        assertEquals(1, events(AuditAction.EXPORT_SAVE).map { it.copy(id = "", time = 0) }.toSet().size)
    }

    @Test fun aMarkedFolderDisablesDownload() {
        render()
        longPress("A.txt")
        assertFalse(checkNotNull(button("Descargar")).config.contains(SemanticsProperties.Disabled))
        click(row("Docs"))
        assertTrue(checkNotNull(button("Descargar")).config.contains(SemanticsProperties.Disabled))
    }

    @Test fun allowExportFalseCannotBeBypassed() {
        val model = render(true, "allow_export")
        longPress("A.txt")
        assertNull("${screenLabels()}", button("Descargar"))
        model.downloadAll(session.entries.take(2))
        waitSummary(model)
        assertNull(model.effect.value)
        assertTrue(session.downloads.isEmpty())
        assertEquals("Tu empresa no permite esta acción", model.toast.value?.text)
        val events = events(AuditAction.EXPORT_SAVE)
        assertEquals(listOf("A.txt", "B.txt"), events.map { it.path })
        assertTrue("$events", events.all { it.outcome == AuditOutcome.BLOCKED && it.detail == "allow_export=false" })
    }

    @Test fun exportPolicyWithdrawnWhileChoosingTheFolderBlocksEveryFile() {
        val model = render()
        val target = phoneFolder()
        model.downloadAll(session.entries.take(2))
        policy("allow_export")
        model.finishDownloadAll(target)
        waitSummary(model)
        assertTrue(session.downloads.isEmpty())
        assertTrue(phone.names().isEmpty())
        assertEquals(List(2) { AuditOutcome.BLOCKED }, events(AuditAction.EXPORT_SAVE).map { it.outcome })
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        app.local.delete(conn.id)
        L.es = previousLanguage
    }
}
