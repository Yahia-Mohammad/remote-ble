package dev.warsha.remoteble.agent

import dev.warsha.remoteble.agent.di.AgentConfig
import dev.warsha.remoteble.agent.di.agentModule
import dev.warsha.remoteble.log.LogLevel
import dev.warsha.remoteble.log.Logger
import dev.warsha.remoteble.log.PrintlnSink
import dev.warsha.remoteble.protocol.DeviceHandle
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin

fun main(args: Array<String>) {
    val logLevel = parseLogLevel(System.getenv("REMOTE_BLE_LOG")?.takeIf { it.isNotBlank() })
    Logger.configure(level = logLevel, sink = PrintlnSink)

    val requestedExclusive = System.getenv("REMOTE_BLE_EXCLUSIVE")?.toBooleanStrictOrNull()
    require(requestedExclusive != false) {
        "REMOTE_BLE_EXCLUSIVE=false is unsupported in RemoteBLE 0.9.0; shared mode is disabled"
    }
    val cli = parseCli(args)
    val simulationPath = cli.simulationPath ?: System.getenv("REMOTE_BLE_SIMULATE")?.takeIf { it.isNotBlank() }
    val simulationProfile = simulationPath?.let(::readSimulationProfile)
    val token = System.getenv("REMOTE_BLE_TOKEN")?.takeIf { it.isNotBlank() }
    val namedCredentials = parseNamedCredentials(System.getenv("REMOTE_BLE_TOKENS"))
    val operatorToken = System.getenv("REMOTE_BLE_OPERATOR_TOKEN")?.takeIf { it.isNotBlank() }
    // Mirrors ClientCredentials.authenticate's own resolution: with no credentials configured at
    // all, every connection is the anonymous principal; otherwise it's a named credential or the
    // bare-token "default". A policy naming anyone else is a typo the agent should refuse to boot
    // on, not silently tolerate.
    val knownPrincipals = if (token == null && namedCredentials.isEmpty()) {
        setOf(ClientCredentials.ANONYMOUS_PRINCIPAL)
    } else {
        namedCredentials.keys + setOfNotNull(token?.let { ClientCredentials.DEFAULT_PRINCIPAL })
    }
    val writePolicy = loadWritePolicy(System.getenv("REMOTE_BLE_POLICY_FILE"), knownPrincipals)
    val bindHost = validateBind(
        requested = cli.bindHost ?: System.getenv("REMOTE_BLE_BIND") ?: AgentConfig.DEFAULT_BIND_HOST,
        hasCredential = token != null || namedCredentials.isNotEmpty(),
        allowInsecureLan = System.getenv("REMOTE_BLE_ALLOW_INSECURE_LAN")?.toBooleanStrictOrNull() == true,
    )
    validateCleartext(bindHost, tls = tlsRequested(cli), allowCleartextLan = strictFlag(System::getenv, "REMOTE_BLE_ALLOW_CLEARTEXT_LAN"))
    // Prepare without touching persistence: config/graph validation and the real bind still follow.
    val tlsFront = tlsFrontFor(cli)
    val config = AgentConfig(
        bindHost = bindHost,
        port = cli.port,
        authToken = token,
        namedCredentials = namedCredentials,
        operatorToken = operatorToken,
        exclusiveByDefault = true,
        leaseGrace = System.getenv("REMOTE_BLE_LEASE_GRACE_MS")?.toLongOrNull()?.milliseconds
            ?: AgentConfig().leaseGrace,
        transportGrace = System.getenv("REMOTE_BLE_TRANSPORT_GRACE_MS")?.toLongOrNull()?.milliseconds
            ?: AgentConfig().transportGrace,
        livenessProbeInterval = System.getenv("REMOTE_BLE_LIVENESS_PROBE_MS")?.toLongOrNull()?.milliseconds
            ?: AgentConfig().livenessProbeInterval,
        scanConcurrency = System.getenv("REMOTE_BLE_SCAN_CONCURRENCY")
            ?.takeIf { it.isNotBlank() }
            ?.let(ScanConcurrencyMode::parse)
            ?: AgentConfig().scanConcurrency,
        // Strict parse: a typo'd value fails startup rather than silently taking the default,
        // because this switch changes an operator-visible failure mode.
        failFastOnDegradedWrites = System.getenv("REMOTE_BLE_WRITE_FAIL_FAST")
            ?.takeIf { it.isNotBlank() }
            ?.let {
                it.toBooleanStrictOrNull()
                    ?: error("REMOTE_BLE_WRITE_FAIL_FAST must be 'true' or 'false', got '$it'")
            }
            ?: AgentConfig().failFastOnDegradedWrites,
        simulationProfile = simulationProfile,
        writePolicy = writePolicy,
        tlsFront = tlsFront.front,
    )
    val app = startKoin { modules(agentModule(config)) }
    val server = app.koin.get<AgentWebSocketServer>()
    val registry = app.koin.get<PeripheralRegistry>()
    val backend = app.koin.get<BleBackend>()
    // `start()` suspends until the socket is genuinely bound (see AgentWebSocketServer.start), so
    // the desktop agent now fails here with a usable message instead of logging "listening on …"
    // and only then discovering, on a CIO worker, that it never bound.
    try {
        runBlocking { server.start() }
        tlsFront.afterBind()
    } catch (bind: AgentBindException) {
        server.stop()
        app.close()
        Logger.error(LogTags.AGENT) { "Cannot start: ${bind.message}. Is another agent already running?" }
        exitProcess(1)
    } catch (failure: Throwable) {
        server.stop()
        app.close()
        throw failure
    }
    app.koin.get<ConnectionWatcher>().start()

    val auth = if (config.authToken != null || config.namedCredentials.isNotEmpty()) "bearer-token required" else "no auth"
    // Warned rather than refused, so an existing short token keeps working; the phone agents,
    // which always listen on the network, refuse one outright.
    val shortSecrets = listOfNotNull(config.authToken, config.operatorToken) + config.namedCredentials.values
    if (shortSecrets.any { it.length < MIN_AGENT_TOKEN_LENGTH }) {
        Logger.warn(LogTags.AGENT) {
            "a configured token is shorter than $MIN_AGENT_TOKEN_LENGTH characters and can be guessed " +
                "from the network; use a long random one"
        }
    }
    val host = System.getProperty("os.name") ?: "jvm"
    val radio = if (simulationProfile == null) "Kable engine on $host" else "simulation profile (${simulationProfile.peripherals.size} peripherals)"
    val scheme = if (tlsFront.front != null) "wss" else "ws"
    Logger.info(LogTags.AGENT) { "RemoteBLE agent listening on $scheme://${config.bindHost}:${server.resolvedPort}/agent ($auth, exclusive peripherals, $radio)" }
    tlsFront.front?.identity?.let { identity ->
        // The value a client pins. Printed rather than the pairing URI, so the token stays out of logs.
        Logger.info(LogTags.AGENT) { "Agent identity: ${identity.fingerprint}" }
        // What a browser's warning shows for the https:// dashboard, to compare before accepting.
        Logger.info(LogTags.AGENT) { "Certificate SHA-256 (as browsers show it): ${identity.certificateSha256}" }
    }
    Logger.info(LogTags.AGENT) { "Ownership grace: lease ${config.leaseGrace}, transport ${config.transportGrace}" }
    Logger.info(LogTags.AGENT) {
        "Scan concurrency: ${config.scanConcurrency.name.lowercase()} (REMOTE_BLE_SCAN_CONCURRENCY)"
    }
    Logger.info(LogTags.AGENT) { "Liveness probe: every ${config.livenessProbeInterval}" }
    // Stated at startup because it is a workaround for a backend defect, not a neutral default:
    // an operator should be able to see from the log which behaviour this process has.
    if (simulationProfile == null) {
        Logger.info(LogTags.AGENT) {
            "Degraded-write fail-fast: ${if (config.failFastOnDegradedWrites) "on" else "off"} " +
                "(REMOTE_BLE_WRITE_FAIL_FAST)"
        }
    }
    Logger.info(LogTags.AGENT) { "Log level: ${logLevel?.name?.lowercase() ?: "off"}" }
    Logger.info(LogTags.AGENT) { "Status dashboard: ${if (tlsFront.front != null) "https" else "http"}://localhost:${server.resolvedPort}/" }
    if (cli.printPairing) {
        // The URI carries a token: the wrappers use a private output pipe to bypass their log.
        val host = pairingHost(config.bindHost, ::lanIPv4Address) ?: "127.0.0.1".also {
            Logger.warn(LogTags.AGENT) { "No default route to name a LAN address in the pairing; pass --bind <address> for one" }
        }
        try {
            printPairings(
                app.koin.get<ClientCredentials>().pairings(host, server.resolvedPort, tlsFront.front?.fingerprint)
                    .map { (principal, pairing) -> "Pairing${principal?.let { " ($it)" }.orEmpty()}: ${pairing.toUri()}" },
            )
        } catch (failure: java.io.IOException) {
            server.stop()
            app.close()
            Logger.error(LogTags.AGENT) { "Cannot print pairing to the requested output: ${failure.message}" }
            exitProcess(1)
        }
    }

    Runtime.getRuntime().addShutdownHook(
        Thread {
            Logger.info(LogTags.AGENT) { "Shutting down RemoteBLE agent..." }
            runCatchingNonCancellation {
                runBlocking {
                    registry.snapshot().filter { it.connected }.forEach { lease ->
                        runCatchingNonCancellation { backend.disconnect(DeviceHandle(lease.handle)) }
                    }
                }
            }
            server.stop()
        },
    )
    CountDownLatch(1).await()
}

internal data class Cli(
    val bindHost: String?,
    val port: Int,
    val simulationPath: String?,
    val tls: Boolean = false,
    val resetIdentity: Boolean = false,
    val printPairing: Boolean = false,
)

/**
 * Prepares the desktop TLS front without mutating the identity file. Opt-in
 * (`--tls` / `REMOTE_BLE_TLS=true`), because a loopback agent needs none; a LAN bind without it is
 * refused unless cleartext is chosen explicitly ([validateCleartext]). A reset applies whether or
 * not TLS is on, since an operator discarding a compromised key should not have to enable anything
 * to do it. The TLS loader runs after its public socket binds; cleartext resets run in [DesktopTls.afterBind].
 */
internal fun tlsFrontFor(
    cli: Cli,
    env: (String) -> String? = System::getenv,
): DesktopTls {
    val tls = tlsRequested(cli, env)
    val reset = cli.resetIdentity || strictFlag(env, "REMOTE_BLE_RESET_IDENTITY")
    val path = env("REMOTE_BLE_IDENTITY_FILE")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: AgentIdentityStore.defaultPath()
    return DesktopTls(
        front = if (tls) JsseTlsFront.withIdentityAfterBind { AgentIdentityStore.loadOrCreate(path, reset) } else null,
        afterBind = {
            if (!tls && reset && Files.deleteIfExists(path)) {
                Logger.info(LogTags.AGENT) { "agent identity reset: removed $path" }
            }
        },
    )
}

/** Prepared startup work; neither constructor nor fingerprint access mutates persistence. */
internal class DesktopTls(val front: JsseTlsFront?, val afterBind: () -> Unit)

/** Whether this run serves `wss://`: `--tls` or `REMOTE_BLE_TLS=true`. */
internal fun tlsRequested(cli: Cli, env: (String) -> String? = System::getenv): Boolean =
    cli.tls || strictFlag(env, "REMOTE_BLE_TLS")

/** Strict, like REMOTE_BLE_WRITE_FAIL_FAST: a typo fails startup instead of silently meaning false. */
private fun strictFlag(env: (String) -> String?, name: String): Boolean =
    env(name)?.takeIf { it.isNotBlank() }?.let {
        it.toBooleanStrictOrNull() ?: error("$name must be 'true' or 'false', got '$it'")
    } ?: false

internal fun parseCli(args: Array<String>): Cli {
    var bind: String? = null
    var port = AgentConfig.DEFAULT_PORT
    var simulation: String? = null
    var tls = false
    var resetIdentity = false
    var printPairing = false
    var index = 0
    if (args.firstOrNull()?.toIntOrNull() != null) {
        port = args[0].toInt()
        index = 1
    }
    while (index < args.size) {
        when (args[index]) {
            "--bind" -> bind = args.getOrNull(++index) ?: error("--bind requires an address")
            "--port" -> port = args.getOrNull(++index)?.toIntOrNull() ?: error("--port requires a valid port")
            "--simulate" -> simulation = args.getOrNull(++index)?.takeIf { it.isNotBlank() }
                ?: error("--simulate requires a profile path")
            "--tls" -> tls = true
            "--reset-identity" -> resetIdentity = true
            "--print-pairing" -> printPairing = true
            else -> error(
                "unknown argument ${args[index]}; supported: [port], --port, --bind, --simulate, --tls, --reset-identity, --print-pairing",
            )
        }
        index++
    }
    require(port in 1..65535) { "port must be between 1 and 65535" }
    return Cli(bind, port, simulation, tls, resetIdentity, printPairing)
}

/** Resolves a simulation profile before Koin/server startup, so malformed input never opens a port. */
internal fun readSimulationProfile(path: String): SimulationProfile = try {
    SimulationProfile.decode(Files.readString(Path.of(path)))
} catch (error: IllegalArgumentException) {
    throw error
} catch (error: Throwable) {
    throw IllegalArgumentException("cannot load simulation profile '$path': ${error.message}", error)
}

/** Resolved before Koin/server startup, like [readSimulationProfile]: malformed input never opens a port. */
internal fun readWritePolicy(path: String, knownPrincipals: Set<String>): WritePolicy = try {
    WritePolicy.decode(Files.readString(Path.of(path)), knownPrincipals)
} catch (error: IllegalArgumentException) {
    throw error
} catch (error: Throwable) {
    throw IllegalArgumentException("cannot load write policy '$path': ${error.message}", error)
}

/** Resolves the optional policy setting before Koin/server startup. */
internal fun loadWritePolicy(path: String?, knownPrincipals: Set<String>): WritePolicy = when {
    path == null -> WritePolicy.permissive()
    path.isBlank() -> {
        Logger.warn(LogTags.AGENT) {
            "REMOTE_BLE_POLICY_FILE is blank; treating it as unconfigured (write policy is permissive)"
        }
        WritePolicy.permissive()
    }
    else -> readWritePolicy(path, knownPrincipals)
}

// BIND-SECURITY-01: internal (not private) so MainTest.kt can exercise the policy directly.
internal fun validateBind(requested: String, hasCredential: Boolean, allowInsecureLan: Boolean): String {
    val address = runCatching { InetAddress.getByName(requested) }
        .getOrElse { error("invalid bind address $requested: ${it.message}") }
    require(!address.isMulticastAddress) { "refusing multicast bind address $requested" }
    if (!address.isLoopbackAddress && !hasCredential && !allowInsecureLan) {
        error("non-loopback bind requires REMOTE_BLE_TOKEN; set REMOTE_BLE_ALLOW_INSECURE_LAN=true only for local development")
    }
    if (!address.isLoopbackAddress && !hasCredential) {
        Logger.warn(LogTags.AGENT) { "starting unauthenticated non-loopback listener because insecure development override is enabled" }
    }
    return address.hostAddress
}

/**
 * TLS-PIN-05: a listener other devices can reach serves `wss://`, or cleartext only because the
 * operator said so with `REMOTE_BLE_ALLOW_CLEARTEXT_LAN=true`. Loopback stays cleartext: a tunnel
 * (`adb forward`, `iproxy`) or the TLS proxy recipe sits in front of it, and nothing crosses the
 * network. Separate from [validateBind]'s token rule, so each refusal names its own opt-in.
 */
internal fun validateCleartext(bindHost: String, tls: Boolean, allowCleartextLan: Boolean) {
    if (tls || InetAddress.getByName(bindHost).isLoopbackAddress) return
    check(allowCleartextLan) {
        "a non-loopback bind ($bindHost) would serve cleartext ws://: pass --tls (REMOTE_BLE_TLS=true), or set " +
            "REMOTE_BLE_ALLOW_CLEARTEXT_LAN=true to keep cleartext; see docs/migrate-to-0.14.0.md"
    }
    Logger.warn(LogTags.AGENT) {
        "serving cleartext ws:// on $bindHost (REMOTE_BLE_ALLOW_CLEARTEXT_LAN): the token, advertisements and GATT values cross the network readable"
    }
}

/** Parses `principal=secret,other=secret`; names are never written to the log. */
private fun parseNamedCredentials(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return raw.split(',').associate { item ->
        val separator = item.indexOf('=')
        require(separator > 0 && separator < item.length - 1) {
            "REMOTE_BLE_TOKENS entries must use principal=secret"
        }
        item.substring(0, separator) to item.substring(separator + 1)
    }.also { parsed ->
        require(parsed.size == raw.split(',').size) { "REMOTE_BLE_TOKENS contains duplicate principals" }
    }
}

private fun parseLogLevel(raw: String?): LogLevel? = when (raw?.lowercase()) {
    "trace" -> LogLevel.TRACE
    "debug" -> LogLevel.DEBUG
    "info" -> LogLevel.INFO
    "warn" -> LogLevel.WARN
    "error" -> LogLevel.ERROR
    "off" -> null
    else -> LogLevel.INFO
}

/** The macOS wrappers supply a private FIFO so bearer URIs bypass their stdout log. */
internal fun printPairings(lines: List<String>, output: String? = System.getenv("REMOTE_BLE_PAIRING_OUTPUT")) {
    if (output == null) lines.forEach(::println)
    // Never CREATE: if the wrapper has retired its FIFO, do not leave a regular secret file.
    else Files.newBufferedWriter(Path.of(output), StandardOpenOption.WRITE).use { writer ->
        lines.forEach { writer.write(it); writer.newLine() }
    }
}
