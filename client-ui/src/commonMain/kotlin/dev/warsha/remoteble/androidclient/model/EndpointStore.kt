package dev.warsha.remoteble.androidclient.model

/**
 * Remembers the agent address the user last used, so a relaunch does not reset it to the default.
 * Only the address: the token is a credential and stays in memory.
 */
interface EndpointStore {
    fun load(): String?
    fun save(url: String)

    /** Remembers nothing; the default for tests and hosts without storage. */
    object None : EndpointStore {
        override fun load(): String? = null
        override fun save(url: String) = Unit
    }
}
