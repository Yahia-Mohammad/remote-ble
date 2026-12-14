package dev.warsha.remoteble.agent

/** Ktor's JVM hook is a `Runtime` shutdown hook, which runs alongside the process ending rather than instead of it. */
internal actual fun <T> keepingProcessSignals(start: () -> T): T = start()
