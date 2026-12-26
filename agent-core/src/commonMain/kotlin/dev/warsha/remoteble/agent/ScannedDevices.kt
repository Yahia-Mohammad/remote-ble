package dev.warsha.remoteble.agent

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The devices this agent has reported to translating clients in scan results, by real radio handle.
 *
 * [HandleTranslator]'s own table lasts as long as its connection, so on its own a client that
 * reconnects would have to scan again before a handle it kept meant anything. One instance is shared
 * across every connection's [BleAgent] (like the peripheral registry) and outlives them, so the agent
 * can recognise such a handle. It holds nothing across an agent restart.
 *
 * Only a scan result adds a device. A handle that merely passed through, in an op or in the event an
 * op caused, may be one a client made up, and must not push out a device the radio really heard.
 */
class ScannedDevices {
    private val lock = SynchronizedObject()
    private val handles = LinkedHashSet<String>() // least recently used first

    internal fun add(handle: String) = synchronized(lock) {
        handles.remove(handle) // so that it goes back in last, as the most recent
        handles.add(handle)
        if (handles.size > HandleTranslator.MAX_ENTRIES) handles.remove(handles.first())
    }

    /** Marks [handle] as used, if it is here, so that a device in use outlasts ones only passing by. */
    internal fun touch(handle: String) = synchronized(lock) {
        if (handles.remove(handle)) handles.add(handle)
    }

    internal fun snapshot(): List<String> = synchronized(lock) { handles.toList() }
}
