package dev.warsha.remoteble.agent

import dev.warsha.remoteble.protocol.AdvertisementDto
import dev.warsha.remoteble.protocol.AgentError
import dev.warsha.remoteble.protocol.AgentException
import dev.warsha.remoteble.protocol.BleBondState
import dev.warsha.remoteble.protocol.BleRadioState
import dev.warsha.remoteble.protocol.Capabilities
import dev.warsha.remoteble.protocol.CharRef
import dev.warsha.remoteble.protocol.ConnParamHint
import dev.warsha.remoteble.protocol.ConnPriority
import dev.warsha.remoteble.protocol.ConnProfile
import dev.warsha.remoteble.protocol.DescRef
import dev.warsha.remoteble.protocol.DeviceHandle
import dev.warsha.remoteble.protocol.ErrorKind
import dev.warsha.remoteble.protocol.IdentifierFormat
import dev.warsha.remoteble.protocol.ScanFilter
import dev.warsha.remoteble.protocol.ServiceNode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * An unsolicited BLE drop the backend observed natively — the radio lost an established link on its
 * own (peripheral powered off, out of range, crashed), NOT an explicit [BleBackend.disconnect].
 * [reason] carries the platform's disconnect cause when it reports one.
 */
data class ConnectionDrop(val device: DeviceHandle, val reason: AgentError? = null)

/**
 * The physical BLE operations, decoupled from the wire protocol. [BleAgent] maps
 * incoming `Op`s onto this; the real implementation ([EngineBleBackend]) drives
 * Kable's native (btleplug) stack, while tests use a deterministic fake.
 *
 * Failures are reported by throwing [AgentException] with an appropriate
 * [ErrorKind]; [BleAgent] turns those into `OpResult.Err`. The "reached the radio
 * vs didn't" distinction (see [ErrorKind]) is the backend's responsibility.
 */
interface BleBackend {
    /**
     * The optional [Capabilities] this backend can actually service, advertised in the
     * handshake. The agent is the source of truth — a backend only names a capability
     * here if its corresponding ops are implemented (the defaults below stay
     * [ErrorKind.UNSUPPORTED]). Defaults to none (the v1 baseline).
     */
    val capabilities: Set<String> get() = emptySet()

    /**
     * The [IdentifierFormat] the handles *this backend* mints are actually in. [HandleTranslator]
     * reads it to decide whether a client's declared format can hold them as-is; getting it wrong
     * silently disables translation and ships the client a handle it can't parse.
     *
     * Defaults to [agentIdentifierFormat] — the host radio's native format — which is right for
     * every backend whose handles come from the radio. A backend that mints handles some other way
     * must override it: [SimulatedBleBackend] declares [IdentifierFormat.STRING] because its
     * handles are profile-declared strings, not radio ids, no matter which host it runs on.
     */
    val handleFormat: IdentifierFormat get() = agentIdentifierFormat()

    /**
     * The handles this backend can name without a scan, for a backend that has a fixed or remembered
     * set of devices. Defaults to none, which is right for one that only learns of a device by
     * hearing it advertise: the agent itself remembers scanned devices ([ScannedDevices]).
     *
     * [HandleTranslator] uses it to route a translated handle a client kept from an earlier
     * connection: a synthesized handle can't be turned back into the real one, only recognised among
     * known ones. Without it a client must scan again after the agent restarts. Include a device
     * that is currently unreachable, so that connecting to it fails for its real reason rather than
     * as [ErrorKind.UNKNOWN_DEVICE].
     *
     * Read while an op is being routed, from any thread, and iterated after it returns: answer from
     * memory, with a snapshot rather than a live view of a collection that can change. A failure is
     * logged and counts as knowing none.
     */
    fun knownHandles(): Collection<DeviceHandle> = emptyList()

    /**
     * A hot stream of unsolicited BLE drops the backend detects *natively* — e.g. Kable's
     * `Peripheral.state` transitioning to Disconnected — so a drop is surfaced promptly and with a
     * [ConnectionDrop.reason], rather than only via [ConnectionWatcher]'s periodic polling. Default:
     * [emptyFlow] for backends with no native signal (fakes, the blackhole backend), which rely on
     * the watcher's [isConnected]/[checkLiveness] polling instead. An explicit [disconnect] must NOT
     * appear here — that path emits its own `ConnectionState`.
     */
    fun connectionDrops(): Flow<ConnectionDrop> = emptyFlow()

    /**
     * This host's radio state, or `null` where the backend cannot observe it (fakes, the blackhole
     * backend, and the JVM/btleplug backend — see [agentRadioStateSource]). Non-null is what makes
     * the agent advertise [Capabilities.RADIO_STATE], so `null` and "always ON" are *not*
     * interchangeable: the first says the agent cannot tell, the second asserts a fact.
     *
     * A [StateFlow] rather than a plain [Flow] because both halves of the feature need it — the
     * agent streams transitions to clients, and it also reads `.value` synchronously to fail an op
     * with [ErrorKind.RADIO_OFF] instead of letting a scan quietly return nothing.
     */
    val radioState: StateFlow<BleRadioState>? get() = null

    /** Streams advertisements while collected; stops scanning on cancellation. */
    fun scan(filters: List<ScanFilter>): Flow<AdvertisementDto>

    suspend fun connect(device: DeviceHandle)

    suspend fun disconnect(device: DeviceHandle)

    suspend fun discover(device: DeviceHandle): List<ServiceNode>

    suspend fun read(device: DeviceHandle, char: CharRef): ByteArray

    suspend fun write(device: DeviceHandle, char: CharRef, value: ByteArray, withResponse: Boolean)

    /** Streams notifications while collected; unsubscribes on cancellation. */
    fun observe(device: DeviceHandle, char: CharRef): Flow<ByteArray>

    suspend fun requestMtu(device: DeviceHandle, mtu: Int): Int

    /**
     * Reads a descriptor value (capability: `descriptors`). Optional: the default
     * reports [ErrorKind.UNSUPPORTED] so a backend that doesn't implement it — and an
     * agent that doesn't advertise the capability — degrade cleanly. Override to support.
     */
    suspend fun readDescriptor(device: DeviceHandle, desc: DescRef): ByteArray =
        bleError(ErrorKind.UNSUPPORTED, message = "descriptor reads not supported")

    /** Writes a descriptor value (capability: `descriptors`). See [readDescriptor]. */
    suspend fun writeDescriptor(device: DeviceHandle, desc: DescRef, value: ByteArray): Unit =
        bleError(ErrorKind.UNSUPPORTED, message = "descriptor writes not supported")

    /**
     * Creates a bond with the peripheral and returns the resulting state (capability:
     * `pairing`). Optional, like the descriptor ops: the default reports
     * [ErrorKind.UNSUPPORTED]. Platforms where bonding is implicit/uncontrollable (e.g.
     * CoreBluetooth on macOS, and the btleplug stack generally) leave this unimplemented and
     * don't advertise the capability; a backend with real bonding control overrides it.
     */
    suspend fun pair(device: DeviceHandle): BleBondState =
        bleError(ErrorKind.UNSUPPORTED, message = "pairing not supported")

    /** Removes the bond with the peripheral (capability: `pairing`). See [pair]. */
    suspend fun unpair(device: DeviceHandle): Unit =
        bleError(ErrorKind.UNSUPPORTED, message = "unpair not supported")

    /**
     * Requests a link connection priority (capability: `conn.priority`). Optional, like
     * the pairing ops; the default reports [ErrorKind.UNSUPPORTED]. Android-only in
     * practice — Apple platforms ignore it, so the macOS backend doesn't advertise it.
     */
    suspend fun requestConnectionPriority(device: DeviceHandle, priority: ConnPriority): Unit =
        bleError(ErrorKind.UNSUPPORTED, message = "connection priority not supported")

    /**
     * Reads the connected link's RSSI in dBm (capability: `rssi`). Optional, like the other gated
     * ops; the default reports [ErrorKind.UNSUPPORTED]. Only Kable's Android/Apple backends do a live
     * connected read — the JVM/btleplug backend exposes no connected-RSSI API (only cached
     * advertisement RSSI), so it neither overrides this nor advertises the capability.
     */
    suspend fun readRssi(device: DeviceHandle): Int =
        bleError(ErrorKind.UNSUPPORTED, message = "connected RSSI not supported")

    /**
     * Requests connection parameters (capability: `conn.params`). Optional, like the pairing ops;
     * the default reports [ErrorKind.UNSUPPORTED]. Supersedes [requestConnectionPriority] — a
     * backend that implements this typically implements both from the same platform binding.
     * [hint] is reserved wire space with no shipping engine honoring it yet; implementations may
     * ignore it. Android-only in practice today.
     */
    suspend fun setConnParams(device: DeviceHandle, profile: ConnProfile, hint: ConnParamHint?): Unit =
        bleError(ErrorKind.UNSUPPORTED, message = "connection parameters not supported")

    /**
     * Whether [device] is connected right now, from the backend's own cached state. No default: a
     * [ConnectionWatcher] polls this every tick and treats one `false` for a leased, connected device
     * as a drop, so a backend that did not answer would lose every connection within a second.
     */
    fun isConnected(device: DeviceHandle): Boolean

    /**
     * An active liveness probe beyond [isConnected]'s cached state: attempts a real round-trip
     * so a dead link is caught even when the platform hasn't (yet) reported a disconnect — e.g.
     * the peripheral vanished without a clean BLE-level teardown (crashed, force-stopped, walked
     * out of range), which can leave [isConnected] reporting `true` until an LL supervision
     * timeout that's tens of seconds or effectively unbounded. [ConnectionWatcher] calls this far
     * less often than [isConnected] since it may do real I/O. Default: delegates to [isConnected]
     * for backends with nothing extra to probe (fakes, tests, the blackhole backend).
     */
    suspend fun checkLiveness(device: DeviceHandle): Boolean = isConnected(device)
}

/**
 * Fails an op with a specific [ErrorKind]: throws the [AgentException] that [BleAgent] turns into
 * `OpResult.Err`. Public so a backend outside this module reports failures the way the bundled ones do.
 */
fun bleError(
    kind: ErrorKind,
    gattStatus: Int? = null,
    message: String? = null,
): Nothing = throw AgentException(AgentError(kind, gattStatus, message))
