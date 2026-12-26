package dev.warsha.remoteble.client

import dev.warsha.remoteble.agent.AgentWebSocketServer
import dev.warsha.remoteble.agent.FakeAgentBackend
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.close
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * An agent refuses an upgrade that carries an `Origin`, because only a browser is expected to send
 * one. NSURLSession builds the handshake itself, so that it adds none is Apple's behaviour rather
 * than ours: if it ever changes, no iOS or macOS app could reach an agent, and this says why.
 */
class DarwinClientSendsNoOriginTest {

    @Test
    fun theAgentAcceptsTheDarwinClientAndRefusesItWithAnOrigin() = runBlocking {
        val server = AgentWebSocketServer(port = 0, host = "127.0.0.1", backend = FakeAgentBackend())
        val client = defaultWebSocketHttpClient()
        try {
            server.start()
            val url = "ws://127.0.0.1:${server.resolvedPort}/agent"
            withTimeout(10.seconds) { client.webSocketSession(url).close() }
            // Proves the acceptance above meant something: the same client is refused with one.
            val refusal = assertFailsWith<Exception> {
                withTimeout(10.seconds) {
                    client.webSocketSession(url) { header(HttpHeaders.Origin, "https://example.com") }.close()
                }
            }
            assertFalse(refusal is TimeoutCancellationException, "a hang is not a refusal")
        } finally {
            client.close()
            server.stop(0, 0)
        }
        Unit
    }
}
