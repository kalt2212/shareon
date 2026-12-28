package app.shareon.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStore

class ManagedDavTest {
    @Test fun managedWebDavAcceptsTheProfileCaWithoutChangingDefaultTrust() {
        TlsHttpFixture(TlsMaterial.Kind.GOOD).use { server ->
            val conn = SmbConnection("fixture", "NAS", "127.0.0.1", "", port = server.port, managed = true, protocol = Protocol.WEBDAVS)
            val policy = ManagedState(listOf(conn), Policy(), emptySet(), emptyList(), true, emptyMap())
            val profile = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("fixture", TlsMaterial.root)
            }
            val credentials = Credentials(profileTrust = policy.profileTrustFor(conn) { profile })
            Remote.open(conn, credentials, KnownHosts.Memory(), 5).use { assertTrue(it.isEncrypted) }
        }
    }
}
