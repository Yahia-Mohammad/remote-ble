package dev.warsha.remoteble.androidclient.ble

import dev.warsha.remoteble.protocol.AgentError
import dev.warsha.remoteble.protocol.AgentException
import dev.warsha.remoteble.protocol.ErrorKind
import dev.warsha.remoteble.protocol.LeaseHolder
import kotlin.test.Test
import kotlin.test.assertEquals

/** A failed connect says why, instead of leaving the screen on "Discovering services…". */
class ConnectFailureTest {
    @Test
    fun aBusyPeripheralNamesWhoHoldsIt() {
        val busy = AgentException(AgentError(ErrorKind.PERIPHERAL_BUSY, message = "held", holder = LeaseHolder("anonymous", "phone-2")))
        assertEquals(
            "Another client is connected to this peripheral (phone-2). Disconnect it there, or try again when it is free.",
            describeConnectFailure(busy),
        )
        val unnamed = AgentException(AgentError(ErrorKind.PERIPHERAL_BUSY, holder = LeaseHolder("lab-a")))
        assertEquals(
            "Another client is connected to this peripheral (lab-a). Disconnect it there, or try again when it is free.",
            describeConnectFailure(unnamed),
        )
    }

    @Test
    fun anyOtherFailureSuggestsAFreshScan() {
        val gone = AgentException(AgentError(ErrorKind.UNKNOWN_DEVICE, message = "no such device"))
        assertEquals("Could not connect: no such device. Go back, scan again, then connect.", describeConnectFailure(gone))
        assertEquals("Could not connect: socket closed. Go back, scan again, then connect.", describeConnectFailure(IllegalStateException("socket closed")))
    }
}
