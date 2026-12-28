package app.shareon.core

import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Real TLS on ephemeral IPv4 loopback only. This is JVM proof, not Android/EMM trust-store validation. */
class TlsValidationTest {
    companion object {
        @JvmStatic @BeforeClass fun syntheticTrustOnly() = TlsMaterial.install()
        @JvmStatic @AfterClass fun restoreJvmTlsState() = TlsMaterial.restore()
    }
    private fun conn(protocol: Protocol, port: Int, host: String = "127.0.0.1") =
        SmbConnection(id = "synthetic-tls", name = "Synthetic TLS", host = host, share = "", port = port, protocol = protocol)

    private fun certificateFailure(result: Result<*>, kind: TlsMaterial.Kind) {
        val failure = result.exceptionOrNull()
        assertTrue("Expected certificate rejection, got ${failure?.javaClass?.simpleName ?: "success"}", failure is SmbError)
        assertEquals(ErrorKind.CERTIFICATE, (failure as SmbError).kind)
        val causes = generateSequence<Throwable>(failure) { it.cause?.takeIf { c -> c !== it } }.take(20).toList()
        assertTrue(causes.any { it is SSLHandshakeException || it is SSLPeerUnverifiedException })
        when (kind) {
            TlsMaterial.Kind.UNTRUSTED -> assertTrue("Must reach PKIX trust validation", causes.any { it is CertPathBuilderException || it is CertPathValidatorException })
            TlsMaterial.Kind.EXPIRED -> assertTrue("Must reject leaf expiry under a currently valid CA", causes.any { it is CertificateExpiredException })
            TlsMaterial.Kind.WRONG_NAME -> assertTrue("Must reject certificate identity", causes.any {
                it is SSLPeerUnverifiedException || it.message.orEmpty().contains("subject alternative", true) || it.message.orEmpty().contains("name matching", true) || it.message.orEmpty().contains("hostname", true)
            })
            else -> fail("Invalid negative fixture kind")
        }
    }

    private fun control(kind: TlsMaterial.Kind) {
        FtpsFixture(kind).use { server ->
            val result = runCatching { FtpSession.open(conn(Protocol.FTPS, server.port), null, 3).use { assertTrue(it.isEncrypted) } }
            TlsMaterial.observe("ftps-control-${kind.name}", "attempts=${server.controlAttempts.get()};completed=${server.controlCompleted.get()};verbs=${server.commands};result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"}")
            assertTrue("Must attempt a TLS handshake", server.controlAttempts.get() > 0)
            if (kind == TlsMaterial.Kind.GOOD) { result.getOrThrow(); assertEquals(1, server.controlCompleted.get()); assertTrue(server.commands.contains("PROT P")) }
            else { certificateFailure(result, kind); assertFalse("Credentials cannot precede server validation", server.commands.contains("USER")) }
        }
    }
    private fun data(kind: TlsMaterial.Kind, host: String = "127.0.0.1") {
        val controlKind = if (kind == TlsMaterial.Kind.DNS_ONLY) kind else TlsMaterial.Kind.GOOD
        FtpsFixture(controlKind, kind).use { server ->
            val out = ByteArrayOutputStream()
            FtpSession.open(conn(Protocol.FTPS, server.port, host), null, 3).use { session ->
                val result = runCatching { session.download("fixture.txt", out) }
                TlsMaterial.observe("ftps-data-${kind.name}", "control=${server.controlCompleted.get()};dataAttempts=${server.dataAttempts.get()};dataCompleted=${server.dataCompleted.get()};deliveredBytes=${out.size()};verbs=${server.commands};result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"}")
                assertEquals(1, server.controlCompleted.get())
                assertTrue(server.commands.contains("PROT P"))
                assertTrue("Must attempt DATA TLS", server.dataAttempts.get() > 0)
                if (kind == TlsMaterial.Kind.GOOD || kind == TlsMaterial.Kind.DNS_ONLY) {
                    assertEquals(server.payload.size.toLong(), result.getOrThrow())
                    assertArrayEquals(server.payload, out.toByteArray())
                    assertEquals(1, server.dataCompleted.get())
                } else { certificateFailure(result, kind); assertEquals("Unvalidated data must not reach caller", 0, out.size()); assertFalse("Failed TLS data session must be disconnected", session.isConnected) }
            }
        }
    }
    private fun dav(kind: TlsMaterial.Kind) {
        TlsHttpFixture(kind).use { server ->
            val result = runCatching { WebDavSession.open(conn(Protocol.WEBDAVS, server.port), null, 3).use { s ->
                assertTrue(s.isEncrypted); assertEquals("fixture.txt", s.list("").single().name)
            } }
            TlsMaterial.observe("webdav-${kind.name}", "attempts=${server.attempts.get()};completed=${server.completed.get()};requests=${server.requests.get()};result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"}")
            assertTrue("Must attempt HTTPS handshake", server.attempts.get() > 0)
            if (kind == TlsMaterial.Kind.GOOD) { result.getOrThrow(); assertTrue(server.completed.get() > 0); assertEquals(2, server.requests.get()) }
            else { certificateFailure(result, kind); assertEquals(0, server.requests.get()) }
        }
    }

    @Test fun managedFtpsUsesProfileRootOnControlAndDataOnlyForOriginalEndpoint() {
        // The JVM trusts root, but this server presents a chain issued by otherRoot.
        FtpsFixture(TlsMaterial.Kind.UNTRUSTED).use { server ->
            val c = conn(Protocol.FTPS, server.port).copy(managed = true)
            val state = ManagedState(listOf(c), Policy(), emptySet(), emptyList(), true, emptyMap())
            val trust = state.profileTrustFor(c) {
                java.security.KeyStore.getInstance("PKCS12").apply {
                    load(null, null)
                    setCertificateEntry("profile", TlsMaterial.otherRoot)
                }
            }
            val out = ByteArrayOutputStream()
            Remote.open(c, Credentials(profileTrust = trust), KnownHosts.Memory(), 5).use { session ->
                session.download("fixture.txt", out)
            }
            assertArrayEquals(server.payload, out.toByteArray())
            assertEquals(1, server.controlCompleted.get())
            assertEquals(1, server.dataCompleted.get())
        }
    }

    @Test fun managedFtpsFailsClosedIfProfileStoreCannotBeReadOnControlOrData() {
        for (failControl in listOf(true, false)) {
            FtpsFixture(TlsMaterial.Kind.UNTRUSTED).use { server ->
                val c = conn(Protocol.FTPS, server.port).copy(managed = true)
                var unreadable = failControl
                val trust = ProfileTrust(c) {
                    check(!unreadable) { "private-marker" }
                    java.security.KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        setCertificateEntry("profile", TlsMaterial.otherRoot)
                    }
                }
                val error = assertThrows(SmbError::class.java) {
                    Remote.open(c, Credentials(profileTrust = trust), KnownHosts.Memory(), 5).use { session ->
                        unreadable = true
                        session.upload("fixture.txt", server.payload.inputStream(), server.payload.size.toLong(), true)
                    }
                }
                assertEquals(ErrorKind.CERTIFICATE, error.kind)
                assertFalse(error.toString().contains("private-marker"))
                assertEquals(!failControl, "USER" in server.commands)
                assertEquals(0, server.dataCompleted.get())
                assertEquals(0, server.received.get())
            }
        }
    }

    @Test fun managedFtpsRejectsRemovedCaBeforeSendingData() = removedDataCa("TLSv1.2")
    @Test fun managedFtpsRejectsRemovedCaWithTls13() = removedDataCa("TLSv1.3")

    private fun removedDataCa(version: String) {
        FtpsFixture(TlsMaterial.Kind.UNTRUSTED, dataTlsVersion = version).use { server ->
            val c = conn(Protocol.FTPS, server.port).copy(managed = true)
            val state = ManagedState(listOf(c), Policy(), emptySet(), emptyList(), true, emptyMap())
            var removed = false
            val trust = state.profileTrustFor(c) {
                java.security.KeyStore.getInstance("PKCS12").apply {
                    load(null, null)
                    setCertificateEntry("profile", if (removed) TlsMaterial.root else TlsMaterial.otherRoot)
                }
            }
            Remote.open(c, Credentials(profileTrust = trust), KnownHosts.Memory(), 5).use { session ->
                // Two positive transfers on the same passive port and context, with resumption enabled.
                repeat(2) { session.upload("fixture.txt", server.payload.inputStream(), server.payload.size.toLong(), true) }
                val accepted = 2 * server.payload.size
                assertEquals(accepted, server.received.get())
                removed = true
                val result = runCatching {
                    session.upload("fixture.txt", server.payload.inputStream(), server.payload.size.toLong(), true)
                }
                assertTrue(server.thirdDataClosed.await(6, java.util.concurrent.TimeUnit.SECONDS))
                val error = result.exceptionOrNull() as? SmbError
                println("FTPS $version result=${error?.kind} attempts=${server.dataAttempts.get()} completed=${server.dataCompleted.get()} " +
                    "tls12SessionIds=${server.dataSessions.size} extraBytes=${server.received.get() - accepted}")
                assertEquals(ErrorKind.CERTIFICATE, error?.kind)
                assertEquals(1, server.controlCompleted.get())
                assertEquals(3, server.dataAttempts.get())
                assertEquals(2, server.dataCompleted.get())
                if (version == "TLSv1.2") assertEquals(2, server.dataSessions.size)
                assertEquals(accepted, server.received.get())
            }
        }
    }

    @Test fun ftpsControlAcceptsTrustedCertificateAndCorrectName() = control(TlsMaterial.Kind.GOOD)
    @Test fun ftpsControlRejectsUntrustedCertificate() = control(TlsMaterial.Kind.UNTRUSTED)
    @Test fun ftpsControlRejectsWrongCertificateName() = control(TlsMaterial.Kind.WRONG_NAME)
    @Test fun ftpsControlRejectsExpiredLeafFromValidCa() = control(TlsMaterial.Kind.EXPIRED)
    @Test fun ftpsDataAcceptsTrustedCertificateAndCorrectName() = data(TlsMaterial.Kind.GOOD)
    @Test fun ftpsDataPreservesDnsOnlyCorporateCertificate() = data(TlsMaterial.Kind.DNS_ONLY, "localhost")
    @Test fun ftpsDataRejectsUntrustedCertificate() = data(TlsMaterial.Kind.UNTRUSTED)
    @Test fun ftpsDataRejectsWrongCertificateName() = data(TlsMaterial.Kind.WRONG_NAME)
    @Test fun ftpsDataRejectsExpiredLeafFromValidCa() = data(TlsMaterial.Kind.EXPIRED)

    @Test fun ftpsDataRejectsWrongNameBeforeUploadingAnyPayload() {
        FtpsFixture(TlsMaterial.Kind.GOOD, TlsMaterial.Kind.WRONG_NAME).use { server ->
            FtpSession.open(conn(Protocol.FTPS, server.port), null, 3).use { session ->
                val bytes = "synthetic-upload-payload".toByteArray()
                val result = runCatching { session.upload("fixture.txt", ByteArrayInputStream(bytes), bytes.size.toLong(), true) }
                TlsMaterial.observe("ftps-data-upload-WRONG_NAME", "attempts=${server.dataAttempts.get()};completed=${server.dataCompleted.get()};receivedBytes=${server.received.get()};result=${result.exceptionOrNull()?.javaClass?.simpleName ?: "success"}")
                assertTrue(server.dataAttempts.get() > 0)
                certificateFailure(result, TlsMaterial.Kind.WRONG_NAME)
                assertEquals(0, server.received.get())
                assertFalse(session.isConnected)
            }
        }
    }

    @Test fun ftpsDoesNotFallBackWhenAuthTlsIsRejected() {
        FtpsFixture(TlsMaterial.Kind.GOOD, acceptAuth = false).use { server ->
            assertTrue(runCatching { FtpSession.open(conn(Protocol.FTPS, server.port), null, 3).close() }.isFailure)
            assertTrue(server.commands.contains("AUTH")); assertFalse(server.commands.contains("USER")); assertEquals(0, server.controlAttempts.get())
        }
    }
    @Test fun ftpsDoesNotFallBackToClearDataWhenProtPIsRejected() {
        FtpsFixture(TlsMaterial.Kind.GOOD, acceptProt = false).use { server ->
            assertTrue(runCatching { FtpSession.open(conn(Protocol.FTPS, server.port), null, 3).close() }.isFailure)
            assertEquals(1, server.controlCompleted.get()); assertEquals(listOf("PROT P"), server.commands.filter { it.startsWith("PROT ") })
            assertEquals(0, server.dataAttempts.get())
        }
    }

    @Test fun webDavHttpsAcceptsTrustedCertificateAndCorrectName() = dav(TlsMaterial.Kind.GOOD)
    @Test fun webDavHttpsRejectsUntrustedCertificate() = dav(TlsMaterial.Kind.UNTRUSTED)
    @Test fun webDavHttpsRejectsWrongCertificateName() = dav(TlsMaterial.Kind.WRONG_NAME)
    @Test fun webDavHttpsRejectsExpiredLeafFromValidCa() = dav(TlsMaterial.Kind.EXPIRED)

    @Test fun webDavHttpsCannotRedirectToHttpEvenWhenInsecureProtocolsAreBlocked() {
        TlsHttpFixture(null).use { clear ->
            TlsHttpFixture(TlsMaterial.Kind.GOOD, "http://127.0.0.1:${clear.port}/").use { secure ->
                val c = conn(Protocol.WEBDAVS, secure.port)
                val policy = Policy(allowInsecure = false)
                assertNull(policy.rejection(c)); assertNotNull(policy.rejection(c.copy(protocol = Protocol.WEBDAV)))
                val failure = runCatching { WebDavSession.open(c, null, 3).close() }.exceptionOrNull()
                assertTrue(failure is SmbError)
                assertEquals(ErrorKind.SHARE_NOT_FOUND, (failure as SmbError).kind)
                assertEquals(1, secure.completed.get()); assertEquals(1, secure.requests.get()); assertEquals(0, clear.requests.get())
            }
        }
    }
    @Test fun explicitWebDavHttpRemainsAvailableWhenPolicyPermitsIt() {
        TlsHttpFixture(null).use { server ->
            val c = conn(Protocol.WEBDAV, server.port)
            assertNull(Policy().rejection(c))
            WebDavSession.open(c, null, 3).use { s -> assertFalse(s.isEncrypted); assertEquals("fixture.txt", s.list("").single().name) }
            assertEquals(2, server.requests.get())
        }
    }
}
