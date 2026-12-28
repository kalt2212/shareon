package app.shareon.core

import app.shareon.core.audit.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyStore
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class ManagedSyslogTlsTest {
    private val event = AuditEvent("fixture", 1, AuditAction.EXPORT_SHARE, AuditOutcome.SUCCESS, AuditIdentity())

    @Test fun profileRootAcceptsMatchingCollectorAndDeliversExactFrame() = exchange(TlsMaterial.Kind.GOOD)
    @Test fun unrelatedIssuerReceivesNoFrame() = exchange(TlsMaterial.Kind.UNTRUSTED)
    @Test fun trustedIssuerWithWrongNameReceivesNoFrame() = exchange(TlsMaterial.Kind.WRONG_NAME)

    private fun exchange(kind: TlsMaterial.Kind) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val factory = TlsMaterial.context(kind).serverSocketFactory
        factory.createServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 5000
            val received = FutureTask {
                (server.accept() as SSLSocket).use connection@{ peer ->
                    peer.soTimeout = 5000
                    try {
                        peer.startHandshake()
                    } catch (e: IOException) {
                        // A rejected handshake may end with a TLS alert or a broken pipe.
                        if (e !is SSLException && e !is SocketException) throw e
                        return@connection byteArrayOf()
                    }
                    peer.inputStream.readBytes()
                }
            }
            thread(name = "managed-syslog-fixture", isDaemon = true) { received.run() }
            val settings = AuditSettings("tls://127.0.0.1:${server.localPort}", AuditTransport.SYSLOG_TLS, AuditFormat.CEF)
            val sender = managedSenderFor(settings) {
                KeyStore.getInstance("PKCS12").apply {
                    load(null, null)
                    setCertificateEntry("profile", TlsMaterial.root)
                }
            }
            if (kind == TlsMaterial.Kind.GOOD) {
                sender.send(listOf(event))
                assertArrayEquals(AuditCodec.syslogFrame(event, settings.format).toByteArray(), received.get(6, TimeUnit.SECONDS))
            } else {
                val failure = assertThrows(IOException::class.java) { sender.send(listOf(event)) }
                assertEquals("Audit TLS rejected", failure.message)
                assertEquals(0, received.get(6, TimeUnit.SECONDS).size)
            }
        }
    }
}
