package app.shareon.core

import app.shareon.core.audit.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyStore

class ProfileTrustTest {
    private val original = SmbConnection("fixture", "NAS", "nas.invalid", "", port = 443, managed = true, protocol = Protocol.WEBDAVS)
    private fun policy(connection: SmbConnection) = ManagedState(listOf(connection), Policy(), emptySet(), emptyList(), true, emptyMap())

    @Test fun certificateRejectionDoesNotExposeThePeer() {
        val cause = javax.net.ssl.SSLPeerUnverifiedException("fixture.invalid private-marker")
        val mapped = SmbErrors.map(cause)
        assertSame(cause, mapped.cause)
        assertEquals(ErrorKind.CERTIFICATE, mapped.kind)
        assertEquals("TLS certificate rejected", mapped.technical)
    }

    @Test fun profileStoreFailureIsFixedTextAndDoesNotFallBack() {
        val trust = policy(original).profileTrustFor(original) { error("private-marker") }!!
        val failure = assertThrows(SmbError::class.java) { trust.managerFor(original) }
        assertEquals(ErrorKind.CERTIFICATE, failure.kind)
        assertEquals("Profile trust unavailable", failure.technical)
        assertNull(trust.managerFor(original.copy(port = 8443)))
    }

    @Test fun onlyOriginalManagedTlsDestinationsQualify() {
        for (protocol in Protocol.entries) {
            val c = original.copy(protocol = protocol)
            val state = policy(c)
            assertEquals(protocol.name, protocol in setOf(Protocol.WEBDAVS, Protocol.FTPS, Protocol.S3), state.allowsProfileCa(c))
            assertFalse(state.allowsProfileCa(c.copy(managed = false)))
            assertFalse(state.allowsProfileCa(c.copy(id = "other")))
            assertFalse(state.allowsProfileCa(c.copy(host = "other.invalid")))
            assertFalse(state.allowsProfileCa(c.copy(port = 8443)))
            assertFalse(state.copy(removedIds = setOf(c.id)).allowsProfileCa(c))
            assertFalse(state.copy(connections = emptyList()).allowsProfileCa(c))
        }
        assertFalse(policy(original).allowsProfileCa(original.copy(protocol = Protocol.S3)))
        val plain = original.copy(protocol = Protocol.S3, encrypt = false)
        assertFalse(policy(plain).allowsProfileCa(plain.copy(encrypt = true)))
        assertFalse(policy(plain.copy(encrypt = true)).allowsProfileCa(plain))
    }

    @Test fun awsNeverUsesProfileRoots() {
        for (host in listOf("s3.amazonaws.com", "S3.EU-WEST-1.AMAZONAWS.COM.", "s3.cn-north-1.amazonaws.com.cn",
            "s3.dualstack.us-east-1.amazonaws.com", "s3.us-east-1.api.aws", "s3.us-east-1.amazonaws.com。", "gateway@s3.amazonaws.com")) {
            val c = original.copy(protocol = Protocol.S3, host = host)
            assertFalse(host, policy(c).allowsProfileCa(c))
        }
    }

    private fun profileStore() = KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        setCertificateEntry("fixture", TlsMaterial.root)
    }

    private enum class StoreChange { REMOVED, UNREADABLE, EMPTY }

    // Same session, same endpoint and server context (allow resumption), Connection: close on every reply.
    private fun reconnect(protocol: Protocol, change: StoreChange, version: String = "TLSv1.2") {
        TlsHttpFixture(TlsMaterial.Kind.GOOD, s3 = protocol == Protocol.S3, tlsVersion = version).use { server ->
            val c = original.copy(protocol = protocol, host = "127.0.0.1", port = server.port, username = "fixture")
            var changed = false
            val trust = policy(c).profileTrustFor(c) {
                if (!changed) profileStore() else {
                    check(change != StoreChange.UNREADABLE) { "private-marker" }
                    profileStore().apply {
                        deleteEntry("fixture")
                        if (change != StoreChange.EMPTY) setCertificateEntry("other", TlsMaterial.otherRoot)
                    }
                }
            }
            Remote.open(c, Credentials("fixture", profileTrust = trust), KnownHosts.Memory(), 5).use { session ->
                session.list("")
                assertEquals(2, server.completed.get())
                assertEquals(2, server.requests.get())
                changed = true
                val result = runCatching { session.list("") }
                assertTrue(server.thirdClosed.await(6, java.util.concurrent.TimeUnit.SECONDS))
                val error = result.exceptionOrNull() as? SmbError
                println("$protocol $version change=$change result=${error?.kind} attempts=${server.attempts.get()} " +
                    "tls12SessionIds=${server.sessions.size} completed=${server.completed.get()} receivedApplicationByte=${server.firstApplicationBytes.get() > 2}")
                assertEquals(ErrorKind.CERTIFICATE, error?.kind)
                assertEquals(3, server.attempts.get())
                assertEquals(2, server.completed.get())
                if (version == "TLSv1.2") assertEquals(2, server.sessions.size)
                assertEquals(2, server.firstApplicationBytes.get())
                assertEquals(2, server.requests.get())
            }
        }
    }

    @Test fun davRejectsRemovedCaOnNewSocket() = reconnect(Protocol.WEBDAVS, StoreChange.REMOVED)
    @Test fun davRejectsUnreadableStoreOnNewSocket() = reconnect(Protocol.WEBDAVS, StoreChange.UNREADABLE)
    @Test fun s3RejectsRemovedCaOnNewSocket() = reconnect(Protocol.S3, StoreChange.REMOVED)
    @Test fun s3RejectsUnreadableStoreOnNewSocket() = reconnect(Protocol.S3, StoreChange.UNREADABLE)

    @Test fun davRejectsRemovedCaWithTls13() = reconnect(Protocol.WEBDAVS, StoreChange.REMOVED, "TLSv1.3")
    @Test fun s3RejectsRemovedCaWithTls13() = reconnect(Protocol.S3, StoreChange.REMOVED, "TLSv1.3")

    @Test fun davRejectsEmptyStore() = reconnect(Protocol.WEBDAVS, StoreChange.EMPTY)
    @Test fun s3RejectsEmptyStore() = reconnect(Protocol.S3, StoreChange.EMPTY)

    @Test fun profileTrustPreservesNameAndExpiryChecks() {
        for (kind in listOf(TlsMaterial.Kind.WRONG_NAME, TlsMaterial.Kind.EXPIRED)) {
            TlsHttpFixture(kind).use { server ->
                val c = original.copy(host = "127.0.0.1", port = server.port)
                val creds = Credentials(profileTrust = policy(c).profileTrustFor(c, ::profileStore))
                val error = assertThrows(SmbError::class.java) { Remote.open(c, creds, KnownHosts.Memory(), 5).close() }
                assertEquals(ErrorKind.CERTIFICATE, error.kind)
                assertEquals(0, server.firstApplicationBytes.get())
            }
        }
    }

    @Test fun webDavUsesSyntheticProfileRootOnlyForTheApprovedDestination() {
        TlsHttpFixture(TlsMaterial.Kind.GOOD).use { server ->
            val c = original.copy(host = "127.0.0.1", port = server.port)
            val state = policy(c)
            val trust = state.profileTrustFor(c, ::profileStore)
            val creds = Credentials(profileTrust = trust)
            Remote.open(c, creds, KnownHosts.Memory(), 5).use { assertTrue(it.isEncrypted) }
            for (candidate in listOf(c.copy(managed = false), c.copy(id = "other"), c.copy(host = "localhost"))) {
                val error = assertThrows(SmbError::class.java) { Remote.open(candidate, creds, KnownHosts.Memory(), 5).close() }
                assertEquals(ErrorKind.CERTIFICATE, error.kind)
            }
            assertEquals(1, server.requests.get())
        }
    }

    @Test fun ownS3UsesSyntheticProfileRootWithoutFollowingRedirects() {
        MockWebServer().use { server ->
            server.useHttps(TlsMaterial.context(TlsMaterial.Kind.GOOD).socketFactory, false)
            server.enqueue(MockResponse().setBody("<ListAllMyBucketsResult><Buckets/></ListAllMyBucketsResult>"))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/other")))
            server.enqueue(MockResponse())
            val c = original.copy(protocol = Protocol.S3, host = "localhost", port = server.port, username = "fixture")
            val creds = Credentials("fixture", profileTrust = policy(c).profileTrustFor(c, ::profileStore))
            Remote.open(c, creds, KnownHosts.Memory(), 5).use { assertTrue(it.isEncrypted) }
            assertThrows(SmbError::class.java) { Remote.open(c, creds, KnownHosts.Memory(), 5).close() }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun managedCollectorUsesSyntheticProfileRootAndKeepsRedirectedBatch() {
        MockWebServer().use { server ->
            server.useHttps(TlsMaterial.context(TlsMaterial.Kind.GOOD).socketFactory, false)
            server.enqueue(MockResponse().setResponseCode(308).setHeader("Location", server.url("/other")))
            server.enqueue(MockResponse())
            val settings = AuditSettings(server.url("/ingest").toString(), AuditTransport.HTTPS, AuditFormat.JSON, "fixture")
            val sender = managedSenderFor(settings, ::profileStore)
            val file = java.nio.file.Files.createTempDirectory("audit-tls").resolve("queue").toFile()
            val log = AuditLog(file).apply {
                append(AuditEvent("fixture", 1, AuditAction.EXPORT_SHARE, AuditOutcome.SUCCESS, AuditIdentity()))
            }
            assertEquals(1, AuditShipper.flush(log, sender).remaining)
            assertEquals(1, server.requestCount)
            assertEquals(1, AuditShipper.flush(log, sender).sent)
            assertEquals("/ingest", server.takeRequest().path)
            assertEquals("/ingest", server.takeRequest().path)
        }
    }
}
