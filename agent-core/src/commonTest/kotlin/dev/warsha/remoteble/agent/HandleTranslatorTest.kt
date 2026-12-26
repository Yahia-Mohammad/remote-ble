package dev.warsha.remoteble.agent

import dev.warsha.remoteble.protocol.AdvertisementDto
import dev.warsha.remoteble.protocol.AgentEvent
import dev.warsha.remoteble.protocol.BleConnState
import dev.warsha.remoteble.protocol.DeviceHandle
import dev.warsha.remoteble.protocol.IdentifierFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class HandleTranslatorTest {

    private val real = "some-native-radio-handle-1234"

    private fun translator(
        client: IdentifierFormat?,
        agent: IdentifierFormat = IdentifierFormat.BLUEZ_JSON,
        negotiated: Boolean = true,
        strict: Boolean = false,
        known: () -> Collection<String> = { emptyList() },
        scanned: ScannedDevices = ScannedDevices(),
    ) = HandleTranslator(
        clientFormat = client,
        agentFormat = agent,
        capabilityNegotiated = negotiated,
        strict = { strict },
        knownHandles = { known().map(::DeviceHandle) },
        scanned = scanned,
    )

    private fun scanResult(handle: String) =
        AgentEvent.ScanResult(scanId = 1, advertisement = AdvertisementDto(device = DeviceHandle(handle), rssi = -50))

    private fun deviceOf(event: AgentEvent): String =
        (event as AgentEvent.ScanResult).advertisement.device.value

    // ---- prime (reconnect re-seeding) ----

    @Test
    fun prime_reseedsMappingsForReplayedHandles() = runTest {
        val t = translator(IdentifierFormat.UUID)
        // A fresh connection's translator starts with an empty reverse map, so a handle issued
        // by the previous connection's translator can't route...
        val issued = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        assertEquals(issued, t.toReal(issued))
        // ...until prime() re-derives the mapping from the real handles the registry kept warm.
        t.prime(listOf(real))
        assertEquals(real, t.toReal(issued))
    }

    @Test
    fun prime_isIdentityWhenNotTranslating() = runTest {
        val t = translator(IdentifierFormat.UUID, negotiated = false)
        t.prime(listOf(real))
        // Nothing recorded: an untranslated client replays real handles, which pass through.
        assertEquals(real, t.toReal(real))
    }

    // ---- needsRewrite ----

    @Test
    fun needsRewrite_identityCases() {
        // Android holds any string; a same-format client and the stubbed bluez format never rewrite.
        assertFalse(HandleTranslator.needsRewrite(IdentifierFormat.STRING, IdentifierFormat.UUID))
        assertFalse(HandleTranslator.needsRewrite(IdentifierFormat.BLUEZ_JSON, IdentifierFormat.UUID))
        assertFalse(HandleTranslator.needsRewrite(IdentifierFormat.UUID, IdentifierFormat.UUID))
    }

    @Test
    fun needsRewrite_crossPlatform() {
        assertTrue(HandleTranslator.needsRewrite(IdentifierFormat.UUID, IdentifierFormat.BLUEZ_JSON))
        assertTrue(HandleTranslator.needsRewrite(IdentifierFormat.MAC_ADDRESS, IdentifierFormat.UUID))
    }

    // ---- synthesize ----

    @Test
    fun synthesize_uuidIsWellFormedAndDeterministic() {
        val a = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        val b = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        assertEquals(a, b, "synthesis must be deterministic")
        // 8-4-4-4-12 hex with RFC-4122 version 5 / variant bits.
        val re = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        assertTrue(re.matches(a), "not a v5 UUID: $a")
        assertNotEquals(HandleTranslator.synthesize(IdentifierFormat.UUID, "other"), a)
    }

    @Test
    fun synthesize_macIsWellFormed() {
        val mac = HandleTranslator.synthesize(IdentifierFormat.MAC_ADDRESS, real)
        assertTrue(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(mac), "not a MAC: $mac")
        // Locally-administered bit set, multicast bit clear on the first octet.
        val first = mac.substringBefore(':').toInt(16)
        assertEquals(0x02, first and 0x02)
        assertEquals(0x00, first and 0x01)
    }

    @Test
    fun synthesize_identityFormatsPassThrough() {
        assertEquals(real, HandleTranslator.synthesize(IdentifierFormat.STRING, real))
        assertEquals(real, HandleTranslator.synthesize(IdentifierFormat.BLUEZ_JSON, real))
    }

    // ---- forward + reverse round-trip ----

    @Test
    fun activeTranslator_rewritesOutgoingAndReverseMaps() = runTest {
        val t = translator(client = IdentifierFormat.UUID)
        val emitted = deviceOf(t.outgoing(scanResult(real)))
        assertNotEquals(real, emitted, "handle should be translated to the client's format")
        assertTrue(emitted.contains("-"), "expected a UUID-shaped handle: $emitted")
        // An op keyed on the client handle resolves back to the real radio handle.
        assertEquals(real, t.toReal(emitted))
        // An unmapped handle passes through unchanged.
        assertEquals("unknown", t.toReal("unknown"))
    }

    @Test
    fun inactiveWhenCapabilityNotNegotiated() = runTest {
        val t = translator(client = IdentifierFormat.UUID, negotiated = false)
        assertEquals(real, deviceOf(t.outgoing(scanResult(real))))
        assertEquals(real, t.toReal(real))
    }

    @Test
    fun strictModePassesThrough() = runTest {
        val t = translator(client = IdentifierFormat.UUID, strict = true)
        assertEquals(real, deviceOf(t.outgoing(scanResult(real))))
    }

    @Test
    fun androidClientNeverRewrites() = runTest {
        val t = translator(client = IdentifierFormat.STRING, agent = IdentifierFormat.UUID)
        assertEquals(real, deviceOf(t.outgoing(scanResult(real))))
    }

    // ---- handles the backend can name (a client that kept one from an earlier connection) ----

    @Test
    fun aHandleNeverIssuedHereRoutesOnceTheBackendKnowsTheDevice() = runTest {
        var known = listOf("another-device")
        val t = translator(client = IdentifierFormat.UUID, known = { known })
        val kept = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        assertEquals(kept, t.toReal(kept), "a device the backend cannot name must not be guessed")

        // Asked per lookup, not once: the device may appear after the handshake.
        known = known + real
        assertEquals(real, t.toReal(kept))

        // And remembered, so it keeps routing if the backend later forgets the device.
        known = emptyList()
        assertEquals(real, t.toReal(kept))
    }

    @Test
    fun knownHandlesAreNotConsultedWhenNotTranslating() = runTest {
        val kept = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        var asked = 0
        val known = { asked++; listOf(real) }
        assertEquals(kept, translator(IdentifierFormat.UUID, strict = true, known = known).toReal(kept))
        assertEquals(kept, translator(IdentifierFormat.UUID, negotiated = false, known = known).toReal(kept))
        assertEquals(kept, translator(IdentifierFormat.STRING, known = known).toReal(kept))
        assertEquals(0, asked)
    }

    @Test
    fun aBackendThatFailsToNameItsHandlesKnowsNone() = runTest {
        // A write resolves its handle on the connection's decode loop, where an exception would end
        // the client's whole session.
        val t = translator(IdentifierFormat.UUID, known = { throw ConcurrentModificationException() })
        val kept = HandleTranslator.synthesize(IdentifierFormat.UUID, real)
        assertEquals(kept, t.toReal(kept))
    }

    // ---- devices scanned over an earlier connection ----

    @Test
    fun aScannedDeviceRoutesOnALaterConnection() = runTest {
        val scanned = ScannedDevices()
        val issued = deviceOf(translator(IdentifierFormat.UUID, scanned = scanned).outgoing(scanResult(real)))

        assertEquals(real, translator(IdentifierFormat.UUID, scanned = scanned).toReal(issued))
        // The real handle is what is remembered, so it serves a client of another format too.
        val mac = HandleTranslator.synthesize(IdentifierFormat.MAC_ADDRESS, real)
        assertEquals(real, translator(IdentifierFormat.MAC_ADDRESS, scanned = scanned).toReal(mac))
    }

    @Test
    fun aScannedDeviceIsNotConsultedWhenNotTranslating() = runTest {
        val scanned = ScannedDevices()
        val issued = deviceOf(translator(IdentifierFormat.UUID, scanned = scanned).outgoing(scanResult(real)))
        assertEquals(issued, translator(IdentifierFormat.UUID, strict = true, scanned = scanned).toReal(issued))
        assertEquals(issued, translator(IdentifierFormat.STRING, scanned = scanned).toReal(issued))
    }

    @Test
    fun onlyAScanResultIsRemembered() = runTest {
        // A failed connect reports the state of whatever handle the client sent.
        val scanned = ScannedDevices()
        val t = translator(IdentifierFormat.UUID, scanned = scanned)
        t.outgoing(AgentEvent.ConnectionState(DeviceHandle("made-up"), BleConnState.DISCONNECTED))
        t.toReal("made-up-too")
        assertEquals(emptyList(), scanned.snapshot())
    }

    @Test
    fun theMemoryIsBoundedAndKeepsADeviceInUse() = runTest {
        val scanned = ScannedDevices()
        val t = translator(IdentifierFormat.UUID, scanned = scanned)
        val inUse = deviceOf(t.outgoing(scanResult("in-use")))
        t.outgoing(scanResult("idle"))
        repeat(HandleTranslator.MAX_ENTRIES - 2) { t.outgoing(scanResult("filler-$it")) }

        t.toReal(inUse) // connected, so it no longer advertises, but the client keeps using it
        t.outgoing(scanResult("newcomer"))

        val remembered = scanned.snapshot()
        assertEquals(HandleTranslator.MAX_ENTRIES, remembered.size)
        assertTrue("in-use" in remembered)
        assertFalse("idle" in remembered)
    }

    // ---- the cap ----

    @Test
    fun aFullTableForgetsTheHandleUsedLongestAgo() = runTest {
        val t = translator(client = IdentifierFormat.UUID)
        val operated = t.toClient("operated")
        val seenAgain = t.toClient("seen-again")
        val idle = t.toClient("idle")
        repeat(HandleTranslator.MAX_ENTRIES - 3) { t.toClient("filler-$it") }

        // The client uses one, and hears another advertise; neither may count as old now.
        assertEquals("operated", t.toReal(operated))
        t.toClient("seen-again")
        repeat(3) { t.toClient("newcomer-$it") }

        assertEquals("operated", t.toReal(operated))
        assertEquals("seen-again", t.toReal(seenAgain))
        assertEquals(idle, t.toReal(idle), "the table must still be bounded")
    }
}
