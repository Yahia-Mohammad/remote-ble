package dev.warsha.remoteble.agent

import dev.warsha.remoteble.log.Logger
import dev.warsha.remoteble.protocol.CLIENT_ID_HEADER
import dev.warsha.remoteble.protocol.CborProtocolCodec
import dev.warsha.remoteble.protocol.ClientHello
import dev.warsha.remoteble.protocol.INCOMPATIBLE_PROTOCOL_CLOSE_REASON
import dev.warsha.remoteble.protocol.OPERATOR_HEADER
import dev.warsha.remoteble.protocol.ProtocolVersionSelection
import dev.warsha.remoteble.protocol.selectProtocolVersion
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.Frame
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.send
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hosts an agent backend behind a Ktor WebSocket endpoint. Each connection becomes
 * one bidirectional byte link: binary WS messages in/out are exactly the protocol
 * frames the [AgentBackend] consumes and produces. The transport knows nothing
 * about BLE — that lives entirely in the backend.
 *
 * When [credentials] are set, the agent endpoint requires `Authorization: Bearer <token>`
 * on the upgrade request; a missing/wrong credential is rejected with `401` before the
 * WebSocket handshake completes (the client never reaches CONNECTED). This is the
 * server half of the SDK's transport-level auth hook; the SDK owns no identity system.
 *
 * With [tls], the server speaks `wss://`: CIO binds an ephemeral loopback port and the [TlsFront]
 * owns [port], relaying each decrypted connection to it. Every peer address the server reasons
 * about (rate limiting, the dashboard's own-device gate, the monitor) is then the real one,
 * resolved through the front rather than read off the relay.
 */
class AgentWebSocketServer(
    private val port: Int,
    private val host: String = "127.0.0.1",
    private val path: String = "/agent",
    /**
     * What answers the protocol on each connection: usually a [BleAgentBackend] over a [BleBackend].
     * Required, so a host that forgets it fails to compile rather than serving [FakeAgentBackend]'s
     * canned devices to real clients.
     */
    private val backend: AgentBackend,
    private val authToken: String? = null,
    private val credentials: ClientCredentials = ClientCredentials.legacy(authToken),
    /** Separate bearer credential for the optional HTTP dashboard and management reads. */
    private val operatorToken: String? = null,
    /**
     * Whether the dashboard answers non-loopback requests. Off by default: it is the high-privilege
     * plane, unencrypted unless the agent serves TLS, so it is loopback-only unless an operator
     * deliberately opts in.
     * See `Dashboard.allowedOrigin`.
     */
    private val allowRemoteDashboard: Boolean = false,
    private val monitor: AgentMonitor? = null,
    private val registry: PeripheralRegistry? = null,
    // Shared identifier strict-mode switch. The dashboard *reports* it (`GET /api/strict`) but
    // cannot change it: `Dashboard.kt` is read-only by design and has no mutation endpoint. This
    // comment previously said "for live toggling", which described an intention rather than the code
    // and was read back as fact when weighing what a mobile dashboard would add (item 20).
    private val strictMode: StrictModeState? = null,
    // Liveness: Ktor pings idle clients every [pingPeriod] and closes the session if no
    // pong arrives within [pongTimeout]. This promptly frees a client that vanished without
    // a TCP FIN (Wi-Fi drop, NAT timeout, sleep) — which also triggers its lease grace timer
    // — instead of waiting on the OS TCP keepalive (minutes).
    private val pingPeriod: Duration = DEFAULT_PING_PERIOD,
    private val pongTimeout: Duration = DEFAULT_PONG_TIMEOUT,
    /** Serve `wss://` through this front; `null` serves cleartext `ws://` directly. */
    private val tls: TlsFront.Factory? = null,
    /**
     * This host's LAN address, used to name a wildcard-bound agent in the pairings the dashboard
     * shows. Reading it is platform work this module does not do, so the host supplies it; the
     * default names none, and a wildcard-bound agent then shows no pairing.
     */
    private val lanAddress: () -> String? = { null },
    /**
     * Renders a pairing URI as a standalone SVG QR code for the dashboard. QR encoding is not
     * available on every target this module builds for, so the host supplies it; `null` shows the
     * pairing link without a code.
     */
    private val pairingQrSvg: ((String) -> String)? = null,
) {
    private var server: EmbeddedServer<*, *>? = null
    // A flow so a request can wait for it: the front relays from the moment it binds, before
    // [start] has resumed to record it here.
    private val front = MutableStateFlow<TlsFront?>(null)

    // The scope owning the running engine's job, so [stop] retires it with the server rather than
    // leaving a SupervisorJob (and its exception handler) alive for the process's lifetime.
    private var engineJob: CoroutineScope? = null
    private val nextClientId = atomic(0L)

    // The port [start] actually bound. Equal to [port] whenever that is nonzero; when a caller asks
    // for port 0 the OS picks one and this is the only way to learn it. Held atomically because it
    // is written on the starting coroutine and read from whichever thread wants the address.
    private val boundPort = atomic(port)
    private val liveSessions = LiveSessionRegistry()
    private val failedAuthLimiter = FailedAuthLimiter()
    // Separate from the client-plane limiter so a brute-force against the management dashboard and a
    // brute-force against the client upgrade can't consume each other's fixed-memory budgets.
    private val operatorAuthLimiter = FailedAuthLimiter()
    private val operatorCredentials = operatorToken?.let { ClientCredentials.legacy(it) }

    init {
        require(operatorToken?.isBlank() != true) { "operator token must not be blank" }
        require(
            !credentials.required || operatorToken == null ||
                credentials.authenticate("Bearer $operatorToken") == null,
        ) { "operator token must be distinct from every client credential" }
    }

    /**
     * The port this server is listening on: [port] once bound, unless [port] was 0, in which case
     * it is the ephemeral port the OS chose. Before a successful [start] it is whatever was asked
     * for, so reading it early cannot silently look like a real address.
     *
     * Binding 0 and reading this back is the race-free way to get a free port. Probing for one
     * first (`ServerSocket(0)`, note the port, close, bind it here) leaves a window in which
     * anything on the host — including this process's own outbound connections, which draw from
     * the same ephemeral range — can take the port and turn the bind into an [AgentBindException].
     */
    val resolvedPort: Int get() = boundPort.value

    /**
     * Starts the server and **does not return until the listening socket is actually bound**,
     * throwing [AgentBindException] if it is not.
     *
     * Suspending is the whole point. Ktor's `start(wait = false)` returns before CIO binds, so a
     * bind error surfaced on a CIO worker *after* `start()` had already reported success — which
     * made it unreportable by construction, and on Kotlin/Native fatal, since an exception on a
     * `MultiWorkerDispatcher` worker with no handler aborts the process (Rig B case 4, finding 10).
     * Awaiting `resolvedConnectors()` moves that failure back onto the caller's thread, where it
     * can become an `AgentStartResult.Failed`.
     *
     * The same race also produced test flakes — a client could connect before the bind and, because
     * an *initial* connect failure schedules no reconnect, silently never connect. That was worked
     * around by polling the port; awaiting here removes the need.
     */
    suspend fun start() {
        // Local alias: inside the embeddedServer lambda the receiver is Ktor's Application,
        // whose own `monitor` (io.ktor.events.Events) would otherwise shadow this property.
        val statusMonitor = monitor
        // Where an engine-side failure goes. Without this the CIO accept job has no parent to
        // report to, so a BindException reaches the *thread's* uncaught-exception handler and
        // kills the process — measured on a Pixel 8, where the crash log names
        // `FATAL EXCEPTION: DefaultDispatcher-worker-N` rather than anything on the caller's
        // stack. Awaiting the bind is not sufficient on its own: the process is already gone by
        // the time the await could report. Owning the engine's job is what makes it reportable.
        val engineFailure = CompletableDeferred<Throwable>()
        val engineScope = CoroutineScope(
            SupervisorJob() + CoroutineExceptionHandler { _, failure -> engineFailure.complete(failure) },
        )
        // Behind a TLS front, CIO only ever hears the relay, so it binds loopback and any free port.
        val listenHost = if (tls != null) LOOPBACK_HOST else host
        val listenPort = if (tls != null) 0 else port
        val agentModule: Application.() -> Unit = {
            // Resolved first, in Setup, so the credential gate below and every route see the real
            // peer. Without a front, or for a connection no relay owns, it is simply the TCP peer.
            intercept(ApplicationCallPipeline.Setup) {
                // A relayed request can arrive before start() has recorded the front, and must not
                // be taken for loopback meanwhile; behind TLS, wait for the front rather than guess.
                val relay = front.value ?: if (tls != null) withTimeoutOrNull(BIND_TIMEOUT) { front.filterNotNull().first() } else null
                relay?.peerOf(call.request.origin.remotePort)?.let { call.attributes.put(PeerAttribute, it) }
            }
            install(WebSockets) {
                pingPeriodMillis = pingPeriod.inWholeMilliseconds
                timeoutMillis = pongTimeout.inWholeMilliseconds
                maxFrameSize = MAX_FRAME_BYTES.toLong()
            }
            // Gate the handshake before the route runs, so a refused upgrade never succeeds rather
            // than being accepted and then closed. Every upgrade is gated, not only a request whose
            // raw path equals [path]: routing decodes the path (`/%61gent` routes to `/agent`) and
            // this server has no other WebSocket route. The test is deliberately wider than the
            // route's own, which reads `Upgrade` as a list (`h2c, websocket` upgrades too): any
            // value naming websocket is gated, and the route refuses whatever still got past.
            intercept(ApplicationCallPipeline.Plugins) {
                val upgrade = call.request.headers.getAll(HttpHeaders.Upgrade).orEmpty()
                    .any { it.contains("websocket", ignoreCase = true) }
                if (!upgrade && call.request.path() != path) return@intercept
                // A browser attaches `Origin` to every WebSocket it opens and lets any page open one
                // to any host, loopback included. The SDK's clients send none, so its presence is
                // taken to mean a web page is driving the radio: refuse it whatever the credential,
                // because on a loopback agent without a token the credential would not stop it.
                if (call.request.headers[HttpHeaders.Origin] != null) {
                    Logger.warn(LogTags.SERVER) { "client rejected: browser origin (403)" }
                    call.respond(HttpStatusCode.Forbidden)
                    finish()
                    return@intercept
                }
                if (!credentials.required) {
                    call.attributes.put(UpgradeAdmitted, Unit)
                    return@intercept
                }
                // Asked before the credential: a peer over its budget is refused even with the
                // right one, or the limiter would only slow down wrong guesses.
                val admission = failedAuthLimiter.admit(call.peer.host)
                val decision = if (!admission.allowed) {
                    admission
                } else if (credentials.authenticate(call.request.headers[HttpHeaders.Authorization]) == null) {
                    failedAuthLimiter.recordFailure(call.peer.host)
                } else {
                    call.attributes.put(UpgradeAdmitted, Unit)
                    return@intercept
                }
                if (decision.allowed) {
                    Logger.warn(LogTags.SERVER) { "client rejected: unauthorized (401)" }
                    call.respond(HttpStatusCode.Unauthorized)
                } else {
                    if (decision.shouldLog) {
                        Logger.warn(LogTags.SERVER) { "client rejected: authentication rate limited (429)" }
                    }
                    call.respond(HttpStatusCode.TooManyRequests)
                }
                finish()
            }
            routing {
                if (statusMonitor != null && operatorCredentials != null) {
                    dashboardRoutes(
                        statusMonitor,
                        operatorCredentials,
                        operatorAuthLimiter,
                        registry,
                        strictMode,
                        allowRemoteDashboard,
                        qrSvg = pairingQrSvg,
                        pairings = {
                            pairingHost(host, lanAddress)?.let { reachable -> credentials.pairings(reachable, boundPort.value, tls?.fingerprint) }.orEmpty()
                        },
                    )
                } else if (statusMonitor != null) {
                    Logger.warn(LogTags.SERVER) {
                        "status dashboard disabled: configure a separate operator credential to enable management reads"
                    }
                }
                webSocket(path) {
                    // The gate above marks every upgrade it admitted. One that arrives unmarked was
                    // spelled in a way the gate did not take for an upgrade, so it has met neither
                    // the Origin refusal nor the limiter: close it before reading any credential.
                    if (!call.attributes.contains(UpgradeAdmitted)) {
                        Logger.warn(LogTags.SERVER) { "client rejected: upgrade bypassed the handshake gate" }
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "REMOTE_BLE_UNAUTHORIZED"))
                        return@webSocket
                    }
                    val clientId = nextClientId.incrementAndGet()
                    val address = call.peer.toString()
                    // Stable client identity (survives reconnects) for ownership; falls back to
                    // the per-connection id so a client that sends none simply never resumes.
                    val stableClientId = call.request.headers[CLIENT_ID_HEADER]?.takeIf { it.isNotBlank() }
                        ?: clientId.toString()
                    val principal = credentials.authenticate(call.request.headers[HttpHeaders.Authorization])
                        ?: run {
                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "REMOTE_BLE_UNAUTHORIZED"))
                            return@webSocket
                        }
                    val clientKey = ClientCredentials.sessionKey(principal, stableClientId)
                    // Optional second credential, widening only what `agent.status` discloses.
                    // A missing or wrong value is NOT a rejection: the session proceeds at normal
                    // scope and says so in its status reply, so a client that asked for
                    // operator-only fields without the secret can tell that apart from an
                    // unreachable agent or one too old to know the capability. A *wrong* value is
                    // still a guess at the operator secret, so it is rate-limited like any other.
                    val operatorScope = call.request.headers[OPERATOR_HEADER]
                        ?.takeIf { it.isNotBlank() }
                        ?.let { offered ->
                            // Asked first for the reason the client plane asks first: a peer over its
                            // budget must not get operator scope from a lucky guess. A value the
                            // limiter refused unread is not counted as a failure: counting it would
                            // renew the lockout on every retry, so a client that reconnects more
                            // often than the window would never get its scope back.
                            val admission = operatorAuthLimiter.admit(call.peer.host)
                            val accepted = admission.allowed && operatorCredentials?.authenticate(offered) != null
                            if (!accepted) {
                                val decision = if (admission.allowed) operatorAuthLimiter.recordFailure(call.peer.host) else admission
                                if (decision.shouldLog) {
                                    Logger.warn(LogTags.SERVER) {
                                        val why = if (admission.allowed) "bad credential" else "authentication rate limited"
                                        "operator scope refused on upgrade [c=$clientId]: $why"
                                    }
                                }
                            }
                            accepted
                        } ?: false
                    if (!liveSessions.acquire(clientKey, clientId)) {
                        Logger.warn(LogTags.SERVER) { "client rejected: duplicate live session [c=$clientId]" }
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, DUPLICATE_SESSION_CLOSE_REASON))
                        return@webSocket
                    }
                    statusMonitor?.clientConnected(clientId, address)
                    Logger.info(LogTags.SERVER) { "client connected [c=$clientId from=$address]" }
                    // Whether this connection ever delivered a ClientHello. A connection that ends
                    // without one is the signature of #12, and it used to be invisible: the only
                    // trace was a `client connected` line with no `handshake` line after it, which
                    // nobody finds without already suspecting it.
                    var sawHello = false
                    try {
                        val outgoing: suspend (ByteArray) -> Unit = { send(Frame.Binary(fin = true, data = it)) }
                        val codec = CborProtocolCodec()
                        var protocolRangeChecked = false
                        val incomingFrames: Flow<ByteArray> = incoming.receiveAsFlow()
                            .filterIsInstance<Frame.Binary>()
                            .map { frame ->
                                val bytes = frame.readBytes()
                                if (bytes.size > MAX_FRAME_BYTES) {
                                    Logger.warn(LogTags.SERVER) { "client rejected: frame exceeds $MAX_FRAME_BYTES bytes" }
                                    close(CloseReason(CloseReason.Codes.TOO_BIG, FRAME_TOO_LARGE_CLOSE_REASON))
                                    throw CancellationException(FRAME_TOO_LARGE_CLOSE_REASON)
                                }
                                // A normal client sends Hello first, so this adds one decode at
                                // connection start. Keep checking until Hello instead of treating
                                // an earlier command or malformed frame as a successful protocol
                                // check: commands are allowed without waiting for Hello's reply,
                                // but must not let a later incompatible Hello bypass the 1002 close.
                                if (!protocolRangeChecked) {
                                    val hello = runCatching { codec.decode(bytes) as? ClientHello }.getOrNull()
                                    if (hello != null) {
                                        protocolRangeChecked = true
                                        sawHello = true
                                        if (selectProtocolVersion(hello.minVersion, hello.maxVersion) !is ProtocolVersionSelection.Selected) {
                                            Logger.warn(LogTags.SERVER) {
                                                "client rejected: incompatible protocol v${hello.minVersion}..${hello.maxVersion}"
                                            }
                                            close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, INCOMPATIBLE_PROTOCOL_CLOSE_REASON))
                                            throw CancellationException(INCOMPATIBLE_PROTOCOL_CLOSE_REASON)
                                        }
                                    }
                                }
                                bytes
                            }
                        // Keep the session open until the backend's main job finishes
                        // (which happens when the client disconnects and incoming closes).
                        backend.serve(incomingFrames, outgoing, this, clientId, clientKey, operatorScope).join()
                    } finally {
                        // Only the connection that acquired this identity may release it. This
                        // makes cleanup generation-bound even if a future policy supersedes a
                        // live session instead of rejecting it.
                        liveSessions.release(clientKey, clientId)
                        statusMonitor?.clientDisconnected(clientId)
                        if (!sawHello) {
                            // Not necessarily this agent's fault — the client may never have sent
                            // one — but it is the fact a diagnosis starts from, and the agent is
                            // the only side that can state it about its own accepted connections.
                            Logger.warn(LogTags.SERVER) {
                                "client disconnected before sending ClientHello [c=$clientId from=$address]"
                            }
                        }
                        Logger.info(LogTags.SERVER) { "client disconnected [c=$clientId]" }
                    }
                }
            }
        }
        val instance = embeddedServer(
            CIO,
            serverConfig {
                parentCoroutineContext = engineScope.coroutineContext
                module { agentModule() }
            },
        ) {
            connector {
                host = listenHost
                port = listenPort
            }
            // Stopping closes the accepted connections from this side, which leaves each in
            // TIME_WAIT on the listening address for about 30 s. Without SO_REUSEADDR a host that
            // stops and restarts its agent on the same port is refused it meanwhile
            // (EADDRINUSE on macOS, with nothing listening). The JDK sets it on listeners by
            // default; Kotlin/Native does not. It never lets two live listeners share a port.
            reuseAddress = true
        }
        server = instance
        engineJob = engineScope
        // Three different failure shapes, all measured rather than assumed:
        //  - JVM/Ktor 3.5: `start(wait = false)` throws *synchronously*, as a
        //    JobCancellationException whose root cause is the BindException;
        //  - Android: the accept job fails on a `DefaultDispatcher` worker after `start()` has
        //    returned — this is the one that killed the process, and only [engineScope]'s handler
        //    catches it;
        //  - Kotlin/Native: same asynchronous shape, which Rig B saw abort the process
        //    (case 4, finding 10).
        // Handling only the shape of whichever platform you happen to be standing on is how this
        // stayed unreportable for a whole rig, so all three route through one conversion.
        // keepingProcessSignals: on Kotlin/Native, Ktor's start would also take the host's SIGINT/SIGTERM.
        bindGuarded(instance, engineScope, engineFailure) { keepingProcessSignals { instance.start(wait = false) } }
        awaitBind(instance, engineScope, engineFailure)
        if (tls != null) {
            val started = try {
                tls.start(host, port, boundPort.value) { reason ->
                    // The phone apps configure no Logger sink, so the activity log is where a user
                    // of one can see that the agent stopped listening.
                    Logger.error(LogTags.SERVER) { "TLS listener failed: $reason" }
                    monitor?.agentEvent("TLS listener failed ($reason): stop and start the agent")
                }
            } catch (failure: Throwable) {
                // The public port is the one that matters; without it the plain listener is useless.
                abandon(instance, engineScope)
                throw failure as? AgentBindException ?: AgentBindException(host, port, failure)
            }
            front.value = started
            boundPort.value = started.port
            Logger.info(LogTags.SERVER) { "listening on wss://$host:${started.port}$path" }
        }
    }

    /**
     * Runs a bind step, converting every failure shape into [AgentBindException].
     *
     * A failed CIO bind does NOT arrive as an IOException: the engine cancels its own job, so what
     * reaches us is a [CancellationException]. Rethrowing that blindly — the reflex, and correct
     * almost everywhere else — would turn a reportable failure straight back into the silent one.
     * The discriminator is *whose* job was cancelled: if the caller's coroutine is still active,
     * the cancellation came from the engine, not from our caller. Genuine caller cancellation
     * still propagates untouched.
     *
     * [engineFailure], when the engine's handler has recorded something, is the better cause: it
     * is the actual `BindException`, where the cancellation only says "… is cancelling".
     */
    private suspend inline fun <T> bindGuarded(
        instance: EmbeddedServer<*, *>,
        engineScope: CoroutineScope,
        engineFailure: CompletableDeferred<Throwable>,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            abandon(instance, engineScope)
            if (!currentCoroutineContext().isActive) throw cancelled
            throw bindFailure(engineFailure, cancelled)
        } catch (failure: Throwable) {
            abandon(instance, engineScope)
            throw bindFailure(engineFailure, failure)
        }

    private fun bindFailure(engineFailure: CompletableDeferred<Throwable>, fallback: Throwable?): AgentBindException {
        val cause = engineFailure.takeIf { it.isCompleted }?.getCompleted() ?: fallback
        Logger.warn(LogTags.SERVER) { "bind failed [$host:$port]: ${cause?.rootCause()?.message}" }
        return AgentBindException(host, port, cause)
    }

    /**
     * Waits for CIO to report its bound connectors, or for the engine to report a failure.
     *
     * Bounded by [BIND_TIMEOUT] rather than waiting indefinitely: a bind that neither succeeds nor
     * reports a failure would otherwise hang `start()` forever, which from the UI is
     * indistinguishable from the frozen agent this change exists to prevent. A failed start also
     * tears the half-built server down and clears [server], so a subsequent [stop] cannot be handed
     * an instance that never bound — and, more importantly, so the *next* start is not the one that
     * discovers the port is still held.
     */
    private suspend fun awaitBind(
        instance: EmbeddedServer<*, *>,
        engineScope: CoroutineScope,
        engineFailure: CompletableDeferred<Throwable>,
    ) {
        val connectors = bindGuarded(instance, engineScope, engineFailure) {
            withTimeoutOrNull(BIND_TIMEOUT) { instance.engine.resolvedConnectors() }
        }
        // The engine can report a failure while `resolvedConnectors()` still returns a connector
        // list — the list describes what was *requested* on some paths, not what was bound. Treat
        // a recorded engine failure as authoritative over a hopeful-looking list.
        if (engineFailure.isCompleted) {
            abandon(instance, engineScope)
            throw bindFailure(engineFailure, null)
        }
        if (connectors.isNullOrEmpty()) {
            abandon(instance, engineScope)
            Logger.warn(LogTags.SERVER) { "bind did not complete within $BIND_TIMEOUT [$host:$port]" }
            throw AgentBindException(host, port, null)
        }
        // Authoritative only now: with port 0 the requested port describes nothing, and even with a
        // fixed port this is what the engine reports rather than what was asked for.
        boundPort.value = connectors.first().port
        if (tls == null) {
            Logger.info(LogTags.SERVER) { "listening on $host:${boundPort.value}$path" }
        } else {
            Logger.debug(LogTags.SERVER) { "plain listener for the TLS front on $LOOPBACK_HOST:${boundPort.value}" }
        }
    }

    private fun abandon(instance: EmbeddedServer<*, *>, engineScope: CoroutineScope) {
        runCatchingNonCancellation { instance.stop(0, 0) }
        engineScope.cancel()
        server = null
        engineJob = null
    }

    fun stop(gracePeriodMillis: Long = 100, timeoutMillis: Long = 500) {
        // The front first, so no new connection is relayed into a listener that is going away.
        front.getAndUpdate { null }?.stop()
        server?.stop(gracePeriodMillis, timeoutMillis)
        engineJob?.cancel()
        server = null
        engineJob = null
    }

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        const val MAX_FRAME_BYTES: Int = 1_048_576
        const val FRAME_TOO_LARGE_CLOSE_REASON: String = "REMOTE_BLE_FRAME_TOO_LARGE"
        const val DUPLICATE_SESSION_CLOSE_REASON: String = "REMOTE_BLE_DUPLICATE_SESSION"
        val DEFAULT_PING_PERIOD: Duration = 15.seconds
        val DEFAULT_PONG_TIMEOUT: Duration = 40.seconds

        /** How long [start] waits for the listening socket before calling the bind failed. */
        val BIND_TIMEOUT: Duration = 10.seconds
    }
}

/**
 * The agent could not take its listening socket — most often because the port is already held,
 * whether by a previous agent instance or by an unrelated app.
 *
 * [cause] is null when the bind simply never completed within [AgentWebSocketServer.BIND_TIMEOUT],
 * which is a different fact from a bind that actively failed and is worth keeping distinguishable.
 */
class AgentBindException(
    val host: String,
    val port: Int,
    cause: Throwable?,
) : Exception(
    // The engine's own cancellation message ("… is cancelling") says nothing useful; the operator
    // needs the root cause, which is where "Address already in use" actually lives.
    "could not bind $host:$port" + (cause?.rootCause()?.message?.let { ": $it" } ?: " (timed out)"),
    cause,
)

/** The deepest [Throwable.cause] in the chain — the bind error under the engine's cancellation. */
internal fun Throwable.rootCause(): Throwable {
    var current = this
    // Bounded rather than recursive: a malformed cause chain must not be able to loop forever.
    repeat(MAX_CAUSE_DEPTH) {
        current = current.cause ?: return current
    }
    return current
}

private const val MAX_CAUSE_DEPTH = 16

/**
 * Tracks the one live WebSocket generation permitted for each stable client identity.
 *
 * [acquire] waits up to [handoverGrace] for an incumbent to release before refusing. A client that
 * closes one session and opens the next is not a duplicate, but its new upgrade can reach the route
 * before the agent has processed the old close, and an immediate refusal turned that ordinary
 * reconnect into `REMOTE_BLE_DUPLICATE_SESSION` (#12, reproduced by `RapidSessionChurnTest` on two
 * cores). A socket that is genuinely still live never releases, so it is still refused, just
 * [handoverGrace] later.
 */
internal class LiveSessionRegistry(private val handoverGrace: Duration = HANDOVER_GRACE) {
    private val lock = SynchronizedObject()
    private val holders = mutableMapOf<String, Holder>()

    private class Holder(val generation: Long) {
        val released = CompletableDeferred<Unit>()
    }

    suspend fun acquire(clientKey: String, generation: Long): Boolean {
        var incumbent = claimOrIncumbent(clientKey, generation) ?: return true
        return withTimeoutOrNull(handoverGrace) {
            while (true) {
                incumbent.released.await()
                // Another waiter for the same identity may have claimed it first.
                incumbent = claimOrIncumbent(clientKey, generation) ?: break
            }
            true
        } ?: false
    }

    fun release(clientKey: String, generation: Long): Unit = synchronized(lock) {
        val holder = holders[clientKey]
        if (holder?.generation == generation) {
            holders.remove(clientKey)
            holder.released.complete(Unit)
        }
    }

    /** Claims [clientKey] for [generation] and returns null, or returns whoever holds it. */
    private fun claimOrIncumbent(clientKey: String, generation: Long): Holder? = synchronized(lock) {
        val holder = holders[clientKey]
        if (holder == null) holders[clientKey] = Holder(generation)
        holder
    }

    companion object {
        val HANDOVER_GRACE: Duration = 2.seconds
    }
}

/**
 * Wires a per-connection byte link to some agent implementation, returning its main
 * [Job]. [connectionId] is the server-assigned id for this client (monitoring); [clientKey]
 * is the client's stable identity (ownership, survives reconnects — see `CLIENT_ID_HEADER`).
 */
fun interface AgentBackend {
    fun serve(
        incoming: Flow<ByteArray>,
        outgoing: suspend (ByteArray) -> Unit,
        scope: CoroutineScope,
        connectionId: Long,
        clientKey: String,
        /**
         * Whether this connection presented a valid operator credential on the upgrade
         * (`OPERATOR_HEADER`). Decided at the transport, where the credential arrives, and carried
         * here because it widens what `agent.status` may disclose. It authorizes nothing else.
         */
        operatorScope: Boolean,
    ): Job
}

/** Hosts the canned, radio-free [FakeAgent]; for client tests, never for a real agent. */
class FakeAgentBackend(private val config: FakeAgent.Config = FakeAgent.Config()) : AgentBackend {
    override fun serve(incoming: Flow<ByteArray>, outgoing: suspend (ByteArray) -> Unit, scope: CoroutineScope, connectionId: Long, clientKey: String, operatorScope: Boolean): Job =
        FakeAgent(incoming, outgoing, scope, config).start()
}

/** Accepts the connection but never replies — for exercising client-side request timeouts. */
class BlackholeBackend : AgentBackend {
    override fun serve(incoming: Flow<ByteArray>, outgoing: suspend (ByteArray) -> Unit, scope: CoroutineScope, connectionId: Long, clientKey: String, operatorScope: Boolean): Job =
        scope.launch { incoming.collect { /* swallow, never reply */ } }
}

/** The real peer of a call relayed by a [TlsFront]; absent for a call that reached CIO directly. */
internal val PeerAttribute: AttributeKey<PeerAddress> = AttributeKey("RemoteBlePeer")

/** Set by the handshake gate on an upgrade it admitted; the WebSocket route serves no other. */
private val UpgradeAdmitted: AttributeKey<Unit> = AttributeKey("RemoteBleUpgradeAdmitted")

/**
 * Who this call came from: the peer a [TlsFront] relayed it for, otherwise the TCP peer itself.
 * Use this, never `request.origin`, for any decision about the peer.
 *
 * The host is the peer's IP address, never its name. `remoteHost` resolves the address in reverse
 * DNS, whose answer the network controls: a LAN host named `127.lan` would pass the loopback test
 * that opens the dashboard and exempts a peer from the global failed-auth budget.
 */
internal val ApplicationCall.peer: PeerAddress
    get() = attributes.getOrNull(PeerAttribute) ?: request.origin.let { PeerAddress(it.remoteAddress, it.remotePort) }
