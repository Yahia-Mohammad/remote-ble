@file:OptIn(ExperimentalForeignApi::class)

package dev.warsha.remoteble.agent

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.sigaction

// One start at a time across the process: two servers starting together would otherwise each save
// the other's freshly installed hook and put it back.
private val startLock = SynchronizedObject()

/**
 * Saves the handlers in force right before this start and puts them back after it. Read per start,
 * not once: a host that installs its own handler between two starts must keep that one.
 */
internal actual fun <T> keepingProcessSignals(start: () -> T): T = synchronized(startLock) {
    memScoped {
        val saved = listOf(SIGINT, SIGTERM).map { signal ->
            val action = alloc<sigaction>()
            sigaction(signal, null, action.ptr)
            signal to action
        }
        try {
            start()
        } finally {
            saved.forEach { (signal, action) -> sigaction(signal, action.ptr, null) }
        }
    }
}
