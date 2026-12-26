package dev.warsha.remoteble.client

import dev.warsha.remoteble.protocol.CborProtocolCodec
import dev.warsha.remoteble.protocol.ClientHello
import dev.warsha.remoteble.protocol.Command
import dev.warsha.remoteble.protocol.DeviceHandle
import dev.warsha.remoteble.protocol.ErrorKind
import dev.warsha.remoteble.protocol.Frame
import dev.warsha.remoteble.protocol.Op
import dev.warsha.remoteble.protocol.OpResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The agent serves a command that arrives before the hello with untranslated handles, so an app
 * that connects to a handle it kept, as soon as the link is up, must not overtake the hello.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HelloGoesFirstTest {

    private val connect = Op.Connect(DeviceHandle("kept"))

    @Test
    fun aCommandSentAsSoonAsTheLinkIsUpFollowsTheHello() = runTest {
        val transport = RecordingTransport()
        // Already waiting when the session starts, so it resumes before the session's own collector.
        lateinit var session: DefaultAgentSession
        backgroundScope.launch {
            transport.state.first { it == TransportState.CONNECTED }
            session.request(connect, 1.seconds, RetryPolicies.None)
        }
        runCurrent()
        session = DefaultAgentSession(transport, CborProtocolCodec(), backgroundScope)
        runCurrent()

        assertIs<ClientHello>(transport.sent.first())
        assertEquals(listOf(connect), transport.commands())
    }

    @Test
    fun aCommandAfterAReconnectFollowsTheNewHello() = runTest {
        val transport = RecordingTransport()
        val session = DefaultAgentSession(transport, CborProtocolCodec(), backgroundScope)
        runCurrent()
        transport.state.value = TransportState.DISCONNECTED
        runCurrent()
        transport.sent.clear()

        transport.helloGate = CompletableDeferred()
        transport.state.value = TransportState.CONNECTED
        runCurrent()
        backgroundScope.launch { session.request(connect, 1.seconds, RetryPolicies.None) }
        runCurrent()
        assertEquals(emptyList(), transport.commands(), "the hello is not out yet")

        transport.helloGate.complete(Unit)
        runCurrent()
        assertIs<ClientHello>(transport.sent.first())
        assertEquals(listOf(connect), transport.commands())
    }

    @Test
    fun aCommandWaitingForTheHelloFailsWhenTheLinkDrops() = runTest {
        waitingCommandFailsAfter { transport, _, _ ->
            transport.state.value = TransportState.DISCONNECTED
        }
    }

    @Test
    fun aCommandWaitingForTheHelloFailsWhenTheSessionCloses() = runTest {
        waitingCommandFailsAfter { _, session, _ -> session.close() }
    }

    @Test
    fun aCommandWaitingForTheHelloFailsWhenTheOwningScopeEnds() = runTest {
        waitingCommandFailsAfter { transport, _, owner ->
            owner.cancel()
            transport.broken = true
        }
    }

    private suspend fun TestScope.waitingCommandFailsAfter(
        end: suspend (RecordingTransport, DefaultAgentSession, CoroutineScope) -> Unit,
    ) {
        val transport = RecordingTransport().apply { helloGate = CompletableDeferred() }
        val owner = backgroundScope + SupervisorJob()
        val session = DefaultAgentSession(transport, CborProtocolCodec(), owner)
        runCurrent()
        val result = backgroundScope.async { session.request(connect, 1.seconds, RetryPolicies.None) }
        runCurrent()

        end(transport, session, owner)
        runCurrent()

        // No virtual time has passed, so this is the end being noticed and not the timeout.
        assertEquals(true, result.isCompleted, "the command is still waiting")
        assertEquals(ErrorKind.TRANSPORT_LOST, assertIs<OpResult.Err>(result.await()).error.kind)
    }

    private class RecordingTransport : AgentTransport {
        override val state = MutableStateFlow(TransportState.DISCONNECTED)
        override val incoming = emptyFlow<ByteArray>()
        val sent = mutableListOf<Frame>()
        var helloGate = CompletableDeferred(Unit)
        var broken = false

        fun commands(): List<Op> = sent.filterIsInstance<Command>().map { it.op }

        override suspend fun connect() {
            state.value = TransportState.CONNECTED
        }

        override suspend fun send(frame: ByteArray) {
            val decoded = CborProtocolCodec().decode(frame)
            if (decoded is ClientHello) helloGate.await()
            if (broken || state.value != TransportState.CONNECTED) throw TransportClosedException("not connected")
            sent += decoded
        }

        override suspend fun close() {
            state.value = TransportState.DISCONNECTED
        }
    }
}
