@file:OptIn(ExperimentalForeignApi::class)

package dev.warsha.remoteble.agent

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toLong
import kotlinx.coroutines.runBlocking
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.SIG_DFL
import platform.posix.SIG_IGN
import platform.posix.sigaction
import platform.posix.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * Starting an agent server leaves the host process's SIGINT and SIGTERM handlers as it found them.
 *
 * The control case matters as much: it proves Ktor really does replace the handlers, so the first
 * test passes because of [keepingProcessSignals] and not because this Ktor version stopped doing it.
 */
class ProcessSignalsTest {

    private fun handler(signal: Int): Long = memScoped {
        val current = alloc<sigaction>()
        sigaction(signal, null, current.ptr)
        current.__sigaction_u.__sa_handler.toLong()
    }

    @Test
    fun startingAnAgentServerLeavesTheProcessSignalHandlersAlone() = runBlocking {
        val term = handler(SIGTERM)
        val int = handler(SIGINT)
        val server = AgentWebSocketServer(port = 0, host = "127.0.0.1", backend = FakeAgentBackend())
        try {
            server.start()
            assertEquals(term, handler(SIGTERM), "SIGTERM must still end the host process")
            assertEquals(int, handler(SIGINT))
        } finally {
            server.stop(0, 0)
        }
    }

    @Test
    fun aHandlerTheHostInstallsBetweenTwoStartsIsTheOneKept() = runBlocking {
        val first = AgentWebSocketServer(port = 0, host = "127.0.0.1", backend = FakeAgentBackend())
        val second = AgentWebSocketServer(port = 0, host = "127.0.0.1", backend = FakeAgentBackend())
        try {
            first.start()
            signal(SIGTERM, SIG_IGN)
            val hosts = handler(SIGTERM)
            second.start()
            assertEquals(hosts, handler(SIGTERM), "a later start must not restore what was in force before an earlier one")
        } finally {
            first.stop(0, 0)
            second.stop(0, 0)
            signal(SIGTERM, SIG_DFL)
        }
    }

    @Test
    fun ktorOnItsOwnDoesReplaceThem() {
        val term = handler(SIGTERM)
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {}
        try {
            // Restored through the helper afterwards, so this test leaves nothing behind either.
            keepingProcessSignals {
                server.start(wait = false)
                assertNotEquals(term, handler(SIGTERM), "Ktor no longer installs its hook; the guard may be unneeded")
            }
        } finally {
            server.stop(0, 0)
        }
    }
}
