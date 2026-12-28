package app.shareon

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketAddress

/** Only the OS boundary is doubled: no real reserved port is bound or contacted. */
class FixtureLoopbackListenerTest {
    private class SocketDouble(
        private val selectedPort: Int,
        private val bindFailure: Throwable? = null,
        private val closeFailure: Throwable? = null,
    ) : ServerSocket() {
        var closeCalls = 0
        var endpoint: InetSocketAddress? = null
        var backlog = -1
        override fun bind(address: SocketAddress?, backlog: Int) {
            check(!isClosed)
            endpoint = address as InetSocketAddress
            this.backlog = backlog
            bindFailure?.let { throw it }
            // Intentionally do not call super.bind: these ports are synthetic values only.
        }
        override fun getLocalPort() = selectedPort
        override fun close() {
            closeCalls++
            super.close() // This socket was never bound; release its own unbound state.
            closeFailure?.let { throw it }
        }
    }

    @Test fun reservedSelectionsAreClosedBeforeReturningAnAllowedListener() {
        val sockets = listOf(SocketDouble(445), SocketDouble(53682), SocketDouble(53101))
        var allocations = 0
        try {
            val listener = openTransferFixtureListener {
                if (allocations > 0) assertTrue("Rejected listener must close before next allocation", sockets[allocations - 1].isClosed)
                sockets[allocations++]
            }
            assertSame(sockets[2], listener)
            assertEquals(3, allocations)
            assertEquals(listOf(1, 1, 0), sockets.map { it.closeCalls })
            for (socket in sockets) {
                assertEquals("127.0.0.1", socket.endpoint!!.address.hostAddress)
                assertEquals(0, socket.endpoint!!.port)
                assertEquals(8, socket.backlog)
            }
            assertFalse("The caller owns the accepted listener", listener.isClosed)
        } finally { sockets.filterNot { it.isClosed }.forEach { it.close() } }
    }

    @Test fun exhaustedReservedSelectionsCloseEveryListenerAndStopAtEight() {
        val sockets = mutableListOf<SocketDouble>()
        try {
            val failure = runCatching {
                openTransferFixtureListener {
                    assertTrue("Ninth allocation must never occur", sockets.size < 8)
                    SocketDouble(53682).also { sockets += it }
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(8, sockets.size)
            assertTrue(sockets.all { it.isClosed && it.closeCalls == 1 })
        } finally { sockets.filterNot { it.isClosed }.forEach { it.close() } }
    }

    @Test fun bindFailureClosesItsListenerAndPreservesTheFailure() {
        val failure = BindException("synthetic bind failure")
        val socket = SocketDouble(53101, bindFailure = failure)
        var allocations = 0
        try {
            val actual = runCatching { openTransferFixtureListener { allocations++; socket } }.exceptionOrNull()
            assertSame(failure, actual)
            assertEquals(1, allocations)
            assertEquals(1, socket.closeCalls)
            assertTrue(socket.isClosed)
        } finally { if (!socket.isClosed) socket.close() }
    }

    @Test fun bindFailureStaysPrimaryWhenClosingAlsoFails() {
        val failure = BindException("synthetic bind failure")
        val closeFailure = IOException("synthetic close failure")
        val socket = SocketDouble(53101, bindFailure = failure, closeFailure = closeFailure)
        val actual = runCatching { openTransferFixtureListener { socket } }.exceptionOrNull()
        assertSame(failure, actual)
        assertArrayEquals(arrayOf<Throwable>(closeFailure), actual!!.suppressed)
        assertEquals(1, socket.closeCalls)
        assertTrue(socket.isClosed)
    }

    @Test fun rejectedListenerCloseFailureStopsFurtherAllocation() {
        val failure = IOException("synthetic rejected-listener close failure")
        val socket = SocketDouble(53682, closeFailure = failure)
        var allocations = 0
        val actual = runCatching { openTransferFixtureListener { allocations++; socket } }.exceptionOrNull()
        assertSame(failure, actual)
        assertEquals(1, allocations)
        assertEquals(1, socket.closeCalls)
        assertTrue(socket.isClosed)
    }
}
