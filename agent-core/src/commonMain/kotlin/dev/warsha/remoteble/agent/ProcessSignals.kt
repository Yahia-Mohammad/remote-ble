package dev.warsha.remoteble.agent

/**
 * Runs [start] — the Ktor engine's start — without letting it take over how the host process ends.
 *
 * On Kotlin/Native, Ktor's `EmbeddedServer.start` installs SIGINT and SIGTERM handlers that stop
 * that one server and nothing else, so a process hosting an agent would no longer end on either
 * signal. The stock agents never noticed: the iOS app is not sent them and the desktop agent runs
 * on the JVM. A process that embeds `:agent-core` decides for itself how it quits.
 */
internal expect fun <T> keepingProcessSignals(start: () -> T): T
