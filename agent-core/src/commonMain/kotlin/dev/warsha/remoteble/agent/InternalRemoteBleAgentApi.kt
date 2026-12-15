package dev.warsha.remoteble.agent

/**
 * Marks a declaration that is public only so `:agent` can reach it across the module boundary from
 * `:agent-core`. It is not part of the supported API: it may change or disappear in any release.
 */
@RequiresOptIn(
    message = "Internal to the RemoteBLE agent modules; not a supported API.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalRemoteBleAgentApi
