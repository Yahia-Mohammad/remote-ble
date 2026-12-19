package dev.warsha.remoteble.client

import dev.warsha.remoteble.protocol.CborProtocolCodec
import dev.warsha.remoteble.protocol.ServerHello
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class UndecodableFrameTest {

    @Test
    fun anUndecodableFrameIsDroppedAndTheSessionKeepsListening() = runTest {
        // Thrown from the decode loop, the failure escaped the session scope uncaught: that ends
        // the app on Android and iOS, and on the JVM it killed the collector, wedging the session.
        // runTest fails on such an uncaught exception, so this also pins that nothing escapes.
        val link = InMemoryTransport()
        val codec = CborProtocolCodec()
        val session = DefaultAgentSession(link.client, codec, backgroundScope)
        link.client.connect()
        // The session sends its hello once it has seen the link come up; answer only after that,
        // or the reset it makes on connecting could race the reply.
        withTimeout(5.seconds) { link.agentIncoming.first() }

        link.agentSend(byteArrayOf(0xff.toByte(), 0x00, 0x13, 0x37))
        link.agentSend(codec.encode(ServerHello(capabilities = setOf("descriptors"))))

        val capabilities = withTimeout(5.seconds) { session.capabilities.filterNotNull().first() }
        assertEquals(setOf("descriptors"), capabilities)
        session.close()
    }
}
