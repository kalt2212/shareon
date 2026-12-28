package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.*
import app.shareon.data.SessionManager
import app.shareon.sync.SyncJob
import app.shareon.ui.AppViewModel
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class AdminPolicyAndroidTest {
    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val conn = SmbConnection("user-policy", "fixture", "unused.invalid", "", username = "fixture", protocol = Protocol.SFTP, port = 22)
    private val validPin = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private fun requirePin(on: Boolean) {
        L.es = true
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(Bundle().apply { putBoolean("require_sftp_host_key", on) })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
    }
    private inner class Peer(override val conn: SmbConnection) : RemoteSession {
        override val protocolInfo = "memory"; override val isConnected = true; override val isEncrypted = true
        var lists = 0; var closed = false
        var reading: (OutputStream, Progress?) -> Long = { out, progress -> out.write(1); progress?.invoke(1, 1); 1 }
        override fun list(path: String): List<RemoteEntry> { lists++; return listOf(stat("a.txt")) }
        override fun stat(path: String) = RemoteEntry("a.txt", "a.txt", false, 1, 1)
        override fun exists(path: String) = true
        override fun download(path: String, out: OutputStream, progress: Progress?) = reading(out, progress)
        override fun upload(path: String, input: InputStream, size: Long, overwrite: Boolean, progress: Progress?): Long = error("Unexpected upload")
        override fun mkdir(path: String): Unit = error("Unexpected mkdir")
        override fun rename(from: String, toName: String): String = error("Unexpected rename")
        override fun delete(entry: RemoteEntry): Unit = error("Unexpected delete")
        override fun close() { closed = true }
    }
    private fun seed(c: SmbConnection = conn): Peer {
        app.local.upsert(c)
        val peer = Peer(c)
        val f = SessionManager::class.java.getDeclaredField("sessions").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val pool = f.get(app.sessions) as MutableMap<String, RemoteSession>
        pool[c.id] = peer; return peer
    }
    private fun assertDenied(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        assertTrue("Operation must be rejected by effective policy", failure is SmbError && failure.kind == ErrorKind.ACCESS_DENIED)
    }

    @Test fun profileTrustUsesRestrictionsEvenWhenAnEditedCopyStillLooksManaged() {
        manage("""[{"id":"corp-dav","protocol":"webdavs","host":"nas.invalid","port":443}]""")
        val original = app.connectionById("corp-dav")!!
        assertNotNull(app.credentialsFor(original).profileTrust)
        for (edit in listOf(original.copy(host = "other.invalid"), original.copy(port = 8443))) {
            app.local.upsert(edit.copy(managed = false))
            val resolved = app.connectionById(original.id)!!
            assertTrue(resolved.managed)
            assertEquals(edit.host, resolved.host)
            assertEquals(edit.port, resolved.port)
            assertNull(app.credentialsFor(resolved).profileTrust)
        }
    }

    @Test fun aManagedMd5PinIsNotReplacedByASavedLocalOverride() {
        L.es = true
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", """[{"id":"md5-managed","protocol":"sftp","host":"managed.invalid","username":"fixture","host_key":"MD5:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff"}]""")
            putBoolean("lock_connections", false); putBoolean("allow_user_connections", true)
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
        // A local override of the same id that would pass the policy on its own (other host, SHA256 pin).
        app.local.upsert(SmbConnection("md5-managed", "override", "other.invalid", "", username = "fixture", protocol = Protocol.SFTP, port = 22, hostKey = validPin))
        val resolved = app.connectionById("md5-managed")!!
        assertEquals("managed.invalid", resolved.host)
        assertTrue(app.connectionRejection(resolved)!!.contains("MD5"))
    }

    // ADR-81: a managed entry rejected by any policy rule stays blocked; a saved local override of its id never replaces it.
    private val corpOverride = SmbConnection("corp-docs", "override", "files.example.test", "docs")
    private fun manage(json: String, extra: Bundle.() -> Unit = {}) {
        L.es = true
        shadowOf(app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager).setApplicationRestrictions(Bundle().apply {
            putString("connections_json", json)
            putBoolean("lock_connections", false); putBoolean("allow_user_connections", true)
            extra()
        })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
    }
    private fun assertRejectedEntryStaysBlocked(managedHost: String, reason: String) {
        val peer = seed(corpOverride)
        val resolved = app.connectionById("corp-docs")!!
        assertEquals(managedHost, resolved.host)
        assertTrue(resolved.managed)
        assertTrue(app.connectionRejection(resolved)!!.contains(reason))
        val vm = AppViewModel(app)
        try {
            val item = vm.connections.value.single { it.conn.id == "corp-docs" }
            assertEquals(managedHost, item.conn.host)
            assertTrue(item.conn.managed)
            assertFalse("A policy-blocked managed entry is not editable", item.editable)
        } finally { vm.viewModelScope.cancel() }
        val job = SyncJob("corp-job", "corp-docs", "", "content://app.shareon.synthetic/tree/project", "fixture", SyncMode.DOWNLOAD, true)
        val failure = runCatching { app.syncJobs.run(app, job) }.exceptionOrNull()
        assertTrue("Sync must report the policy block, got: ${failure?.message}", failure?.message?.contains(reason) == true)
        assertDenied { app.sessions.use(resolved) { it.list("") } }
        assertDenied { app.sessions.use(corpOverride) { it.list("") } }
        assertEquals(0, peer.lists)
    }

    @Test fun aManagedEntryWithAForbiddenProtocolIsNotReplacedByALocalOverride() {
        manage("""[{"id":"corp-docs","protocol":"sftp","host":"sftp.example.test","username":"fixture","host_key":"$validPin"}]""") { putString("allowed_protocols", "smb") }
        assertRejectedEntryStaysBlocked("sftp.example.test", "protocolo")
    }

    @Test fun aManagedSftpEntryWithoutARequiredPinIsNotReplacedByALocalOverride() {
        manage("""[{"id":"corp-docs","protocol":"sftp","host":"sftp.example.test","username":"fixture"}]""") { putBoolean("require_sftp_host_key", true) }
        assertRejectedEntryStaysBlocked("sftp.example.test", "huella SSH")
    }

    @Test fun anUnencryptedManagedEntryIsNotReplacedByALocalOverride() {
        manage("""[{"id":"corp-docs","host":"smb.example.test","share":"docs","encrypt":false}]""") { putBoolean("allow_insecure_connections", false) }
        assertRejectedEntryStaysBlocked("smb.example.test", "sin cifrar")
    }

    @Test fun theSavedOverrideIsKeptAndAppliesAgainWhenThePolicyStopsRejectingTheEntry() {
        val json = """[{"id":"corp-docs","protocol":"sftp","host":"sftp.example.test","username":"fixture","host_key":"$validPin"}]"""
        manage(json) { putString("allowed_protocols", "smb") }
        app.local.upsert(corpOverride)
        assertEquals("sftp.example.test", app.connectionById("corp-docs")!!.host)
        assertEquals(corpOverride, app.local.userConnections.value.single { it.id == "corp-docs" })
        manage(json) { putString("allowed_protocols", "smb, sftp") }
        val resolved = app.connectionById("corp-docs")!!
        assertEquals("files.example.test", resolved.host)
        assertTrue(resolved.managed)
        assertNull(app.connectionRejection(resolved))
        assertEquals(corpOverride, app.local.userConnections.value.single { it.id == "corp-docs" })
    }

    @Test fun newPolicyRejectsAnAlreadyCachedTofuSessionBeforeListing() {
        requirePin(false); val peer = seed()
        app.knownHosts.put("unused.invalid:22", validPin)
        app.sessions.use(conn) { it.list("") }; assertEquals(1, peer.lists)
        requirePin(true)
        assertDenied { app.sessions.use(conn) { it.list("") } }
        assertEquals(1, peer.lists)
    }

    @Test fun explicitValidPinAllowsTheCachedConnection() {
        requirePin(true); val c = conn.copy(hostKey = validPin); val peer = seed(c)
        app.sessions.use(c) { it.list("") }; assertEquals(1, peer.lists)
    }

    @Test fun aHeldUserSessionCannotBeUsedAfterItsProfileIsDeleted() {
        requirePin(false); val peer = seed()
        val held = app.sessions.get(conn)
        app.purgeConnectionData(conn.id)
        val end = System.nanoTime() + 3_000_000_000L
        while (app.cleanupStatus.value.pending > 0 && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertNull(app.connectionById(conn.id))
        assertDenied { held.list("") }; assertEquals(0, peer.lists)
    }

    @Test fun aHeldUserSessionCannotBypassLiveUserConnectionPolicy() {
        requirePin(false); val peer = seed()
        val held = app.sessions.get(conn)
        val rm = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        shadowOf(rm).setApplicationRestrictions(Bundle().apply { putBoolean("allow_user_connections", false) })
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)); shadowOf(Looper.getMainLooper()).idle()
        assertDenied { held.list("") }; assertEquals(0, peer.lists)
    }

    @Test fun policyChangeDuringDownloadStopsBeforeTheNextChunk() {
        requirePin(false); val peer = seed()
        peer.reading = { out, progress -> out.write(1); requirePin(true); progress?.invoke(1, 2); out.write(2); 2 }
        val output = ByteArrayOutputStream()
        assertDenied { app.sessions.use(conn) { it.download("a.txt", output) } }
        assertArrayEquals(byteArrayOf(1), output.toByteArray())
    }

    @Test fun backgroundSyncRejectsMissingPinBeforeOpeningTheLocalTree() {
        requirePin(true); val peer = seed()
        val job = SyncJob("fixture-job", conn.id, "", "content://app.shareon.synthetic/tree/project", "fixture", SyncMode.DOWNLOAD, true)
        val failure = runCatching { app.syncJobs.run(app, job) }.exceptionOrNull()
        assertTrue("Sync must report the SSH policy block", failure?.message?.contains("SSH") == true)
        assertEquals(0, peer.lists)
    }

    @Test fun diagnosticsReportsPolicyBlockBeforeAnyNetworkProbe() {
        requirePin(true)
        val vm = AppViewModel(app)
        try {
            val c = conn.copy(port = 0) // baseline diagnostics stops at port validation; never performs DNS/TCP
            vm.runDiagnostics(c)
            val end = System.nanoTime() + 3_000_000_000L
            while (vm.diag.value[c.id] == null && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertEquals(ErrorKind.ACCESS_DENIED, vm.diag.value[c.id]?.error?.kind)
            assertTrue(vm.diag.value[c.id]?.steps?.single()?.detail?.contains("SSH") == true)
        } finally { vm.viewModelScope.cancel() }
    }
}
