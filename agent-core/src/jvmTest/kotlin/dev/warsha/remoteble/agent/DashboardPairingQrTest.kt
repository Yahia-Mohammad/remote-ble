package dev.warsha.remoteble.agent

import java.net.Socket
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The dashboard's pairing QR comes from the host ([AgentWebSocketServer]'s `pairingQrSvg`), because
 * QR encoding is not available on every target this module builds for. Without a renderer the
 * pairing is still served, as a link with no image; with one, its output is what the page shows.
 */
class DashboardPairingQrTest {

    private val servers = mutableListOf<AgentWebSocketServer>()

    @AfterTest
    fun stopServers() = servers.forEach { it.stop() }

    @Test
    fun withoutARendererThePairingIsServedAsALinkWithNoCode() = runBlocking {
        val body = pairingBody(server(pairingQrSvg = null))

        assertTrue("\"uri\":\"remoteble://127.0.0.1:" in body, body)
        assertTrue("\"svg\":null" in body, body)
        assertFalse("<svg" in body, body)
    }

    @Test
    fun aRendererDrawsTheCodeForThePairingUri() = runBlocking {
        val body = pairingBody(server(pairingQrSvg = { uri -> "<svg id='qr-${uri.length}'/>" }))

        assertTrue("\"uri\":\"remoteble://127.0.0.1:" in body, body)
        assertTrue(Regex("<svg id='qr-[0-9]+'/>").containsMatchIn(body), body)
    }

    private suspend fun server(pairingQrSvg: ((String) -> String)?): AgentWebSocketServer =
        AgentWebSocketServer(
            port = 0,
            host = "127.0.0.1",
            authToken = "client-token",
            operatorToken = "operator-secret",
            monitor = AgentMonitor(),
            pairingQrSvg = pairingQrSvg,
            backend = FakeAgentBackend(),
        ).also { servers += it; it.start() }

    private fun pairingBody(server: AgentWebSocketServer): String {
        val basic = "Basic " + Base64.getEncoder().encodeToString("operator:operator-secret".toByteArray())
        return Socket("127.0.0.1", server.resolvedPort).use { socket ->
            socket.getOutputStream().write(
                "GET /api/pairing HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: $basic\r\nConnection: close\r\n\r\n".toByteArray(),
            )
            socket.getOutputStream().flush()
            socket.getInputStream().bufferedReader().readText().substringAfter("\r\n\r\n")
        }
    }
}
