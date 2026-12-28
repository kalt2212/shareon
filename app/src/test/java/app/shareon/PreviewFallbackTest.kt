package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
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
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.L
import app.shareon.ui.AppViewModel
import app.shareon.ui.PreviewScreen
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.IOException
import java.time.Duration

/** Makes PdfRenderer fail like a damaged or password-protected PDF does on a device (Robolectric opens any bytes). */
@Implements(PdfRenderer::class)
class UnreadablePdfShadow {
    @Implementation
    protected fun __constructor__(fd: ParcelFileDescriptor) {
        lastFd = fd
        throw IOException("file not in PDF format or corrupted")
    }

    companion object {
        @JvmStatic var lastFd: ParcelFileDescriptor? = null
    }
}

/**
 * ADR-38: an image or PDF that cannot be read shows NoPreview with the real export policy and «Abrir con…»,
 * not an endless spinner nor a false "your organization" message.
 * NATIVE graphics only here: in LEGACY, BitmapFactory returns a fake bitmap for garbage bytes (false green).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class PreviewFallbackTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private var controller: ActivityController<ComponentActivity>? = null
    private var vm: AppViewModel? = null
    private lateinit var content: ComposeView
    private val frames = BroadcastFrameClock()
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + frames)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frameNanos = 0L
    private val previousLanguage = L.es

    private val exportText = "No hay vista previa para este tipo de archivo. Ábrelo con otra app."
    private val companyText = "tu empresa no permite abrirlo en otras apps"
    private val openWith = "Abrir con…"

    // ---- set-up ------------------------------------------------------------------------------

    private fun garbage(name: String) = File(app.cacheDir, name).apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) }

    private fun render(f: File, allowExport: Boolean): AppViewModel {
        L.es = true
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager)
            .setApplicationRestrictions(Bundle().apply { putBoolean("allow_export", allowExport) })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
        val model = AppViewModel(app).also { vm = it }
        assertEquals(allowExport, model.policy.allowExport)

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { controller = it }.get()
        content = ComposeView(activity)
        content.setParentCompositionContext(recomposer)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        activity.setContentView(content)
        content.setContent { MaterialTheme { PreviewScreen(model, Screen.Preview(null, f.name, f)) } }
        settle()
        return model
    }

    private fun settle() {
        repeat(5) {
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

    /** Decoding runs on Dispatchers.IO: poll with a deadline, never a fixed number of frames. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            settle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("$what not shown within 10 s; spinner=${spinners()} texts=${allTexts()}")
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
    private fun nodes() = flatten(checkNotNull(owner(content)).rootSemanticsNode)
    private fun texts(n: SemanticsNode) = if (n.config.contains(SemanticsProperties.Text)) n.config[SemanticsProperties.Text].map { it.text } else emptyList()
    private fun allTexts() = nodes().flatMap(::texts)
    private fun spinners() = nodes().count { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
    private fun openWithButton() = nodes().singleOrNull { openWith in texts(it) && it.config.contains(SemanticsActions.OnClick) }
    private fun shows(text: String) = allTexts().any { text in it }

    // ---- unreadable image ----------------------------------------------------------------------

    @Test fun imagenRota_exportSi_muestraAbrirCon_sinRueda() {
        render(garbage("roto.png"), allowExport = true)
        waitFor("NoPreview") { shows(exportText) }
        assertEquals(0, spinners())
        assertTrue("texts=${allTexts()}", openWithButton() != null)
    }

    @Test fun imagenRota_pulsarAbrirCon_emiteOpenExternal() {
        val f = garbage("roto.png")
        val vm = render(f, allowExport = true)
        waitFor("Abrir con…") { openWithButton() != null }
        assertNull(vm.effect.value)
        assertTrue(checkNotNull(openWithButton()!!.config[SemanticsActions.OnClick].action).invoke())
        assertEquals(AppViewModel.Effect.OpenExternal(f, "roto.png"), vm.effect.value)
    }

    @Test fun imagenRota_exportNo_textoEmpresa_sinBoton() {
        render(garbage("roto.png"), allowExport = false)
        waitFor("company NoPreview") { shows(companyText) }
        assertEquals(0, spinners())
        assertNull(openWithButton())
    }

    // ---- unreadable PDF ------------------------------------------------------------------------

    @Config(shadows = [UnreadablePdfShadow::class])
    @Test fun pdfRoto_exportSi_noCulpaEmpresa() {
        render(garbage("roto.pdf"), allowExport = true)
        waitFor("NoPreview") { shows("Ábrelo con otra app") }
        assertFalse("texts=${allTexts()}", shows(companyText))
        assertTrue("texts=${allTexts()}", openWithButton() != null)
    }

    @Config(shadows = [UnreadablePdfShadow::class])
    @Test fun pdfRoto_exportNo_textoEmpresa_sinBoton() {
        render(garbage("roto.pdf"), allowExport = false)
        waitFor("company NoPreview") { shows(companyText) }
        assertNull(openWithButton())
    }

    @Config(shadows = [UnreadablePdfShadow::class])
    @Test fun pdfRoto_cierraDescriptor() {
        render(garbage("roto.pdf"), allowExport = true)
        waitFor("NoPreview") { shows("Ábrelo con otra app") }
        val fd = checkNotNull(UnreadablePdfShadow.lastFd) { "shadow never received a descriptor" }
        assertFalse("descriptor still open", fd.fileDescriptor.valid())
    }

    // ---- guard: a valid image still shows ------------------------------------------------------

    @Test fun imagenValida_seMuestra() {
        val f = File(app.cacheDir, "ok.png")
        val bmp = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        render(f, allowExport = true)
        waitFor("image") { nodes().any { n -> n.config.contains(SemanticsProperties.ContentDescription) && "ok.png" in n.config[SemanticsProperties.ContentDescription] } }
        assertEquals(0, spinners())
        assertFalse(shows("No hay vista previa"))
    }

    @After fun cleanup() {
        if (::content.isInitialized) content.disposeComposition()
        recomposer.cancel(); scope.cancel(); vm?.viewModelScope?.cancel()
        controller?.pause()?.stop()?.destroy()
        L.es = previousLanguage
        UnreadablePdfShadow.lastFd = null
    }
}
