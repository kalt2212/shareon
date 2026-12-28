package app.shareon

import android.content.Context
import android.content.RestrictionsManager
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import app.shareon.core.KnownHosts
import app.shareon.core.L
import app.shareon.core.RemoteEntry
import app.shareon.core.SmbConnection
import app.shareon.core.SyncMode
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditOutcome
import app.shareon.data.Auditor
import app.shareon.data.ManagedConfigSource
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowRestrictionsManager
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.Executor

@Implements(RestrictionsManager::class)
class FailingManagedRestrictionsShadow : ShadowRestrictionsManager() {
    var failRead = false

    @Implementation
    override fun getApplicationRestrictions(): Bundle? {
        if (failRead) throw SecurityException("synthetic restrictions read failure")
        return super.getApplicationRestrictions()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class, shadows = [FailingManagedRestrictionsShadow::class])
class ManagedPolicyReadFailureTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val restrictions: FailingManagedRestrictionsShadow
        get() = Shadow.extract(app.getSystemService(Context.RESTRICTIONS_SERVICE))
    private val entry = RemoteEntry("fixture-report.pdf", "fixture-folder/fixture-report.pdf", false, 1, 0)
    private val target = Uri.parse("content://fixture.provider/document/fixture-target")

    private fun applyRestrictions(bundle: Bundle?) {
        restrictions.setApplicationRestrictions(bundle)
        app.config.reload()
    }

    private fun denyExport(auditEnabled: Boolean = false) {
        applyRestrictions(Bundle().apply {
            putBoolean("allow_export", false)
            if (auditEnabled) {
                putString("audit_endpoint", "https://siem.invalid/events")
                putString("user_name", "fixture-user")
                putBoolean("audit_include_paths", true)
            }
        })
    }

    private fun failReadingRestrictions() {
        restrictions.failRead = true
        app.config.reload()
    }

    @Test fun failedReadRetainsPolicyAndAuditUntilAnEmptyBundleIsRead() {
        denyExport(auditEnabled = true)
        val valid = app.config.state.value
        val generation = app.config.auditSnapshot().generation

        failReadingRestrictions()
        app.config.reload()

        assertSame(valid, app.config.state.value)
        assertFalse(app.config.state.value.policy.allowExport)
        assertNotNull(app.config.state.value.policy.audit)
        assertEquals(generation, app.config.auditSnapshot().generation)

        restrictions.failRead = false
        applyRestrictions(Bundle.EMPTY)

        assertTrue(app.config.state.value.policy.allowExport)
        assertFalse(app.config.state.value.isManaged)
        assertNull(app.config.state.value.policy.audit)
        assertEquals(generation + 1, app.config.auditSnapshot().generation)
    }

    @Test fun failedReadRetainsExistingAppLockPolicy() {
        applyRestrictions(Bundle().apply { putBoolean("require_app_lock", true) })
        failReadingRestrictions()

        assertTrue(app.config.state.value.policy.requireAppLock)
        assertTrue(AppViewModel(app).locked.value)
    }

    @Test fun failedReadRetainsPermissivePolicyAndSiemUntilAValidDenial() {
        applyRestrictions(Bundle().apply {
            putBoolean("allow_export", true)
            putString("audit_endpoint", "https://siem.invalid/events")
            putString("user_name", "fixture-user")
        })
        val valid = app.config.state.value
        val validAudit = checkNotNull(valid.policy.audit)
        val generation = app.config.auditSnapshot().generation
        val auditor = Auditor(app, Executor { it.run() })
        ReflectionHelpers.setField(app, "auditor", auditor)
        val beforeRevocation = AppViewModel(app)
        val afterRevocation = AppViewModel(app)
        val preview = File(app.cacheDir, entry.name)

        failReadingRestrictions()

        assertSame(valid, app.config.state.value)
        assertTrue(app.config.state.value.policy.allowExport)
        assertEquals(validAudit, app.config.state.value.policy.audit)
        assertEquals(generation, app.config.auditSnapshot().generation)
        beforeRevocation.requestExternalOpen(preview, entry.name)
        assertEquals(AppViewModel.Effect.OpenExternal(preview, entry.name), beforeRevocation.effect.value)

        restrictions.failRead = false
        denyExport(auditEnabled = true)
        afterRevocation.requestExternalOpen(preview, entry.name)

        assertFalse(app.config.state.value.policy.allowExport)
        assertNull(afterRevocation.effect.value)
        val attempts = auditor.log.peek(20).filter { it.action == AuditAction.EXPORT_OPEN_WITH }
        assertEquals(listOf(AuditOutcome.SUCCESS, AuditOutcome.BLOCKED), attempts.map { it.outcome })
        assertEquals(validAudit.identity, attempts.first().identity)
        assertEquals("allow_export=false", attempts.last().detail)
    }

    @Test fun successfulNullReadAppliesNormalDefaults() {
        denyExport()

        applyRestrictions(null)

        assertTrue(app.config.state.value.policy.allowExport)
        assertFalse(app.config.state.value.isManaged)
    }

    @Test fun exportIsProtectedUntilTheFirstSuccessfulRead() {
        restrictions.failRead = true
        val source = ManagedConfigSource(app)

        assertFalse(source.state.value.policy.allowExport)

        restrictions.failRead = false
        source.reload()
        assertTrue(source.state.value.policy.allowExport)
    }

    @Test fun blockedExportsAndSyncRecordNoDocumentIdentifiersUsingThePreviousSiemSettings() {
        denyExport(auditEnabled = true)
        val auditor = Auditor(app, Executor { it.run() })
        ReflectionHelpers.setField(app, "auditor", auditor)
        val sessions = SessionManager({ error("A blocked export must not open a session") }, KnownHosts.Memory())
        ReflectionHelpers.setField(app, "sessions", sessions)
        val connection = SmbConnection("fixture", "Fixture connection", "files.invalid", "share", readOnly = true)
        app.local.upsert(connection)
        try {
            WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        val tree = DocumentsContract.buildTreeDocumentUri("fixture.provider", "fixture-root")
        val job = app.syncJobs.add(connection.id, entry.path, tree, entry.name, SyncMode.DOWNLOAD, false)
        val upload = app.syncJobs.add(connection.id, entry.path, tree, entry.name, SyncMode.UPLOAD, false)
        val preview = File(app.cacheDir, entry.name)
        val vm = AppViewModel(app)

        failReadingRestrictions()
        vm.share(entry)
        vm.downloadTo(entry, target)
        vm.requestExternalOpen(preview, entry.name)
        vm.shareLocal(preview, entry.name)
        val sync = assertThrows(IllegalStateException::class.java) {
            app.syncJobs.run(app, job)
        }
        val syncUpload = assertThrows(IllegalStateException::class.java) {
            app.syncJobs.run(app, upload)
        }

        assertNull(vm.effect.value)
        assertEquals(if (L.es) "Tu empresa no permite sacar archivos de la app"
            else "Your organization doesn't allow taking files out of the app", sync.message)
        assertEquals(if (L.es) "Tu empresa no permite subir archivos"
            else "Your organization doesn't allow uploading files", syncUpload.message)
        assertTrue(app.syncJobs.jobs.value.all { it.lastRun == 0L })
        val blocked = auditor.log.peek(20).filter { it.outcome == AuditOutcome.BLOCKED }
        assertEquals(listOf(AuditAction.EXPORT_SHARE, AuditAction.EXPORT_SAVE, AuditAction.EXPORT_OPEN_WITH,
            AuditAction.EXPORT_SHARE, AuditAction.SYNC, AuditAction.SYNC), blocked.map { it.action })
        assertEquals("mode=download; ${sync.message}", blocked[4].detail)
        assertEquals("mode=upload; ${syncUpload.message}", blocked[5].detail)
        for (event in blocked) {
            assertEquals("fixture-user", event.identity.user)
            assertEquals("", event.path)
            assertEquals("", event.target)
            for (identifier in listOf(entry.name, entry.path, target.toString(), tree.toString(), "fixture.provider")) {
                assertFalse(event.toString().contains(identifier))
            }
        }

        restrictions.failRead = false
        app.config.reload()
        vm.share(entry)
        val recovered = auditor.log.peek(20).last()
        assertEquals(AuditOutcome.BLOCKED, recovered.outcome)
        assertEquals(entry.path, recovered.path)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun failedResumeKeepsTheWindowSecureAndBlocksQueuedExternalEffectsUntilRecovery() {
        denyExport(auditEnabled = true)
        val auditor = Auditor(app, Executor { it.run() })
        ReflectionHelpers.setField(app, "auditor", auditor)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            Robolectric.buildActivity(MainActivity::class.java).create().start().resume().use { controller ->
                val activity = controller.get()
                fun secure() = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                assertTrue(secure())

                controller.pause()
                restrictions.failRead = true
                controller.resume()
                assertFalse(app.config.state.value.policy.allowExport)
                assertTrue(secure())

                val file = File(app.cacheDir, entry.name)
                for (effect in listOf(
                    AppViewModel.Effect.OpenExternal(file, entry.name),
                    AppViewModel.Effect.Share(file, entry.name),
                )) {
                    ReflectionHelpers.callInstanceMethod<Unit>(
                        activity, "handle", ReflectionHelpers.ClassParameter.from(AppViewModel.Effect::class.java, effect),
                    )
                }
                assertNull(shadowOf(activity).nextStartedActivity)
                val events = auditor.log.peek(20).filter { it.outcome == AuditOutcome.BLOCKED }
                assertEquals(listOf(AuditAction.EXPORT_OPEN_WITH, AuditAction.EXPORT_SHARE), events.map { it.action })
                assertTrue(events.all { it.path.isEmpty() && it.target.isEmpty() && !it.toString().contains(entry.name) })

                restrictions.failRead = false
                applyRestrictions(Bundle.EMPTY)
                assertTrue(app.config.state.value.policy.allowExport)
                assertFalse(secure())
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

}
