package app.shareon

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/** The fixture starts workers/clients only after an allowed loopback listener is returned. */
internal fun openTransferFixtureListener(socketFactory: () -> ServerSocket = { ServerSocket() }): ServerSocket {
    repeat(8) {
        val listener = socketFactory()
        try {
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
            if (listener.localPort != 445 && listener.localPort != 53682) return listener
        } catch (failure: Throwable) {
            try { listener.close() } catch (closeFailure: Throwable) {
                if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        // A rejected listener must close before another is allocated. A close failure stops here.
        listener.close()
    }
    error("No permitted ephemeral loopback listener after 8 attempts; no client may connect")
}
