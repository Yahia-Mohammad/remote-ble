@file:OptIn(ExperimentalForeignApi::class)

package dev.warsha.remoteble.agent

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.sockaddr_in
import platform.posix.socket
import kotlin.test.Test

/**
 * A stopped agent can listen again on the same port at once, even after serving a client.
 *
 * Stopping closes the accepted connections from the agent's side, which leaves each one in
 * TIME_WAIT on the agent's address for about 30 s. A listener bound without SO_REUSEADDR is
 * refused that address until they expire, so a host that switched its agent off and on again
 * got "Address already in use" with nothing listening. [aPortFreedByStopCanBeBoundAgain] in the
 * JVM suite never connects a client, which is why it did not catch this.
 */
class QuickRebindTest {

    @Test
    fun aStoppedAgentThatServedAClientCanListenAgainAtOnce() = runBlocking {
        val first = AgentWebSocketServer(port = 0, host = "127.0.0.1", backend = FakeAgentBackend())
        first.start()
        val port = first.resolvedPort
        val client = connectLoopback(port)
        try {
            delay(200) // let the agent accept, so stop() has a connection of its own to close
            first.stop(0, 0)
            delay(200) // the agent's close goes first: TIME_WAIT is left on the agent's side
        } finally {
            close(client)
        }

        val second = AgentWebSocketServer(port = port, host = "127.0.0.1", backend = FakeAgentBackend())
        try {
            second.start() // threw AgentBindException (EADDRINUSE) before the listener reused its address
        } finally {
            second.stop(0, 0)
        }
    }

    private fun connectLoopback(port: Int): Int = memScoped {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        check(fd >= 0) { "socket() failed: errno $errno" }
        val address = alloc<sockaddr_in>()
        address.sin_len = sizeOf<sockaddr_in>().convert()
        address.sin_family = AF_INET.convert()
        address.sin_port = (((port and 0xff) shl 8) or ((port shr 8) and 0xff)).convert() // network byte order
        address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, network byte order on a little-endian host
        val result = connect(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
        if (result != 0) {
            close(fd)
            error("connect() to 127.0.0.1:$port failed: errno $errno")
        }
        fd
    }
}
