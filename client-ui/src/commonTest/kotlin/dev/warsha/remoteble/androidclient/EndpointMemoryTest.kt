package dev.warsha.remoteble.androidclient

import dev.warsha.remoteble.androidclient.model.EndpointStore
import dev.warsha.remoteble.androidclient.model.UiState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The agent address survives a relaunch; the token never leaves memory. */
class EndpointMemoryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class Remembered(var url: String? = null) : EndpointStore {
        override fun load(): String? = url
        override fun save(url: String) { this.url = url }
    }

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun aRelaunchStartsFromTheAddressLastUsed() {
        val store = Remembered()
        val first = RemoteBleController(scope, endpoints = store)
        assertEquals(UiState.DEFAULT_AGENT_URL, first.uiState.value.agentUrl)
        first.updateUrl("ws://10.0.2.2:9000/agent")
        first.updateToken("secret")

        val relaunched = RemoteBleController(scope, endpoints = store)
        assertEquals("ws://10.0.2.2:9000/agent", relaunched.uiState.value.agentUrl)
        assertEquals("", relaunched.uiState.value.agentToken)
    }

    @Test
    fun aConfirmedPairingIsRememberedToo() {
        val store = Remembered()
        val controller = RemoteBleController(scope, endpoints = store)
        controller.offerPairing("remoteble://192.168.1.20:8080?token=t0k&fp=sha256:" + "ab".repeat(32))
        controller.confirmPairing()
        assertEquals("wss://192.168.1.20:8080/agent", store.url)
    }

    @Test
    fun aBlankRememberedAddressFallsBackToTheDefault() {
        assertEquals(UiState.DEFAULT_AGENT_URL, RemoteBleController(scope, endpoints = Remembered("  ")).uiState.value.agentUrl)
    }
}
