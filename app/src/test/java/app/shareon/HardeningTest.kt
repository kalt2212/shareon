package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.Credentials
import app.shareon.core.L
import app.shareon.core.KnownHosts
import app.shareon.core.RemoteEntry
import app.shareon.core.SmbConnection
import app.shareon.data.OfflineStore
import app.shareon.data.SafeFiles
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.Executor

/** Regression tests for the fixes of the ECC review (REVIEW.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class HardeningTest {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }

    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()

    private fun push(b: Bundle) {
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(b)
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun localFilesNeverEscapeTheirFolder() {
        val base = Files.createTempDirectory("sm").toFile()
        assertEquals(File(base, "docs/a.txt").canonicalPath, SafeFiles.under(base, "docs/a.txt").canonicalPath)
        // ".." is dropped by Paths.normalize, so the result is still inside base.
        assertTrue(SafeFiles.under(base, "../../etc/passwd").canonicalPath.startsWith(base.canonicalPath + File.separator))
        val store = OfflineStore(File(base, "offline"))
        assertTrue(store.fileFor("..", "x.txt").canonicalPath.startsWith(File(base, "offline").canonicalPath + File.separator))
        assertEquals("_", OfflineStore.safe(".."))
        assertEquals("user-1_x", OfflineStore.safe("user-1/x"))
    }

    @Test fun policyIsEnforcedInTheViewModelNotOnlyInTheUi() {
        push(Bundle().apply {
            putString("smb_host", "127.0.0.1"); putString("smb_share", "share1")
            putBoolean("allow_delete", false); putBoolean("allow_rename", false)
            putBoolean("allow_create_folder", false); putBoolean("allow_export", false)
        })
        val vm = AppViewModel(app)
        shadowOf(Looper.getMainLooper()).idle()
        vm.openConnection(vm.connections.value.single().conn)   // sets the current connection
        val e = RemoteEntry("leeme.txt", "docs/leeme.txt", false, 20, 0)
        for (action in listOf<() -> Unit>({ vm.delete(e) }, { vm.rename(e, "x.txt") }, { vm.mkdir("nueva") }, { vm.share(e) })) {
            vm.consumeToast()
            action()
            assertEquals("Tu empresa no permite esta acción", vm.toast.value?.text)
        }
        assertEquals(null, vm.effect.value)                      // nothing handed to other apps
    }

    @Test fun sessionsAreClosedOnTheBackgroundExecutor() {
        fun env(name: String, default: String) = System.getenv("SMB_TEST_$name")?.takeIf { it.isNotEmpty() } ?: default
        val host = env("HOST", "127.0.0.1"); val port = env("PORT", "445").toInt()
        val up = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 1000) } }.isSuccess
        assumeTrue("Samba bench not running", up)
        val tasks = mutableListOf<Runnable>()
        val recording = Executor { tasks += it }
        val conn = SmbConnection(id = "c", name = "b", host = host, share = env("SHARE", "share1"), domain = env("DOMAIN", "AZURE"),
            username = env("USER", "cuentaazure"), port = port)
        val sm = SessionManager({ Credentials(env("PASSWORD", "Clave_Azure_123")) }, KnownHosts.Memory(), recording)
        val s = sm.get(conn)
        assertTrue(s.isConnected)
        sm.close("c")
        assertEquals(1, tasks.size)                  // queued, not run on the caller's thread
        assertTrue(s.isConnected)
        val t = Thread { tasks.single().run() }.apply { start(); join(10_000) }
        assertFalse(t.isAlive)
        assertFalse(s.isConnected)
        assertNotEquals(s, sm.get(conn).also { sm.close("c"); tasks.last().run() })   // a new session after close
    }
}
