package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import app.shareon.core.L
import app.shareon.core.SmbConnection
import app.shareon.core.SyncMode
import app.shareon.core.Protocol
import app.shareon.ui.AppViewModel
import app.shareon.ui.Screen
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import app.shareon.data.OfflineStore
import app.shareon.sync.SyncJobs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

/** Exercises app-owned cleanup with real restrictions/prefs/files; deliberately creates no ViewModel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class AdminLifecycleTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val id = "managed-retired"
    private val secretKeys = listOf(id, "$id#key", "$id#oauth")
    private val secrets get() = app.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val rm get() = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000L
        while (!condition() && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
    }
    private fun push(deleted: Boolean) {
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", if (deleted) """[{"id":"$id","status":"delete"}]""" else """[{"id":"$id","host":"unused.invalid","share":"synthetic"}]""")
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
    }
    @Before fun setup() {
        L.es = true
        try { WorkManager.getInstance(app) } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        push(false)
        secrets.edit().apply { secretKeys.forEach { putString(it, "synthetic-placeholder") } }.commit()
        app.local.upsert(SmbConnection(id, "synthetic override", "unused.invalid", "synthetic"))
    }

    @Test fun mdmRemovalPurgesAllSecretsWithoutAnOpenViewModel() {
        push(true)
        // The purge runs off the main thread and removes secrets before the local override: wait for all of it.
        waitFor { app.cleanupStatus.value.pending == 0 && secretKeys.none { secrets.contains(it) } && app.local.userConnections.value.none { it.id == id } }
        secretKeys.forEach { assertFalse("Retired secret must be removed: $it", secrets.contains(it)) }
        assertNull(app.connectionById(id))
        assertTrue(app.local.userConnections.value.none { it.id == id })
        push(true) // repeated deletion is harmless; an ID can then be provisioned afresh
        push(false)
        assertNotNull(app.connectionById(id))
        secretKeys.forEach { assertFalse(secrets.contains(it)) }
    }

    @Test fun mdmRemovalPurgesJobsStateOfflineAndPreviewButNotUnrelatedFiles() {
        val external = File(app.cacheDir, "synthetic-user-document").apply { writeText("KEEP") }
        val offline = app.offline.fileFor(id, "a.txt").apply { parentFile!!.mkdirs(); writeText("OLD") }
        val application = app
        runBlocking { application.awaitPreviewCleanup() }
        val preview = File(File(application.previewDir, OfflineStore.safe(id)), "a.txt").apply { parentFile!!.mkdirs(); writeText("OLD") }
        val jobId = "synthetic-job"
        app.getSharedPreferences("sync_jobs", Context.MODE_PRIVATE).edit().putString("jobs", JSONArray().put(JSONObject().apply {
            put("id", jobId); put("conn", id); put("remote", ""); put("tree", "content://app.shareon.synthetic/tree/project")
            put("local", "synthetic project"); put("mode", "DOWNLOAD"); put("periodic", false)
        }).toString()).commit()
        val states = app.getSharedPreferences("sync_state", Context.MODE_PRIVATE)
        states.edit().putString(jobId, "{}").commit()
        ShareonApp::class.java.getDeclaredField("syncJobs").apply { isAccessible = true }.set(app, SyncJobs(app))
        assertEquals(1, app.syncJobs.jobs.value.size)
        assertEquals("OLD", preview.readText())
        push(true)
        waitFor { app.syncJobs.jobs.value.isEmpty() && !offline.exists() && !preview.exists() }
        assertTrue(app.syncJobs.jobs.value.isEmpty()); assertFalse(states.contains(jobId))
        assertFalse(offline.exists()); assertFalse(preview.exists())
        assertEquals("KEEP", external.readText())
    }

    @Test fun aRetiredConnectionCannotAcquireANewSyncJobFromAStalePickerResult() {
        push(true)
        waitFor { secretKeys.none { secrets.contains(it) } && app.cleanupStatus.value.pending == 0 }
        val failure = runCatching {
            app.syncJobs.add(id, "", Uri.parse("content://app.shareon.synthetic/tree/project"), "fixture", SyncMode.DOWNLOAD, false)
        }.exceptionOrNull()
        assertNotNull("A retired connection must not register another job", failure)
        assertTrue(app.syncJobs.jobs.value.isEmpty())
    }

    @Test fun staleTokenStoreCannotEraseCredentialsOfAReprovisionedId() {
        val stale = app.cloud.store(id)
        push(true); waitFor { app.cleanupStatus.value.pending == 0 && secretKeys.none { secrets.contains(it) } }
        push(false)
        secrets.edit().putString("$id#oauth", "synthetic-new-ciphertext").commit()
        runCatching { stale.put(null) }
        assertTrue("Old authorization/refresh must not alter new credentials", secrets.contains("$id#oauth"))
    }

    @Test fun aLateGoogleCallbackAfterRetirementCannotWriteCredentials() {
        val vm = AppViewModel(app)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        val connection = app.connectionById(id)!!.copy(protocol = Protocol.GDRIVE)
        val attempt = vm.prepareGoogleSignIn(connection) {} // Synthetic OS boundary; no Google account.
        vm.viewModelScope.cancel() // No follow-up account lookup/network can run, even on the old implementation.
        push(true); waitFor { app.cleanupStatus.value.pending == 0 && secretKeys.none { secrets.contains(it) } }
        val result = runCatching { vm.onGoogleAuthorized(attempt, "synthetic-token", null) }
        assertTrue("Retired callback must be ignored before accessing Keystore", result.isSuccess)
        assertFalse(secrets.contains("$id#oauth"))
    }

    @Test fun simultaneousLocalDeletesCannotResurrectEitherOverride() {
        repeat(100) {
            app.local.upsert(SmbConnection("race-a", "fixture", "unused.invalid", ""))
            app.local.upsert(SmbConnection("race-b", "fixture", "unused.invalid", ""))
            val start = java.util.concurrent.CountDownLatch(1)
            val a = Thread { start.await(); app.local.delete("race-a") }.apply { start() }
            val b = Thread { start.await(); app.local.delete("race-b") }.apply { start() }
            start.countDown(); a.join(3000); b.join(3000)
            assertFalse(a.isAlive); assertFalse(b.isAlive)
            assertTrue("Concurrent deletion resurrected an override", app.local.userConnections.value.none { it.id in setOf("race-a", "race-b") })
        }
    }

    @Test fun aStaleEditorCannotSaveARetiredProfileAfterCleanupCompletes() {
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", """[{"id":"$id","host":"unused.invalid","share":"synthetic"}]""")
            putBoolean("lock_connections", false)
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
        val vm = AppViewModel(app)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val original = app.connectionById(id)!!
            vm.push(Screen.Editor(id))
            val editor = vm.stack.value.last() as Screen.Editor
            push(true)
            waitFor { app.cleanupStatus.value.pending == 0 && app.local.userConnections.value.none { it.id == id } }
            vm.saveConnection(id, original, "", null, editor.credentialEpoch)
            assertTrue("Retired editor recreated an override", app.local.userConnections.value.none { it.id == id })
            secretKeys.forEach { assertFalse(secrets.contains(it)) }
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun aCurrentUnlockedEditorCanStillSaveWithoutCredentialChanges() {
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", """[{"id":"$id","host":"unused.invalid","share":"synthetic"}]""")
            putBoolean("lock_connections", false)
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
        val vm = AppViewModel(app)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val c = app.connectionById(id)!!.copy(name = "CURRENT")
            vm.push(Screen.Editor(id))
            val epoch = (vm.stack.value.last() as Screen.Editor).credentialEpoch
            vm.saveConnection(id, c, "", null, epoch)
            assertEquals("CURRENT", app.local.userConnections.value.single { it.id == id }.name)
            assertFalse(vm.stack.value.last() is Screen.Editor)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun explicitSignOutDoesNotInvalidateTheCurrentExistingEditor() {
        app.local.delete(id)
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", """[{"id":"$id","protocol":"dropbox"}]""")
            putBoolean("lock_connections", false)
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
        val vm = AppViewModel(app)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val c = app.connectionById(id)!!.copy(name = "AFTER SIGNOUT")
            vm.push(Screen.Editor(id)); vm.signOut(c)
            val epoch = (vm.stack.value.last() as Screen.Editor).credentialEpoch
            vm.saveConnection(id, c, "", null, epoch)
            assertEquals("AFTER SIGNOUT", app.local.userConnections.value.firstOrNull { it.id == id }?.name)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun explicitSignOutDoesNotInvalidateTheCurrentNewDraft() {
        val vm = AppViewModel(app)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            vm.push(Screen.Editor(null))
            val c = SmbConnection((vm.stack.value.last() as Screen.Editor).draftId!!, "DRAFT", "", "", protocol = Protocol.DROPBOX)
            vm.signOut(c)
            val epoch = (vm.stack.value.last() as Screen.Editor).credentialEpoch
            vm.saveConnection(null, c, "", null, epoch)
            assertEquals("DRAFT", app.local.userConnections.value.firstOrNull { it.id == c.id }?.name)
        } finally { vm.viewModelScope.cancel() }
    }
}
