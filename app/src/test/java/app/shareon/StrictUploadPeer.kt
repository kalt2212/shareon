package app.shareon

import java.io.DataInputStream
import java.io.File
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

/** JSSE only. Raw TCP EOF cannot masquerade as an inbound TLS close_notify here. */
internal fun receiveStrictUpload(
    context: SSLContext, version: String, socket: Socket, file: File, delayMillis: Long,
) {
    val engine = context.createSSLEngine().apply {
        useClientMode = false
        enabledProtocols = arrayOf(version)
        beginHandshake()
    }
    val raw = DataInputStream(socket.getInputStream())
    val wire = ByteBuffer.allocate(65536)
    val plain = ByteBuffer.allocate(65536)
    val empty = ByteBuffer.allocate(0)
    var delayed = false
    file.outputStream().use { out ->
        while (!engine.isInboundDone) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> engine.delegatedTask.run()
                HandshakeStatus.NEED_WRAP -> {
                    wire.clear()
                    check(engine.wrap(empty, wire).status == Status.OK)
                    socket.getOutputStream().write(wire.array(), 0, wire.position())
                }
                else -> {
                    // Read a single complete TLS record, including the encrypted alert in 1.3.
                    raw.readFully(wire.array(), 0, 5)
                    val length = wire.getShort(3).toInt() and 0xffff
                    raw.readFully(wire.array(), 5, length)
                    wire.clear()
                    wire.limit(5 + length)
                    plain.clear()
                    val result = engine.unwrap(wire, plain)
                    check(result.status == Status.OK || result.status == Status.CLOSED)
                    if (plain.position() > 0) {
                        out.write(plain.array(), 0, plain.position())
                        if (!delayed && delayMillis > 0) {
                            delayed = true
                            Thread.sleep(delayMillis)
                        }
                    }
                }
            }
        }
    }
    check(engine.session.protocol == version)
    check(raw.read() == -1) { "Expected TCP FIN after close_notify" }
    println("$version bytes=${file.length()} close_notify then EOF; no server alert; delay=$delayMillis")
    // Deliberately omit the peer alert. This upload has no server application data.
    socket.close()
}
