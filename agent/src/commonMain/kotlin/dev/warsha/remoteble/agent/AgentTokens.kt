package dev.warsha.remoteble.agent

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The shortest bearer token the phone agents accept, and below which the desktop agents warn.
 *
 * A token is the only thing between a LAN peer and the radio. The failed-auth limiter bounds
 * online guessing, but at its global ceiling a 4-digit PIN still falls in a few hours, so a short
 * token must be refused, not just slowed down. Sixteen characters leaves room for a typed
 * passphrase; [generateAgentToken] gives far more than that.
 */
const val MIN_AGENT_TOKEN_LENGTH: Int = 16

/**
 * A fresh random bearer token: 32 hex characters carrying 122 random bits, drawn from the
 * platform's cryptographically secure generator (`Uuid.random()` is specified to use one on every
 * target). Pairing carries it to clients, so nobody has to type it.
 */
@OptIn(ExperimentalUuidApi::class)
fun generateAgentToken(): String = Uuid.random().toHexString()

/** Why [token] is too weak to serve, or `null` when it is acceptable. */
fun weakTokenReason(token: String, label: String = "auth token"): String? =
    if (token.length < MIN_AGENT_TOKEN_LENGTH) {
        "The $label must be at least $MIN_AGENT_TOKEN_LENGTH characters; a short one can be guessed " +
            "from the network. Generate one instead."
    } else {
        null
    }
