package app.shareon.core

import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager

/**
 * STOR has no incoming application data. Keep TCP separate from TLS: Conscrypt's
 * SSLSocket.shutdownOutput can send FIN without first emitting close_notify.
 * The engine owns TLS framing, certificate validation and the outbound alert.
 */
internal class FtpsUpload(
    private val socket: Socket,
    private val host: String,
    manager: X509TrustManager,
    private val verifier: HostnameVerifier,
) : OutputStream() {
    private val engine = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(manager), null)
    }.createSSLEngine(host, socket.port).apply { useClientMode = true }
    private val output = socket.getOutputStream()
    private val input = socket.getInputStream()
    private val empty = ByteBuffer.allocate(0)
    private val packet = ByteBuffer.allocate(engine.session.packetBufferSize)

    private fun send(source: ByteBuffer, closing: Boolean = false): Int {
        packet.clear()
        val before = engine.handshakeStatus
        val result = engine.wrap(source, packet)
        if (result.status != Status.OK && !(closing && result.status == Status.CLOSED)) {
            throw SSLException("FTPS wrap failed")
        }
        // Conscrypt can advance the TLS 1.2 handshake without emitting a record.
        if (result.bytesProduced() == 0 && result.bytesConsumed() == 0 && engine.handshakeStatus == before) {
            throw SSLException("FTPS wrap stalled")
        }
        output.write(packet.array(), 0, packet.position())
        return result.bytesProduced()
    }

    private fun handshake() {
        val inbound = ByteBuffer.allocate(engine.session.packetBufferSize)
        val plain = ByteBuffer.allocate(engine.session.applicationBufferSize)
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> (engine.delegatedTask ?: throw SSLException("Missing TLS task")).run()
                HandshakeStatus.NEED_WRAP -> send(empty)
                HandshakeStatus.NEED_UNWRAP -> {
                    inbound.flip()
                    val result = engine.unwrap(inbound, plain)
                    inbound.compact()
                    when (result.status) {
                        Status.BUFFER_UNDERFLOW -> {
                            if (!inbound.hasRemaining()) throw SSLException("Oversized TLS record")
                            val n = input.read(inbound.array(), inbound.position(), inbound.remaining())
                            if (n < 0) throw SSLException("EOF during FTPS handshake")
                            inbound.position(inbound.position() + n)
                        }
                        Status.OK -> {
                            if (plain.position() != 0) throw SSLException("Unexpected upload data")
                            if (result.bytesConsumed() == 0 && engine.handshakeStatus == HandshakeStatus.NEED_UNWRAP) {
                                throw SSLException("FTPS unwrap stalled")
                            }
                        }
                        else -> throw SSLException("FTPS handshake failed")
                    }
                }
                HandshakeStatus.NOT_HANDSHAKING, HandshakeStatus.FINISHED -> break
                else -> throw SSLException("Unexpected FTPS handshake state")
            }
        }
        if (!verifier.verify(host, engine.session)) throw SSLPeerUnverifiedException("TLS data certificate hostname mismatch")
    }

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        val source = ByteBuffer.wrap(b, off, len)
        while (source.hasRemaining()) send(source)
    }

    fun transfer(source: InputStream, size: Long, progress: Progress?): Long {
        handshake()
        val copied = Remote.copy(source, this, size, progress)
        engine.closeOutbound()
        do {
            if (send(empty, closing = true) == 0) throw SSLException("Missing FTPS close alert")
        } while (!engine.isOutboundDone)
        output.flush()
        socket.shutdownOutput()

        // Discard any remaining server records until TCP EOF, even if the server omits its alert.
        val deadline = System.nanoTime() + socket.soTimeout * 1_000_000L
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException("FTPS close timeout")
            socket.soTimeout = (remaining / 1_000_000L).toInt().coerceAtLeast(1)
            if (input.read(packet.array()) < 0) return copied
        }
    }
}
