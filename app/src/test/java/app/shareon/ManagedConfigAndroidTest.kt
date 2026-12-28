package app.shareon

import android.content.Context
import android.content.Intent
import android.content.RestrictionEntry
import android.content.RestrictionsManager
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.*
import app.shareon.data.SessionManager
import app.shareon.ui.AppViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class ManagedConfigAndroidTest {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }

    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val rm get() = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager

    private fun push(b: Bundle) {
        shadowOf(rm).setApplicationRestrictions(b)
        app.sendBroadcast(Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun trustStoreBroadcastForcesNewProfileSessionOnNextOperation() {
        val tls = ProfileDavFixture()
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            repeat(3) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(207)
                    .setBody("""<d:multistatus xmlns:d="DAV:"/>"""))
            }
            val c = SmbConnection("corp", "fixture", "127.0.0.1", "", port = server.port,
                protocol = Protocol.WEBDAVS, managed = true)
            val state = ManagedState(listOf(c), Policy(), emptySet(), emptyList(), true, emptyMap())
            var opens = 0
            val manager = SessionManager(
                credentialsFor = { opens++; Credentials(profileTrust = tls.trust(state, it)) },
                knownHosts = KnownHosts.Memory(), closer = java.util.concurrent.Executor { it.run() },
                allowsProfileCa = { state.allowsProfileCa(it) },
            )
            org.robolectric.util.ReflectionHelpers.setField(app, "sessions", manager)
            try {
                val delivered = manager.get(c)
                manager.get(c)
                assertEquals(1, opens)
                app.sendBroadcast(Intent(android.security.KeyChain.ACTION_TRUST_STORE_CHANGED))
                shadowOf(Looper.getMainLooper()).idle()
                manager.use(c) { it.list("") }
                assertEquals(2, opens)
                assertEquals(3, server.requestCount)
                val stale = org.junit.Assert.assertThrows(SmbError::class.java) { delivered.list("") }
                assertEquals(ErrorKind.CERTIFICATE, stale.kind)
                assertEquals(3, server.requestCount)
            } finally { manager.closeAll() }
        }
    }

    @Test fun schemaDeclaresEveryContractKeyWithTypesAndDefaults() {
        val entries = rm.getManifestRestrictions(app.packageName).associateBy { it.key }
        val expected = listOf(
            "smb_display_name", "smb_host", "smb_share", "smb_path", "smb_domain", "smb_username", "smb_password",
            "smb_port", "smb_encrypt", "smb_read_only", "connections_json", "lock_connections", "allow_user_connections",
            "allow_upload", "allow_create_folder", "allow_rename", "allow_delete", "allow_export", "require_app_lock",
            "config_version", "support_message", "user_name", "user_email", "device_name", "device_serial",
            "protocol", "host_key", "allowed_protocols", "allow_insecure_connections", "ssh_private_key",
            "oauth_dropbox_app_key", "oauth_onedrive_client_id", "oauth_box_client_id", "oauth_box_client_secret",
            "audit_endpoint", "audit_format", "audit_token", "audit_include_paths", "require_sftp_host_key",
        )
        assertEquals(expected.toSet(), entries.keys)
        assertEquals(RestrictionEntry.TYPE_INTEGER, entries["smb_port"]!!.type)
        assertEquals(445, entries["smb_port"]!!.intValue)
        assertEquals(RestrictionEntry.TYPE_BOOLEAN, entries["smb_encrypt"]!!.type)
        assertTrue(entries["smb_encrypt"]!!.selectedState)
        assertTrue(entries["lock_connections"]!!.selectedState)
        assertFalse(entries["require_app_lock"]!!.selectedState)
        assertEquals(RestrictionEntry.TYPE_BOOLEAN, entries["require_sftp_host_key"]!!.type)
        assertFalse(entries["require_sftp_host_key"]!!.selectedState)
        entries.values.forEach { assertTrue("title for ${it.key}", !it.title.isNullOrBlank()) }
    }

    @Test fun readsRestrictionsAndReloadsLive() {
        assertTrue(app.config.state.value.connections.isEmpty())
        push(Bundle().apply {
            putString("smb_display_name", "Azure %USER_NAME%"); putString("smb_host", "cuenta.file.core.windows.net")
            putString("smb_share", "share1"); putString("smb_domain", "AZURE"); putString("smb_username", "cuenta")
            putInt("smb_port", 445); putBoolean("smb_encrypt", true); putBoolean("allow_export", false)
            putString("user_name", "adri")
        })
        val s = app.config.state.value
        assertEquals("Azure adri", s.connections.single().name)
        assertFalse(s.policy.allowExport)
        assertTrue(s.isManaged)
    }

    @Test fun viewModelAppliesLockAndUserConnectionPolicies() {
        push(Bundle().apply {
            putString("smb_host", "srv"); putString("smb_share", "s")
            putBoolean("lock_connections", true); putBoolean("allow_user_connections", false)
        })
        val vm = AppViewModel(app)
        app.local.upsert(SmbConnection(id = "user-1", name = "mía", host = "h", share = "x"))
        shadowOf(Looper.getMainLooper()).idle()
        val items = vm.connections.value
        assertEquals(listOf("managed-1"), items.map { it.conn.id })      // user connections hidden by policy
        assertTrue(items.single().locked); assertFalse(items.single().deletable)

        push(Bundle().apply {
            putString("smb_host", "srv"); putString("smb_share", "s")
            putBoolean("lock_connections", false); putBoolean("allow_user_connections", true)
        })
        val items2 = vm.connections.value
        assertEquals(listOf("managed-1", "user-1"), items2.map { it.conn.id })
        assertTrue(items2.first().editable)
    }

    @Test fun configVersionChangeForgetsTypedManagedPasswords() {
        val prefs = app.getSharedPreferences("secrets", Context.MODE_PRIVATE)
        push(Bundle().apply { putString("smb_host", "srv"); putString("smb_share", "s"); putString("config_version", "1") })
        AppViewModel(app); shadowOf(Looper.getMainLooper()).idle()
        prefs.edit().putString("managed-1", "iv:ct").commit()          // a password the user typed
        push(Bundle().apply { putString("smb_host", "srv"); putString("smb_share", "s"); putString("config_version", "2") })
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(prefs.contains("managed-1"))
        assertEquals("2", app.local.lastConfigVersion)
    }

    @Test fun statusDeleteRemovesConnection() {
        push(Bundle().apply {
            putString("connections_json", """[{"id":"a","host":"h","share":"s"},{"id":"b","host":"h","share":"t"}]""")
        })
        assertEquals(listOf("a", "b"), app.config.state.value.connections.map { it.id })
        push(Bundle().apply {
            putString("connections_json", """[{"id":"a","host":"h","share":"s"},{"id":"b","status":"delete"}]""")
        })
        assertEquals(listOf("a"), app.config.state.value.connections.map { it.id })
    }

    @Test fun userCanTurnOnAppLockWithoutMdm() {
        val vm = AppViewModel(app)
        assertFalse(vm.lockEnabled.value)
        vm.setAppLock(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.lockEnabled.value)
        vm.onBackgrounded()
        assertTrue(vm.locked.value)
        vm.onUnlocked(); vm.setAppLock(false)
        shadowOf(Looper.getMainLooper()).idle()
        vm.onBackgrounded()
        assertFalse(vm.locked.value)
    }
}
