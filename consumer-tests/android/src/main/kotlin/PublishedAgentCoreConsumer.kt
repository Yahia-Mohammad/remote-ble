import dev.warsha.remoteble.agent.AgentWebSocketServer
import dev.warsha.remoteble.agent.BleAgentBackend
import dev.warsha.remoteble.agent.BleBackend
import dev.warsha.remoteble.agent.ConnectionWatcher
import dev.warsha.remoteble.agent.PeripheralRegistry
import dev.warsha.remoteble.agent.bleError
import dev.warsha.remoteble.protocol.AdvertisementDto
import dev.warsha.remoteble.protocol.CharRef
import dev.warsha.remoteble.protocol.DeviceHandle
import dev.warsha.remoteble.protocol.ErrorKind
import dev.warsha.remoteble.protocol.IdentifierFormat
import dev.warsha.remoteble.protocol.ScanFilter
import dev.warsha.remoteble.protocol.ServiceNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Compilation of this file is the clean-consumer assertion for `agent-core`: a backend of the
 * consumer's own, hosted exactly as docs/agent.md's "Embedding the agent" shows, using only the
 * supported API (no `@InternalRemoteBleAgentApi` opt-in) and no Ktor dependency of the consumer's own.
 */
class RadioFreeBackend : BleBackend {
    override val handleFormat: IdentifierFormat = IdentifierFormat.STRING
    override fun scan(filters: List<ScanFilter>): Flow<AdvertisementDto> = emptyFlow()
    override suspend fun connect(device: DeviceHandle): Unit = bleError(ErrorKind.UNKNOWN_DEVICE)
    override suspend fun disconnect(device: DeviceHandle) = Unit
    override fun isConnected(device: DeviceHandle): Boolean = false
    override suspend fun discover(device: DeviceHandle): List<ServiceNode> = bleError(ErrorKind.NOT_CONNECTED)
    override suspend fun read(device: DeviceHandle, char: CharRef): ByteArray = bleError(ErrorKind.NOT_CONNECTED)
    override suspend fun write(device: DeviceHandle, char: CharRef, value: ByteArray, withResponse: Boolean): Unit =
        bleError(ErrorKind.NOT_CONNECTED)
    override fun observe(device: DeviceHandle, char: CharRef): Flow<ByteArray> = emptyFlow()
    override suspend fun requestMtu(device: DeviceHandle, mtu: Int): Int = bleError(ErrorKind.NOT_CONNECTED)
}

suspend fun embeddedAgent(scope: CoroutineScope, radio: BleBackend = RadioFreeBackend()): AgentWebSocketServer {
    val registry = PeripheralRegistry(scope, onRelease = { handle -> radio.disconnect(DeviceHandle(handle)) })
    val server = AgentWebSocketServer(
        port = 0,
        host = "127.0.0.1",
        backend = BleAgentBackend(radio, scope, registry = registry),
        registry = registry,
    )
    server.start()
    ConnectionWatcher(registry, radio, scope).start()
    println("ws://127.0.0.1:${server.resolvedPort}/agent")
    return server
}
