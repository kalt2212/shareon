package app.shareon.core

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator

/** No socket is opened: replace only the external SSH peer while exercising production auth decisions. */
class SftpAuthenticationTest {
    private class Peer : SSHClient() {
        val methods = mutableListOf<String>()
        var rejectKey = false; var badKey = false
        var sentPassword: String? = null
        override fun isConnected() = true
        override fun loadKeys(privateKey: String, publicKey: String?, finder: PasswordFinder?): KeyProvider {
            if (badKey) throw IOException("synthetic invalid key")
            return super.loadKeys(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair())
        }
        override fun authPublickey(username: String, vararg keys: KeyProvider) {
            methods += "publickey"
            if (rejectKey) throw UserAuthException("synthetic key rejection")
        }
        override fun authPassword(username: String, password: String) { methods += "password"; sentPassword = password }
    }

    @Test fun rejectedKeyNeverSendsItsLocalPassphraseAsAnAccountPassword() {
        val peer = Peer().apply { rejectKey = true }
        val failure = runCatching { SftpSession.authenticate(peer, "fixture", "fixture-local-phrase", "fixture-key") }.exceptionOrNull()
        assertTrue("Key rejection must propagate", failure is UserAuthException)
        assertEquals(listOf("publickey"), peer.methods); assertNull(peer.sentPassword)
    }

    @Test fun passwordOnlyAuthenticationStillUsesTheAccountPassword() {
        val peer = Peer()
        SftpSession.authenticate(peer, "fixture", "fixture-account-password", null)
        assertEquals(listOf("password"), peer.methods); assertEquals("fixture-account-password", peer.sentPassword)
    }

    @Test fun successfulKeyAuthenticationNeverUsesPasswordAuthentication() {
        val peer = Peer()
        SftpSession.authenticate(peer, "fixture", "fixture-local-phrase", "fixture-key")
        assertEquals(listOf("publickey"), peer.methods); assertNull(peer.sentPassword)
    }

    @Test fun invalidKeyFailsBeforeRemoteAuthentication() {
        val peer = Peer().apply { badKey = true }
        val failure = runCatching { SftpSession.authenticate(peer, "fixture", "fixture-local-phrase", "fixture-key") }.exceptionOrNull()
        assertTrue(failure is SmbError); assertEquals(ErrorKind.BAD_KEY, (failure as SmbError).kind)
        assertTrue(peer.methods.isEmpty()); assertNull(peer.sentPassword)
    }
}
