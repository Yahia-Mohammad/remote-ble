package dev.warsha.remoteble.agent

/**
 * The address a client should use to reach an agent bound to [bindHost]: that address, or for a
 * wildcard bind [lan]'s. `null` for a wildcard bind with no LAN address to name, when only an explicit
 * bind can say. Used for every pairing the Kotlin agents show or print; the Rust agent's
 * `pairing_host` makes the same choice.
 *
 * [lan] is supplied by the host process: reading the LAN address is platform work (an Android
 * `Context`, `getifaddrs` on Apple), and this module has no platform code of its own.
 */
@InternalRemoteBleAgentApi
fun pairingHost(bindHost: String, lan: () -> String?): String? =
    if (bindHost in WILDCARD_HOSTS) lan() else bindHost

private val WILDCARD_HOSTS = setOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0")
