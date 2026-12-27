# Changelog

All notable changes to this project are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

The **wire protocol** version is tracked separately from the library version — it
is a distinct compatibility contract for agent/client implementers. Current wire
protocol version: **1**.

> This repository was private prior to 0.10.0, and its tag/GitHub Release history begins there —
> `v0.10.0` is the first tag this repository has ever pushed. Entries below for 0.7.0 through 0.9.1
> are retained development history, not links to a GitHub release: **0.7.0 and 0.8.0** have real,
> independently verifiable artifacts on Maven Central (linked from their version headers); **0.8.1
> through 0.9.1** were agent-binary-only releases with no corresponding public artifact anywhere,
> so their version headers are plain text.

## [Unreleased]

## [0.17.0] - 2026-12-27

> A security release, and a minor one because it can break a client. **Both agents now refuse, with
> `403 Forbidden`, any WebSocket upgrade that carries an `Origin` header, with or without a valid
> token.**
>
> - **Not affected:** apps that connect through the client SDK; the HTTP clients it provides send no
>   `Origin`.
> - **Affected:** anything that runs in a browser engine (web pages, WebViews, Electron), and a client
>   of your own on a WebSocket library that adds `Origin` by default, as React Native and Starscream
>   do.
> - **What to do:** make that client connect without an `Origin` header before you update the agent.
>   One that cannot leave it out, such as a web page, can no longer connect directly: no agent option
>   allows an `Origin`.
>
> Phone agents also refuse a client or operator token shorter than 16 characters, so a phone set up
> with a short one needs a new token and its clients have to pair again.
>
> Reconnecting is fixed: a client with translated handles, such as an Apple app on an Android, Linux
> or simulated agent, can connect again to a device it scanned earlier without another scan, on the
> same connection or a new one, until the agent restarts. The wire protocol (version **1**) is
> unchanged.

### Added

- **`BleBackend.knownHandles()`.** A backend with a fixed or remembered set of devices can name
  their handles, and the agent then recognises a translated handle that a client kept from an
  earlier connection, even one before the agent restarted. It defaults to none, which leaves
  existing backends as they were. The simulated backend implements it.
- **A saved handle works on a new connection.** Both agents remember the last 4096 devices they
  scanned for translating clients, so a relaunched or reconnected app connects to a device it saw
  earlier without scanning again. An agent restart clears the memory.

### Security

- **`agent-rs`: one write could abort the agent.** A `write` or descriptor write whose value
  declared a huge length in its CBOR header made the agent reserve that much memory before reading
  it, and a 9-byte header aborted the process for every client. The reservation is now capped; a
  frame like that is refused as undecodable.
- **Both agents refuse WebSocket upgrades from a web page.** Browsers let any page open a
  WebSocket to a loopback agent, and on one without a token nothing stopped that page scanning,
  connecting and writing. An upgrade that carries an `Origin` header is now refused with `403`,
  with or without a token. The SDK's clients send none; a client built on a library that adds one
  by default (Starscream and React Native do) has to turn that off.
- **The failed-auth limiter now limits.** It was asked only after a wrong credential, so a peer
  over its budget got `429` for wrong guesses and still got in with the right one. Both agents now
  ask it first, on the client upgrade, the operator header and the dashboard. While a peer, or the
  agent as a whole, is over its budget, even the right credential gets `429` until the window
  passes; sessions already open are unaffected. The agent-wide budget does not bind loopback
  peers, so guesses from the network cannot lock out the clients on the agent's own host.
- **The Kotlin agent no longer trusts a peer's reverse-DNS name.** It identified a cleartext peer
  by the name its address resolved to, which the network controls, so a LAN host named `127.lan`
  passed the dashboard's loopback-only gate. It now uses the peer's IP address.
- **Phone agents require a strong token.** They accepted any non-blank token, so a PIN-length one
  could be guessed from the same Wi-Fi. They now start with a random 122-bit token, offer
  **Generate token**, and refuse a client or operator token shorter than 16 characters. The desktop
  agents keep accepting a short token but warn about it at startup.
- **A notification stream could reach the next holder's client.** After a client's link dropped
  and its lease passed to another client, its old stream could carry the new holder's
  notifications (Kable re-subscribes on reconnect; on BlueZ, btleplug's stream outlives the link).
  Both agents now end a stream once its client no longer holds the device, and `agent-rs` also
  ends a device's streams on an explicit disconnect.
- **The client SDK no longer crashes on an undecodable frame.** A frame the client could not decode
  (from a newer agent using an error kind or event the client predates, or from a hostile one)
  escaped the session uncaught, which ended the app on Android and iOS and wedged the session on
  the JVM. It is now logged and dropped; a dropped reply fails its request by timeout.
- **CI.** Every action is pinned to a full commit SHA and the gitleaks image to a digest, no
  checkout leaves its token in `.git/config`, ref names reach scripts through the environment
  rather than being pasted into them, the Gradle wrapper jar is validated and its distribution
  checksummed, and Dependabot moves the action pins forward.

### Fixed

- **A client with translated handles could not reconnect without another scan.** The Kotlin agent
  forgot what a synthesized handle stood for as soon as its peripheral dropped or disconnected, so
  an Apple client of an Android, Linux or simulated agent that connected again got
  `UNKNOWN_DEVICE`. The mapping now lasts as long as the connection. `agent-rs` forgot it too, on
  an explicit disconnect, and usually relearned it from the event it then sent.
- **A client's first command could overtake its hello.** The agent then served it without handle
  translation, so an app that connected to a saved handle as soon as the link was up could get
  `UNKNOWN_DEVICE`. The session now holds commands back until the hello is sent.
- **A long scan could cut a translating client off from a device it was using.** Both agents keep
  4096 handles per connection and dropped the first ones seen, in use or not. They now drop the one
  used longest ago.
- **`agent-rs`: a resumed lease is told when its link drops.** A client that reconnected within
  the transport grace resumes its lease without reconnecting the radio, and the agent went on
  reporting that device's unsolicited drop to the connection that had gone. The resuming
  connection now takes over the device's events.

## [0.16.1] - 2026-12-18

> A patch release. An `agent-core` server on Kotlin/Native can listen again on its port as soon as
> it stops, and the demo apps report a failed connect and remember the agent address. The client
> SDK, its API and the wire protocol (version **1**) are unchanged, and `agent-rs` is unchanged
> apart from its version.

### Fixed

- **The demo apps waited forever when a connect failed.** If another client held the peripheral
  (`PERIPHERAL_BUSY`), or a connect failed for any other reason, `android-client` and `ios-client`
  stayed on "Discovering services…". The device screen now says why: for a busy peripheral it
  names the holder and says to try again when it is free; otherwise it gives the reason and says
  to scan again.
- **The demo apps forgot the agent address.** Every launch reset it to the default. The shared
  `:client-ui` now remembers the last address you entered or paired with (SharedPreferences on
  Android, `NSUserDefaults` on iOS). The auth token is still never stored.
- **An embedded agent could not restart on its port for about 30 s.** On Kotlin/Native, stopping
  an `agent-core` server that had served a client and starting it again on the same port failed
  with `AgentBindException` ("Address already in use"), with nothing listening, until the closed
  connections left TIME_WAIT. The listener now binds with `SO_REUSEADDR`, as JVM listeners
  already did; a port held by a live listener is still refused.

## [0.16.0] - 2026-12-15

> A minor release that publishes the agent's radio-independent half as `agent-core`, so another
> process can serve the RemoteBLE protocol over a `BleBackend` of its own, and patches `agent-rs`
> for three `serde_json` advisories. The client SDK, its API and the wire protocol (version **1**)
> are unchanged. 0.15.1 never reached Maven Central, so Central goes from 0.15.0 to 0.16.0; 0.15.1's
> fixes were agent-only, shipped in its GitHub Release, and are included here.

### Added

- **`agent-core`: the agent as a library.** The radio-independent half of the agent — the WebSocket
  server, the op handler, leases, handle translation, write policy, scan arbitration, the status
  dashboard, `SimulatedBleBackend` and the `BleBackend` seam — is now its own module, published as
  `dev.warsha.remoteble:agent-core`. It has no Kable, Koin or UI dependency and also targets
  `macosArm64`, so another process can host a RemoteBLE endpoint over a `BleBackend` of its own.
  See [Embedding the agent](docs/agent.md#embedding-the-agent--agent-core).
- **`bleError` is public**, so a backend outside the agent fails ops the way the bundled ones do.
- **`AgentWebSocketServer` takes `lanAddress` and `pairingQrSvg`.** Both were read from the platform
  inside the server; `agent-core` leaves both to its host. The stock agents pass the same
  implementations as before.

### Changed

- **`:agent` builds on `:agent-core`.** Its behaviour, binaries and command line are unchanged. The
  classes that moved keep their package, `dev.warsha.remoteble.agent`. A few declarations `:agent`
  needs across the module boundary are public but marked `@InternalRemoteBleAgentApi`; they are not
  a supported API.
- **`AgentWebSocketServer`'s `backend` is required.** It defaulted to `FakeAgentBackend`, the canned
  test agent, so a host that left it out served fake devices to real clients. Tests that relied on
  the default now pass `backend = FakeAgentBackend()`.
- **`BleBackend.isConnected` has no default.** It returned `false`, which `ConnectionWatcher` reads as a
  drop, so a backend that left it out lost every connection within a second. Both bundled backends
  already answered it.

### Fixed

- **Starting an agent server no longer takes over the process's SIGINT and SIGTERM.** On Kotlin/Native,
  Ktor's engine installs handlers that stop only the server, so a macOS process embedding the agent
  stopped ending on either signal. The server now puts the host's handlers back. The JVM agent was
  never affected.

### Security

- **`agent-rs`: `serde_json` 1.0.157.** 1.0.150 is affected by RUSTSEC-2026-0649 (`RawValue` from a
  map skips JSON validation), RUSTSEC-2026-0650 (parsing a `Value` from untrusted input can
  overflow the stack) and RUSTSEC-2026-0659 (a `bool` map key can produce a non-UTF-8 error
  message). No other Rust dependency changes.
- **FreeMarker in Kover's coverage report raised to 2.3.35.** Kover's HTML report pulled FreeMarker
  2.3.32 onto the build classpath through IntelliJ's coverage reporter, inside GHSA-27j2-h3m2-8237
  (critical, template path traversal). No Kover release moves past it, so the root build script pins
  it. Build tooling only; no published artifact carries it.
- **Guava in AGP's tooling raised to 33.7.2-jre.** AGP brought 33.4.0-jre onto the plugin classpath and
  into every Android module's lint, inside GHSA-xxph-c9ww-hj94 (high, unbounded allocation on
  deserialization). Build tooling only; no module depends on Guava and no published artifact
  carries it.

## [0.15.1] - 2026-11-02

> A patch release for both agents: a quick reconnect is no longer refused as a duplicate session,
> and the Rust agent picks up TLS and runtime security fixes. The client SDK, its API and the wire
> protocol (version **1**) are unchanged.
>
> **Not on Maven Central.** The tag and GitHub Release were published, but the manual Central
> publish was never run, so Central has 0.15.0 and then 0.16.0. Nothing is lost: 0.15.1 changed
> only the agents, which ship through the GitHub Release.

### Fixed

- **A quick reconnect is no longer refused as a duplicate session (#12).** A client that closed one
  session and opened the next with the same stable client ID could reach the JVM agent's
  duplicate-session check before the agent had processed the old close, and was refused with
  `REMOTE_BLE_DUPLICATE_SESSION`. On a loaded two-core host this showed up as a handshake that never
  completed (`TRANSPORT_LOST` in `remote-ble-tools`). The agent now waits up to two seconds for the
  previous session to end; a socket that stays live is still refused.
- **The Rust agent had the same race and now has the same fix.** It refused the quick reconnect
  with HTTP `409 REMOTE_BLE_DUPLICATE_SESSION` during the handshake, every time in an in-memory
  test, because it releases a session only after tearing the old socket down. It now reads the
  upgrade request before the handshake, waits up to two seconds for the previous session to end,
  and only then answers it, over TLS too. A socket that stays live is still refused with `409`.

### Security

- **Rust agent: rustls 0.23.46, rustls-webpki 0.103.16 and tokio 1.54.1** for RUSTSEC-2026-0346,
  -0347, -0348, -0349, -0382 and -0386.

## [0.15.0] - 2026-10-06

> Scan results carry more of what the agent's radio received, through one new backend-level
> capability, `scan.fields`, gated so 0.14 clients and 0.15 agents work together in both directions.
> The wire protocol version is unchanged at **1**. See
> [`docs/migrate-to-0.15.0.md`](docs/migrate-to-0.15.0.md).

### Added

- **`scan.fields`: service data, Tx power, connectability and the platform's name in scan results.**
  A backend-level capability carrying four new `AdvertisementDto` fields, gated like `lease.holder`
  so a client that does not negotiate it receives the v1 advertisement unchanged. Every SDK session
  offers it, and `RemoteAdvertisement` maps the fields onto Kable's `serviceData(uuid)`, `txPower`,
  `isConnectable` and `peripheralName`. Both agents advertise it; what each platform reports is in
  [`docs/agent-conformance-spec.md`](docs/agent-conformance-spec.md) §5.6. Simulation profiles take
  `serviceData`, `manufacturerData`, `txPower` and `connectable`. Closes #63.

### Changed

- **`agent-rs` uses btleplug 0.13.4** (from 0.11.8). On macOS it now reports Tx power, which 0.11
  never read from CoreBluetooth, and names a device by its advertised name, or the remembered name
  when it advertises none, instead of joining both as `Cached [Advertised]`. It also takes btleplug's
  fixes for CoreBluetooth operations that could hang or panic: failed discovery, refused
  subscriptions, concurrent connects, and services that change. A write the device rejects now
  fails with `WRITE_FAILED` on macOS instead of timing out, and no longer stops later writes on
  the connection completing.

### Fixed

- The Kotlin agent sends manufacturer data. The field has been in the protocol since 0.8.x and
  `agent-rs` filled it, but the Kotlin backend left it empty; Android now reads every entry from the
  raw advertising record.
- `RemoteAdvertisement.manufacturerData` returns the first entry the agent sent instead of `null`.
- The Android agent opens as a single screen. An intent that did not match the task's root, such as
  an explicit launch from a shortcut, Android Studio or `adb`, stacked a second screen that showed
  "Stopped" while the first one's agent kept serving.

## [0.14.2] - 2026-10-05

> **The 0.14 release on Maven Central.** 0.14.0 and 0.14.1 were tagged, and their GitHub Releases
> and container images published, but neither reached Maven Central: final reviews found fixes
> first. Everything in 0.14.0 and 0.14.1 applies, including 0.14.1's switch of the JVM client to
> Ktor's OkHttp engine; see [`docs/migrate-to-0.14.0.md`](docs/migrate-to-0.14.0.md). The wire
> protocol version is unchanged at **1**.

### Fixed

- Desktop agents reserve their actual listening socket before creating or resetting a TLS identity;
  refused startup preserves existing client pins, including cleartext resets.
- The mobile agent's pairing and encryption display use the retained running configuration after
  Activity recreation, including the active port, bearer token, and TLS fingerprint.
- Accepting a replacement pairing disconnects the old peripheral, clears discoveries, cancels pending
  connections, and finishes old-session teardown before connecting to the replacement agent.
- The macOS agent wrappers send `--print-pairing` output through a private pipe to the caller,
  keeping credential-bearing pairing URIs out of `agent.log`.
- Pairing validation rejects IPv6 literals with an embedded IPv4 address before trailing `::`.
- Cancelling client connection replacement cannot interrupt old-session retirement or leave its
  SDK child scope running; transport-close failures also finish session cleanup.
- Client pairing credentials retain their exact contents, including leading and trailing spaces,
  when passed to the transport and compared for session reuse.
- Leaving the Android client closes its agent session. AndroidX cancels `viewModelScope` before
  `onCleared`, so the teardown the client launched there never ran.

## [0.14.1] - 2026-10-04

> Tagged, with a GitHub Release and container image, but **not published to Maven Central**: a
> second review found the 0.14.2 fixes first. Use 0.14.2, which carries everything below.
>
> **One dependency change:** the JVM client artifact uses Ktor's OkHttp engine instead of CIO, whose
> TLS client corrupts its own buffers (first entry below).

### Fixed

- **The JVM client no longer uses Ktor CIO for TLS.** CIO's TLS client corrupts its own buffers
  under ordinary use: in a loop of fresh pinned connections about one in 150 failed its handshake
  with `NullPointerException`s and negative array lengths inside kotlinx-io, on Ktor 3.5.1 and
  3.6.0 alike, and corruption before encryption could as well have reached the data. With retries
  on, it looked like a slow connect; with them off, a connection that never came up (the
  intermittent TLS-PIN-02 failure seen on CI). `pinnedWebSocketHttpClient` and
  `defaultWebSocketHttpClient` on the JVM now use OkHttp, sharing Android's implementation: none
  in 7,500 fresh connections failed. The JVM artifact depends on `ktor-client-okhttp` instead of
  `ktor-client-cio`, and negotiates TLS 1.3 where it used to stop at 1.2. Plain `ws://` over CIO
  was never affected.
- **A phone agent's dashboard pairs clients encrypted.** The Android and iOS agents started their TLS
  front without the separate fingerprint setting, so the dashboard's pairing code (`/api/pairing`)
  offered a `ws://` link marked unencrypted for an agent serving only `wss://`, and a client that
  scanned it could not connect. The front now carries its own fingerprint, so the two cannot be
  configured apart. The in-app pairing code was unaffected.
- **The client says why it could not connect.** A pinned client whose agent changed identity waited
  out a 15 s timeout and reported only that; it now stops at once and says to pair again. A `wss://`
  address typed by hand, which no pin covers, gets the same advice, and a session that gave up is no
  longer reused by the next scan.
- **One failed TLS connection no longer risks the whole agent.** The JVM and Android TLS front let any
  failure other than an I/O error escape, which on Android ends the process; it now drops that
  connection.
- **`AgentPairing.parse` is stricter about what it accepts.** An unescaped character outside the
  Basic Multilingual Plane is no longer split into two replacement characters, and only well-formed
  IPv6 addresses are accepted as hosts.
- **`agent-rs --print-pairing` prints the port it bound**, after binding: `--port 0` printed port 0.
- **A refused start leaves the identity alone.** The JVM agent reset or created its identity before
  checking the bind, so `--reset-identity` on a start that was then refused still broke every paired
  client. The Rust agent already checked first.

## [0.14.0] - 2026-10-04

> **Not published to Maven Central; use 0.14.1.** The tag, GitHub Release and GHCR image exist.
>
> An encryption release: every agent can serve `wss://` behind its own self-signed identity,
> clients pin its fingerprint, and a `remoteble://` pairing link or QR code hands a client the
> address, token and fingerprint at once (#39). Encryption is the default wherever the network can
> reach an agent. The wire protocol version is unchanged at **1**.
>
> **One breaking default:** a desktop agent bound to a non-loopback address without `--tls` now
> refuses to start unless `REMOTE_BLE_ALLOW_CLEARTEXT_LAN=true` says cleartext is intended —
> see [`docs/migrate-to-0.14.0.md`](docs/migrate-to-0.14.0.md).
>
> This is a **minor** release: `:protocol` and `:client-sdk` gain public API.

### Added

- **Built-in TLS with a pinned identity, on every agent.** An agent can serve `wss://` itself, with no
  proxy or certificate authority: it creates a long-lived ECDSA P-256 key and a self-signed
  certificate, and clients pin `sha256:<hex>` of the key's SPKI. The JVM agent and `agent-rs` take
  `--tls` (`REMOTE_BLE_TLS=true`) and share one identity file; the Android and iOS agent apps have an
  **Encrypt connections (wss://)** switch, keep the key in Android Keystore or the Keychain, show the
  fingerprint, and offer a confirmed **New identity**. A reset (`--reset-identity`) breaks every
  pinned client until it pairs again, and so does reinstalling a phone agent. Every agent offers only
  AEAD cipher suites (AES-GCM, ChaCha20-Poly1305). See
  [#39](https://github.com/Yahia-Mohammad/remote-ble/issues/39) and
  [the design record](docs/proposals/agent-transport-encryption.md).
- **`pinnedWebSocketHttpClient(fingerprint)` in `client-sdk`, on every target.** It trusts exactly the
  pinned key (JVM: CIO; Android: OkHttp; iOS and macOS: NSURLSession), and a different key fails
  inside the TLS handshake with `AgentIdentityMismatchException`, before the bearer token is sent. The
  transport treats that as terminal: `GAVE_UP` at once, no retry. `:protocol` adds `AgentFingerprint`
  (`sha256:<hex>`, parsed and printed) and `AGENT_TLS_SERVER_NAME`.
- **`./gradlew :e2e-runner:pinRun`**, a hardware check for an agent serving `wss://`: the pinned
  client connects and scans, and a wrong pin must be refused at once. It also takes a pairing URI.
- **Agent pairing:** `remoteble://<host>:<port>?token=…&fp=sha256:…` carries everything a client needs.
  `:protocol` adds `AgentPairing` (strict parse, `toUri`, a `toString` without the token), and
  `client-sdk` adds `pairingWebSocketHttpClient(pairing)`, pinned whenever the pairing carries a
  fingerprint. The desktop agents print it with `--print-pairing`; the phone agents show it as a QR
  code behind **Show pairing code**, and so does the JVM agent's dashboard. The sample client apps
  open `remoteble://` links, so a phone's camera pairs them from the QR code, and take a pasted link,
  asking before either replaces the current agent.

- **Show/Hide on the agent app's token fields, and Copy token while the agent runs.** A token must
  match on every client character for character, and a typo behind the mask surfaced only as an
  unexplained 401. The copied value is flagged sensitive on Android, so the system clipboard preview
  masks it — see [#34](https://github.com/Yahia-Mohammad/remote-ble/issues/34).

### Changed

- **Breaking: a desktop agent bound to a non-loopback address refuses cleartext.** Without `--tls`
  (`REMOTE_BLE_TLS=true`), the JVM agent and `agent-rs` stop at startup naming the two ways out:
  encrypt, or set `REMOTE_BLE_ALLOW_CLEARTEXT_LAN=true` to keep `ws://` on a trusted network.
  Loopback is unchanged. See [migrate-to-0.14.0.md](docs/migrate-to-0.14.0.md).
- **The `agent-rs` container serves `wss://`** (`REMOTE_BLE_TLS=true`), with its identity on the
  `/var/lib/remoteble` volume.
- **The phone agents start with Encrypt connections on**, and remember when it is switched off.
- **The Kotlin agents show the certificate's SHA-256** as browsers display it, to check the
  `https://` dashboard's first-visit warning against.
- **`run-agent.sh` and `run-agent-rs.sh` pass arguments after the port to the agent**, so
  `agent/run-agent.sh 8080 --tls --print-pairing` works through the macOS app wrapper.

### Fixed

- **The Android agent is reachable over the LAN on Android 17.** API 37 makes local-network traffic
  depend on `ACCESS_LOCAL_NETWORK`, a runtime permission; without it the listener bound but no other
  device on the Wi-Fi could complete a TCP handshake, which read as an agent that was not running.
  The app now requests it with the Bluetooth permissions, and if it is denied says so and shows no
  unreachable LAN address. Start is not gated on it, since loopback and `adb forward` still work —
  see [#33](https://github.com/Yahia-Mohammad/remote-ble/issues/33).
- **`client-sdk` consumers on the JVM and Android compile without declaring Ktor themselves.** The
  SDK's API names `io.ktor.client.HttpClient` (every client factory, the transport's constructor) and
  kotlinx-coroutines types throughout, but published both with `runtime` scope. A consumer calling
  `defaultWebSocketHttpClient()` failed with "Cannot access class 'io.ktor.client.HttpClient'"
  unless it added `ktor-client-core` itself. Both are now `compile` dependencies. Apple consumers were
  unaffected: Kotlin/Native resolves a library's full dependency closure at compile time.
- **The Android client reaches agents on the Wi-Fi on Android 17.** API 37 gates connections to the
  local network behind the runtime `ACCESS_LOCAL_NETWORK` permission, which the client never asked
  for, so a paired agent on the LAN sat at "Connecting to agent…" forever. It now requests it, and
  if it is denied says so with a shortcut to the app's settings. Apps built on the SDK need the same
  permission; see [client-sdk.md](docs/client-sdk.md).
- **The Android and iOS clients mask the agent's token**, with a Show control, as the agent apps do.
  A pairing link fills it in, so it no longer sits readable on screen.
- **The macOS menu-bar item turns green when the agent is up.** It polled the dashboard without the
  operator credential every dashboard route has needed since 0.9.0, so it stayed 🟡 whatever the
  agent's state. It now sends `REMOTE_BLE_OPERATOR_TOKEN` when one is set, shows the agent as
  running without it, and polls `https://` when the agent serves `--tls`.

## [0.13.0] - 2026-09-29

> A reach release for the **client SDK**: it now runs on macOS, it no longer forces Android
> consumers onto the newest compileSdk, and a plain `ws://` agent works from an Android app with no
> network security config. The wire protocol version is unchanged at **1**.
>
> **One behaviour change, and only where nothing could have worked:** when the platform refuses a
> cleartext connection, `WebSocketAgentTransport` now goes `GAVE_UP` at once and `connect()` throws
> `CleartextTrafficNotPermittedException`, instead of retrying a refusal that can never succeed —
> see [`docs/migrate-to-0.13.0.md`](docs/migrate-to-0.13.0.md).
>
> This is a **minor** release: it adds targets and public API.

### Added

- **macOS client.** `log`, `protocol` and `client-sdk` publish `macosArm64` klibs (Apple Silicon;
  no Intel target, matching the absence of `iosX64`). The Apple actuals moved from `iosMain` to
  `appleMain`, so iOS and macOS share one implementation: Ktor's Darwin engine, Kable's `Uuid`
  identifier and the characteristic-equality workaround. The commonTest suites now run on
  `macosArm64` in CI, and a native macOS executable was driven through a scan, connect, two reads,
  a write and a notification against the simulated agent — see
  [#22](https://github.com/Yahia-Mohammad/remote-ble/issues/22).
- **`cioWebSocketHttpClient()`** (Android) — a WebSocket client on Ktor's CIO engine, whose plain
  sockets Android's cleartext policy does not govern. Pass it to `WebSocketAgentTransport` to reach
  a `ws://` agent from an app that has not opted into cleartext. CIO's TLS stops at 1.2, so keep
  the default client for `wss://` behind a TLS 1.3-only proxy.
- **`CleartextTrafficNotPermittedException`** — what `connect()` now throws when the platform
  refuses a cleartext connection, carrying the URL and a message that names the three fixes.
- **A macOS agent app bundle** among the release assets: `remoteble-agent-rs-macos-universal.app.zip`
  holds the same signed `RemoteBleAgentRs.app` that `run-agent-rs.sh` assembles, as one universal
  binary, since a bare macOS binary cannot hold Bluetooth permission.

### Changed

- **The Android AARs declare `minCompileSdk` 36, not 37.** AGP wrote the library's own compileSdk
  there because nothing set it, so 0.12.0 made every consumer compile against API 37. 36 is the real
  floor: Kable depends on `androidx.core` 1.18, whose AAR already requires it. The Android consumer
  gate now compiles at 36 and runs `checkDebugAarMetadata`, which is where the metadata is read —
  see [#24](https://github.com/Yahia-Mohammad/remote-ble/issues/24).
- **A cleartext refusal is no longer retried.** OkHttp, the Android default engine, enforces the
  app's network security policy, which forbids `ws://` from targetSdk 28. The refusal used to fold
  into the reconnect loop and look like an unreachable agent retried forever; it now logs at ERROR,
  sets `GAVE_UP`, fires `ReconnectPolicy.onGaveUp`, and throws from `connect()` — see
  [#23](https://github.com/Yahia-Mohammad/remote-ble/issues/23).
- **macOS agent bundle identifiers moved to `dev.warsha.*`**, matching the packages and Maven group.
  The agent's macOS Bluetooth grant is keyed on the identifier, so the first launch after upgrading
  prompts again; that is expected.

### Fixed

- **`./gradlew :agent:jvmRun --args="--simulate agent/simulation/sim-hrm.json"` works as
  documented.** The task ran in `agent/`, so a profile or policy path written relative to the
  repository root failed with `NoSuchFileException`; it now runs from the root.

### Security

- **netty in AGP's test tooling raised to 4.1.138.Final.** AGP's Unified Test Platform pulled
  netty 4.1.93 and 4.1.110 through `grpc-netty`, both inside GHSA-c4c3-7fpv-j4q5 (critical) and
  four high advisories fixed in 4.1.137. It is host-side instrumented-test tooling that never
  ships in an APK or a published artifact, so no consumer was exposed; the pin removes it from the
  scanned dependency graph.

## [0.12.0] - 2026-08-18

> A correctness release for **simulated agents** and a diagnosability release for everything else.
> The wire protocol version is unchanged at **1**: no op, event, capability string or
> `@SerialName` moved, and the agent's own identifier format is never sent — only the client
> declares one.
>
> **One consumer-visible behaviour change, and only against a simulated agent:**
> `advertisement.device` no longer always equals the profile `id`, because a client whose platform
> identifier cannot hold an arbitrary string is now handed a synthesized handle it can parse. Match
> on `advertisement.name` or a service UUID instead of a literal id — see
> [`docs/migrate-to-0.12.0.md`](docs/migrate-to-0.12.0.md). Code that talks to a real radio is
> unaffected.
>
> This is a **minor**, not a patch, release: it adds public API (`AgentWebSocketServer.resolvedPort`,
> `BleBackend.handleFormat`) that an out-of-tree backend or embedder can see.

### Added

- **`AgentWebSocketServer.resolvedPort`** — the port the server actually bound. Equal to the
  requested port unless that was `0`, in which case the OS chooses one during the bind and this is
  the only way to learn it. Binding `0` and reading this back is the race-free way to take a free
  port: probing for one first (`ServerSocket(0)`, note the port, close it, bind it) leaves a window
  in which anything on the host — including the same process's outbound sockets, drawn from the same
  ephemeral range — can take the port and turn the bind into an `AgentBindException`.

- **A diagnostic for a connection that never handshakes.** The agent now warns on teardown when a
  connection ended without ever delivering a `ClientHello`, naming the connection id and peer.
  Previously the only trace was a `client connected` line with no `handshake` line after it, which
  is not something anyone finds without already suspecting it — see
  [#12](https://github.com/Yahia-Mohammad/remote-ble/issues/12).

### Fixed

- **A simulated agent declared the host radio's handle format instead of its own.** Under
  `--simulate` there is no radio: handles are the profile's declared `id` strings. The agent
  nevertheless reported `agentIdentifierFormat()`, so on a host whose format matched the client's
  (a macOS dev box against an Apple or JVM client, say) `HandleTranslator` saw client == agent,
  skipped the rewrite, and handed the client a handle no platform parser accepts — every access of
  `.identifier` threw `RemoteIdentifierUnavailableException`. The shared `:client-ui` reads it for
  every sighting (`DiscoveredDevice.from`), so an Apple-format client scanning a simulated agent
  hit this on its scan screen. Handle format is now a property of whatever mints the handles:
  `BleBackend.handleFormat` defaults to the radio format, `SimulatedBleBackend` overrides it to
  `STRING`, and `BleAgent` derives `agentFormat` from the backend so the two cannot drift.

  Consumer-visible for simulated agents only: `advertisement.device` no longer always equals the
  profile `id`, because a UUID/MAC client now receives the synthesized handle it can parse. Match
  on `advertisement.name` or a service UUID instead — [`docs/simulation.md`](docs/simulation.md)
  gains a per-platform table. No wire-protocol change: the agent's own format is never sent — only
  the client declares one, in `ClientHello.identifierFormat`, and this decides whether the agent
  rewrites a handle before putting it on the wire.
- **The agent wrote raw NUL bytes into its log.** An ownership key joins principal and client id
  with `\u0000`, and three lease log sites interpolated one directly, so `agent.log` was a binary
  file: `file` reports `data`, and `grep` silently reports no match for strings that are plainly
  present. Owners now render as `principal/clientId` at every lease log site. Found while
  investigating [#12](https://github.com/Yahia-Mohammad/remote-ble/issues/12); the ownership key
  itself is unchanged, so nothing on the wire or in lease behaviour moves.

- **The client SDK reported a handshake it had not sent.** `sendHello` logged `hello sent`
  unconditionally and put the real failure at `debug`. Its own justification for ignoring a failure
  — that the transport drop path would fire and a reconnect would re-handshake — holds only if the
  socket is dead, but any throwable from `send` is wrapped as a transport failure, so a send can
  fail on a live socket. The session then waits for a `ServerHello` nobody will send, with
  `capabilities` null and readiness stuck at `NEGOTIATING`, while the log says otherwise. The
  failure is now a warning that says the session will not retry, and success is reported only when
  the frame actually went out.

## [0.11.0] - 2026-08-10

> Readiness work for clients whose **processes are short-lived** — a CLI, a script, a coding agent
> running one command per process. The wire protocol version is unchanged at **1** and no existing
> `@SerialName` discriminator moved; the additions are one new op (`agent.status`) with its result
> payload and capability string, plus one capability-gated additive field (`AgentError.holder`
> behind `lease.holder`), gated so they reach only clients that negotiate them. This release
> also adds a capability-gated per-principal write policy. `agent-rs`
> also begins advertising and emitting capabilities and events that already existed (`slots`,
> `scan.batch`, and their `SlotState` / `ScanResultBatch` events).
>
> **No source change is required of a client.** Two *agent* defaults move, though — `transportGrace`
> 10 s → 120 s and the slot cap from 4-per-session to 8-agent-wide — and the second changes what is
> counted, not just the number. Upgrade guidance is in
> [`docs/migrate-to-0.11.0.md`](docs/migrate-to-0.11.0.md).
>
> This is a **minor**, not a patch, release: it adds three capability strings, an op, public DTOs,
> and a new `ErrorKind` member (`POLICY_DENIED`) that an exhaustive `when` in a consumer would not
> have covered.

### Added

- **`agent.status`: a status contract that works remotely, on every reference agent.** A new
  capability-gated op returning the agent's identity, uptime, effective ownership settings, slot
  occupancy and leases — over the same authenticated session as every other op. The existing
  `/api/state` could not serve this: it is loopback-gated plaintext HTTP whose JSON is a dashboard
  feed rather than a compatibility surface, and `agent-rs` runs no HTTP server at all, so a status
  command built on it would work against localhost on one of three agents.

  Disclosure is scoped to the caller. An ordinary caller sees the leases its own session key holds
  plus an aggregate count of everything else — enough to answer "can I connect?" without naming
  another tenant. A caller presenting the agent's **operator** credential on the upgrade
  (`X-RemoteBle-Operator: Bearer …`) sees every lease and its holder, under the same policy
  `PERIPHERAL_BUSY` already uses. A missing or wrong operator credential is deliberately not a
  connection failure — the session proceeds at normal scope and says so, so a caller can tell that
  apart from an unreachable agent. `agent-rs` gained `--operator-token` /
  `REMOTE_BLE_OPERATOR_TOKEN` for this; like the JVM agent's, it must be distinct from every client
  credential, and startup fails otherwise.

  `StatusSettingsDto.writePolicyEnforced` reports whether this agent has a configured
  per-principal write policy — see [`docs/proposals/agent-write-policy.md`](docs/proposals/agent-write-policy.md).

- **Per-principal write policy at the agent boundary.** `REMOTE_BLE_POLICY_FILE` (and Rust's
  `--policy-file`) loads a strict, read-once JSON allowlist before the backend or listener starts.
  It covers characteristic writes, descriptor writes (including their descriptor UUID), and
  pair/unpair. An absent or blank path preserves allow-all behavior (a blank path logs a warning);
  a configured file denies unlisted principals. Both agents reject malformed, unknown-field,
  unknown-principal, and invalid-bound configuration rather than silently broadening access.
  Portable policies must use unique JSON member names; complete duplicate-member rejection remains
  deferred. The agent-level `write.policy` capability
  gates the new non-transient `POLICY_DENIED` error; clients that did not negotiate it receive the
  wire-safe `INVALID_REQUEST` fallback instead.

- **`lease.holder`: structured holder details on `PERIPHERAL_BUSY`.** A new agent-level capability
  adds `AgentError.holder` (`principal`, optional `clientId`) alongside the human message, so a
  client can attribute contention without parsing a sentence back apart. It is gated rather than
  sent unconditionally because `AgentError` is decoded strictly: an unrecognized key fails a v1
  client's decode of the whole error frame, so this is not the compatible addition an optional field
  would be under a lenient codec. `ProtocolCodecTest.anUngatedHolderFieldBreaksAV1Decode` pins that.
  The structured field and the message render one disclosure decision, and both are escaped and
  length-bounded — a machine-readable field is more likely to be forwarded verbatim, not less.

- **Write rules can name a device.** `WriteRule` and `DescriptorWriteRule` take an optional `device`
  matching the peripheral's handle, defaulting to `"*"`, so an existing policy file keeps its
  meaning. Without it a policy was device-blind: an operator could permit a principal to write a
  control point, but not to write it only on that principal's own peripheral — the distinction that
  matters on a shared rig.

- **A client can declare its identifier format.** `DefaultAgentSession` takes an optional
  `identifierFormat`, still defaulting to the host's. A consumer that never constructs a Kable
  `Identifier` should declare `IdentifierFormat.STRING`: the agent then passes its own handles
  through untranslated, and those stay valid across that client's separate processes. Synthesized
  handles do not — their reverse map is per connection, primed only from leases the client already
  holds — so a handle scanned in one process previously reached the radio as a synthetic string in
  the next. See [`docs/client-sdk.md`](docs/client-sdk.md).

### Changed

- **`transportGrace` now defaults to 120 s** on the JVM agent and `agent-rs` (`leaseGrace` is
  unchanged at 10 s — that path's radio link is already down). Ten seconds is shorter than the gap
  between two commands a human types or a model plans, so a process-per-command client paid a full
  reconnect and rediscovery on nearly every step. The trade is contention: a peripheral stays
  leased for up to the window after its holder walks away, so a shared rig should lower
  `REMOTE_BLE_TRANSPORT_GRACE_MS` / `--transport-grace-ms`.
- **Connection slots are counted agent-wide and lease-aware, and reported on negotiation.** The
  count came from the caller's own connected set, so a fresh client read full capacity no matter
  what other clients held, and never saw the peripheral it was itself holding between two
  invocations. The cap moved to `PeripheralRegistry`, where it matches the constraint it models —
  the host controller's, not one session's — and a lease counts as occupied until release,
  including inside its grace window. A client that negotiates `slots` now receives the current
  state at handshake instead of waiting for a connection count to move.
- **`agent-rs` now supports `slots`, and agent-level capabilities are unconditional in both
  agents.** The Rust agent computed slot occupancy but advertised nothing and emitted no
  `SlotState`: its only capability source was the *backend*, which reports what the radio can do,
  so a radio-independent capability had no way to reach a client. It now applies
  `capabilities::AGENT_CAPABILITIES` in `Negotiation::on_hello`, where no backend answer can narrow
  it, and streams `SlotState` from a registry `watch` — current value at handshake, then every
  change, spanning every client's leases exactly as the Kotlin agent does.
- **`agent-rs` batches scan results** under capability `scan.batch`, completing the agent-level set
  on both agents. Same observable contract as the Kotlin agent — flush every 100 ms or early at 16
  results, never an empty batch, arrival order preserved — but implemented once, in the connection's
  event pump where the coordinator and uncontrolled scan paths converge, rather than in each scan
  job. The capability is read live, so a scan already running when a late hello negotiates it starts
  batching. `RustAgentInteropTest` now pins a Kotlin client's decode of the batch CBOR the Rust
  agent emits; that direction had no coverage while `agent-rs` could only decode batches, never send
  them.
- **`agent-rs` implements descriptor read and write**, closing the last capability divergence
  between two agents on the same host. `BleBackend` gained the two methods, `btleplug_impl`
  resolves a `DescRef` the same way it resolves a `CharRef`, and both ops authorize before
  dispatching — moving them out of the catch-all arm must not reopen the cross-client hole that arm
  was fixed to close. Discovery also reports each characteristic's descriptor UUIDs, which it had
  hard-coded to an empty list: without that a client could never learn what to address, and the
  capability would have been advertised but unreachable. Neither agent's descriptor path is
  exercised by CI (the simulator does not model descriptors), so real-radio behaviour is still
  unproven on both.
- **The default connection-slot cap is 8 on both agents** (`BleAgent.DEFAULT_MAX_CONNECTIONS`, was
  4). The two agents had always differed here, but it was unobservable while only one of them
  reported a number; now that both answer the same question over `slots`, the same client on the
  same host would have got two different capacities. Kotlin moved because 8 is the more permissive:
  aligning downward would have tightened `agent-rs` for its existing users, and would have left the
  per-session→agent-wide change above at its most restrictive — turning an effective 4×clients into
  4 in total. Operators who need a real policy should set the cap explicitly rather than rely on a
  default that no agent can derive, since neither Kable nor btleplug exposes the controller's own
  limit.

### Fixed

- **Resuming a warm lease no longer reconnects the radio.** Both agents replayed `connect` straight
  through to the backend, because the "already connected?" check read per-connection state — and a
  resuming client is by definition a new connection, so that state was always empty. Every
  invocation of a process-per-command client therefore paid a physical reconnect and rediscovery,
  which is precisely the cost `transportGrace` exists to avoid: the window kept the lease while
  silently discarding its benefit, and the client could not tell, because a slow `Ok` looks like a
  fast one. The lease itself knows whether the link is up, so acquisition now reports it and
  `connect` returns an idempotent `Ok` with `ConnectionState(CONNECTED)`. A lease whose radio link
  *did* drop still reconnects. Written into the conformance spec at §10.4.

- **`PERIPHERAL_BUSY` names the holder.** Both agents apply one disclosure policy: the principal
  always, the client id only when the caller shares that principal — or presents operator scope.
  The identity is escaped and
  length-bounded at the point of disclosure, since half of it is text the holder chose and the
  message is rendered in someone else's terminal, log, or model context. This also stops `agent-rs`
  interpolating the raw session key, which leaked a foreign client id and the NUL separator.
- **The two agents bound a disclosed identity the same way.** `agent-rs` capped the *characters
  consumed* while the Kotlin agent capped the *rendered length*, so an identity of control
  characters — each escaping to six — produced roughly 48 characters from one agent and 288 from
  the other, for the same holder under the same policy. Both now bound the rendered message.

### Documentation

- **The conformance spec distinguishes agent-level from backend-level capabilities**
  ([§5.3](docs/agent-conformance-spec.md)). Agent-level capabilities are radio-independent and MUST
  be advertised unconditionally by every conforming agent; backend-level ones may differ across
  hosts, but two agents on the **same** host MUST advertise the same set. The second rule is the
  one the parity record was missing — it is why a same-host divergence sat filed under "btleplug
  limitation" beside genuine ones.
- **Corrected: descriptors are not blocked by btleplug.** The parity record attributed seven
  `UNSUPPORTED` ops in `agent-rs` to library limitations. Five are real; `desc.read` and
  `desc.write` are not. btleplug 0.11.8 declares `read_descriptor`/`write_descriptor`, and Kable's
  JVM backend — btleplug as well — binds both, which is what the Kotlin agent truthfully advertises
  `descriptors` on. The Rust agent simply has not implemented them, so two agents on one Linux host
  answer a client differently. The wrong root cause is the part worth flagging: it had moved a
  buildable feature into the "cannot be built" column, where nothing would revisit it.

## [0.10.0] - 2026-08-04

> **The consolidated Maven Central release.** 0.8.1 through 0.9.1 shipped as GitHub-only agent
> releases to conserve Central file quota, so this single publish carries everything accumulated
> since 0.8.0 — the last version on Central. Upgrade guidance, including the breaking `authToken`
> change and the AGP 9 build requirement, is in
> [`docs/migrate-to-0.10.0.md`](docs/migrate-to-0.10.0.md).
>
> **`:log` is a new required coordinate.** The published SDK closure is `client-sdk` → `protocol` +
> `log`. It is brought in through published metadata; do not substitute a project dependency.
>
> **The hardware gate carried since 0.9.0 is discharged.** All four validation rigs are complete
> (25/25 cases) — real radio, iOS lifecycle, TLS proxy, and a Linux container host. What the
> container image does *not* cover is stated in
> [`docs/proposals/rust-agent-container.md`](docs/proposals/rust-agent-container.md): one amd64 Linux
> host is validated, while arm64, AppArmor, SELinux-enforcing, and rootless Podman are not.
>
> Shared mode remains disabled pending a safe participant model.

### Added

- **Scan-concurrency lifecycle hardening.** Guaranteed scans now use per-admission fencing tokens,
  serialized Kotlin physical-scanner replacement, direct bounded Rust arbiter mailboxes, and raw
  coordinator delivery in the Rust backend. Each logical scan has exactly one bounded reservation on
  both agents, and waiting for a physical collector to unwind is time-bounded so a slow backend
  teardown cannot hold the agent-wide coordinator lock. Paired WebSocket conformance and
  deterministic boundary evidence run locally; real-radio Rig B validation remains a separate
  release gate.

- **Configured scan concurrency modes.** Agents advertise exactly one of `multiplexed` (default),
  `single`, or `uncontrolled`; guaranteed modes use stable-client ownership, replay-safe rebind,
  bounded replay, and fair logical-scan mailboxes. Every client session offers all three capability
  strings automatically, including manually constructed `DefaultAgentSession`s, so the negotiated
  intersection is always exactly the agent's configured mode. `SCAN_UNAVAILABLE` is capability-gated
  so legacy clients retain `AGENT_BUSY`. Final Apple hardware evidence remains release-gated.

- **Clean-consumer gates for the Android and Apple publication variants.** `consumer-tests/android`
  and `consumer-tests/kmp` join the existing JVM fixture, each a standalone Gradle build resolving
  Maven coordinates only. They exist because `jvm`, `android` (`.aar`) and Apple (klib) artifacts are
  selected through different Gradle metadata and can fail independently — a closure that is complete
  for one can be broken for another. Both resolve the full closure
  (`client-sdk-android` → `protocol-android` + `log-android`, and the `iosarm64` equivalents) and
  both were verified to fail on an unpublished version, so neither can pass vacuously. Wired into
  `release-gates.yml`; the Apple gate runs on macOS because Kotlin/Native Apple targets do not
  cross-compile.

  > **Android consumers on AGP 9 must put KGP 2.4+ on their build classpath.** AGP 9.3.0's built-in
  > Kotlin compiler is 2.2.0 and reads metadata only to 2.3.0, while this SDK publishes 2.4.0
  > metadata — so a stock AGP 9 module fails with *"was compiled with an incompatible version of
  > Kotlin"*. Add `id("org.jetbrains.kotlin.multiplatform") version "2.4.10" apply false` to the
  > consumer's `plugins` block. Note the older `org.jetbrains.kotlin.android` plugin is a hard error
  > under AGP 9, so the obvious remedy is the wrong one. Found by the new Android gate; the JVM gate
  > cannot detect it.

- **Multi-architecture Rust-agent image workflow.** PR/main builds smoke-test the amd64 image; a
  version-tag workflow publishes an amd64/arm64 GHCR manifest with semantic/commit tags, OCI labels,
  Buildx SBOM/provenance, and an archived digest after the shared version guard passes.

- **Local Rust-agent OCI image.** `agent-rs/Dockerfile` produces a multi-stage, non-root Debian
  runtime that uses host BlueZ through system D-Bus and fails closed without credentials on its
  published `0.0.0.0:8080` default. `container-smoke.sh` verifies version and bind policy; actual
  Ubuntu/Pi D-Bus radio evidence remains release-gated hardware validation.

- **Radio-less simulated JVM agent.** A versioned, bounded `schemaVersion: 1` profile now drives a
  production `SimulatedBleBackend`, selected with `--simulate <profile.json>` or
  `REMOTE_BLE_SIMULATE`. The canonical HRM/Battery profile, real-WebSocket SDK E2E test, and CI job
  let scan/connect/discover/read/write/observe run without Bluetooth hardware. Rust intentionally
  does not interpret simulation profiles in this release.

- **Permanent 0.10.0 release gates.** A dedicated cross-agent conformance task/job, merged Kotlin
  JVM Kover report, Rust Tarpaulin coverage report, clean Maven-local JVM consumer fixture,
  Gitleaks, dependency review, Cargo advisory/license policy, Dependabot, and an archived SPDX
  source SBOM now run on pull requests, `main`, manual dispatch, and/or weekly review. The consumer
  gate also ensures the SDK's public `:log` dependency is published with the SDK.

- **Published logging dependency.** `:log` is now published to Maven Central alongside
  `:protocol` and `:client-sdk`, so downstream consumers can resolve the SDK's logging API from
  its generated POM without source-tree or composite-build dependencies.

- **New `:log` module** — a shared, zero-dependency KMP logging facade (`Logger`, `LogLevel`,
  `LogSink`, `PrintlnSink`, `AndroidLogSink`, `AppleLogSink`, `bytesPreview`, `RateLimitedLog`)
  that both `:client-sdk` and `:agent` depend on. `Logger` is a global object: consumers set
  `Logger.level` and `Logger.sink` once at startup (e.g. `Logger.sink = AndroidLogSink;
  Logger.level = LogLevel.INFO`). Defaults silent — no consumer impact unless configured. Lazy
  message lambdas, level check first, zero allocation below the threshold. Never logs a bearer
  token; payload bytes only at `TRACE` (truncated). Targets JVM, Android, iOS. No wire impact,
  no new external dependencies.

- **Client SDK instrumentation.** `WebSocketAgentTransport` (transport lifecycle: connect,
  disconnect, reconnect-backoff, gave-up), `DefaultAgentSession` (request/retry/reply, reconcile
  summary, handshake + capability negotiation, previously-silent error paths),
  `RemotePeripheral` (connect/disconnect/unsolicited-drop lifecycle, MTU best-effort failure,
  WWR burst item failures).

- **Kotlin agent instrumentation.** `BleAgent` (handshake, decode failures, op errors, connect
  failure, unsolicited disconnect, scan/observe lifecycle), `AgentWebSocketServer` (client
  connect/disconnect, 401 rejections), `PeripheralRegistry` (lease acquire/resume/release),
  `ConnectionWatcher` (probe failures), `EngineBleBackend` (Kable state transitions),
  `HandleTranslator` (minted/primed mappings). Read-only log-level status at `GET /api/log-level`
  (the live `POST` toggle was removed by the 0.9.0 addendum's dashboard-mutation hardening — see
  **Fixed**). `REMOTE_BLE_LOG` env var on `Main.kt` (default `info`).

- **`agent-rs` logging polish.** `--log-level` / `REMOTE_BLE_LOG` clap flag (seeds `EnvFilter`
  when `RUST_LOG` is unset — explicit `RUST_LOG` still wins), `--log-format json` (for
  journald/Loki setups), per-connection `tracing` spans propagated into spawned op tasks,
  inbound binary dump demoted to `TRACE`.

- **`agent-rs` CI now runs `cargo fmt --check`, `cargo clippy -- -D warnings`, and `cargo test`**
  in `build.yml`, matching the Kotlin build/test gate.

### Fixed

- **A stream's reply now precedes every event it produces.** Both agents could write a scan's first
  `scan.result` *before* the `scan.start` reply that accepts it — admission enqueues the retained
  replay and starts the collector while the command is still being handled. A client was handed
  results for a stream it had not yet been told existed, and one that reads its reply before
  switching to event handling lost the first result outright. Now normative for `scan.start` and
  `observe.start` in **every** scan-concurrency mode
  ([`docs/agent-conformance-spec.md`](docs/agent-conformance-spec.md) §7), and enforced in the Kotlin
  agent and `agent-rs` alike. Clients that already demultiplex by frame type are unaffected.

- **`agent-rs` on Linux could discover a peripheral and then fail every operation on it.** Each GATT
  op resolved its own fresh `Peripheral` through `Adapter::peripherals()`, but on BlueZ only the
  instance that ran `discover_services()` reports a populated characteristic table — so read, write,
  and observe all failed with `CharacteristicNotFound` after a successful connect and discover.
  `connect()` now retains the live handle and every op resolves through it, matching what the Kotlin
  agent has always done. CoreBluetooth tolerates the old pattern, which is why only a Linux host
  surfaced it.

- **A non-owner can no longer learn anything about a leased device from `agent-rs`.** Operations the
  Rust agent does not implement (`rssi`, `conn.params`) fell to a catch-all arm that answered
  `UNSUPPORTED` without consulting the lease registry, so a client that did not own the peripheral
  got a capability answer where the Kotlin agent gives `PERIPHERAL_BUSY`. Both agents now authorize
  first. Found by the new two-client rig case on real radio, and confirmed fixed there.

- **A single stalled liveness probe no longer tears down a healthy connection.** Both agents now
  require two consecutive failed deep probes before declaring an unsolicited disconnect. A probe is a
  real GATT round trip, so one failure cannot distinguish "the peripheral is gone" from "this round
  trip did not return in time" — and the second case is not hypothetical: on real hardware a probe
  read of an encrypted characteristic blocked on a host pairing dialog until the probe timeout, and
  the watchdog dropped a link that was never in trouble. The probe cannot dodge this by choosing a
  safer characteristic, because encryption is a GATT security *permission* and is not visible in the
  discovered table. The cost is one extra probe interval before a genuine silent drop is declared;
  the native disconnect stream reports real drops in ~145 ms, so this loop is the backstop rather
  than the primary detector.

- **A stalled ATT transaction no longer wedges an agent's write chain.** Both reference agents now
  bound a single characteristic read/write at 10s (below the client SDK's 15s default op timeout)
  and report `TIMEOUT` when it expires, instead of awaiting the backend indefinitely. Confirmed on
  hardware: btleplug on macOS never delivers the completion for a write-with-response that the
  peripheral answers with an ATT error — the call neither returns nor throws. Because both agents
  serialize same-device writes, that stalled write never released its ordering turn, so every
  later write to that device blocked behind it, and in the Rust agent it also held one of the 64
  in-flight op permits permanently; nothing recovered it, since the client's timeout is
  client-side only and the protocol has no cancel op. Expiry is reported as `TIMEOUT` rather than
  `WRITE_FAILED` because a transaction that never completed has an unknown outcome — the
  peripheral may have applied it — and `Op.Write` is non-idempotent, so auto-retry stays off
  either way. `connect` is deliberately left unbounded (legitimately long-running).

  The live E2E step "Write-with-response error surfaces WRITE_FAILED (F)" is consequently recorded
  as a known failure (XFAIL) on btleplug-backed agents rather than being relaxed to accept
  `TIMEOUT` — the expectation is still enforced on backends that can satisfy it, and an XPASS now
  signals the gate is stale. Set `REMOTE_BLE_E2E_BTLEPLUG=false` when running against the Android
  or Apple agent, whose native Kable backends are expected to deliver ATT errors correctly but are
  unverified on hardware.

- **Writes on a connection that has stopped completing them now fail immediately**
  (`REMOTE_BLE_WRITE_FAIL_FAST`, default `true`, both reference agents; `agent-rs` also takes
  `--write-fail-fast`). Follow-up hardware verification of
  the bound above found the gap has a second symptom: after one write-with-response is answered by
  an ATT error, btleplug delivers no further write completions for that peripheral *at all* — the
  peripheral's own log shows later writes arriving and being accepted with error injection already
  off, yet nothing returns. Reads keep working and a fresh connection writes normally (measured at
  66ms), so re-establishing the connection is the only recovery. Without this, every later write
  costs a full 10s before failing. The short-circuit reports the same `TIMEOUT` error the wait
  would have produced — it changes latency, not semantics — and the switch exists so the workaround
  can be turned off deliberately rather than the agent silently special-casing a backend defect.
  The state is scoped to a single connection generation, so a write that stalls, drops, and only
  times out after the client has already reconnected cannot degrade the fresh connection; with
  fail-fast off, a write that completes again clears it. The setting is printed at startup. The E2E step "a failed write never poisons the session" is
  gated as XFAIL on btleplug-backed agents for the same reason as the step above it: no agent-side
  handling can make it pass while the backend behaves this way.

- **Cross-client device authorization and release-surface hardening.** Both reference agents now
  require the lease-owning client to hold a live connection before any device-bearing operation can
  reach the backend; a scanned handle is no longer sufficient to read, write, observe, configure,
  or disconnect another client's peripheral. The 0.9.0 source surface is now exclusive-only:
  shared-mode configuration is rejected and its dashboard/mobile controls are removed. Dashboard
  mutation endpoints have also been removed pending an authenticated operator plane; the remaining
  dashboard is read-only. Covered by a two-client table-driven Kotlin suite and a Rust
  fake-backend suite (`transport::server::tests`).

- **`agent-rs` connection-scoped streams and task ownership.** Scan and observation state was
  previously keyed process-wide by the client-generated `i64` id alone, so two clients' first scan
  or subscription (both `1`) collided and either could stop the other's stream. IDs are now
  internally composited with a per-connection generation (`StreamKey { connection, local_id }`);
  the wire ID is unchanged. Command tasks are now tracked in a per-connection `JoinSet` and
  cancelled/joined before the connection's lease-release grace is scheduled, so a slow `connect`
  can no longer complete — and commit a lease — after its socket has already closed; that path now
  unwinds the radio connection and returns `TRANSPORT_LOST` instead.

- **`agent-rs` write ordering, observation teardown, MTU, and scan filters.** Writes to the same
  device now reserve their position in a per-device chain on the sequential receive loop (matching
  the Kotlin agent's existing guarantee), so a pipelined burst can no longer reach the backend out
  of submission order. `observe.stop` now actually cancels the notification task and unsubscribes
  (reference-counted per characteristic) instead of returning a fabricated `Ok`. `request_mtu`
  returns `UNSUPPORTED` rather than echoing the client's requested value as if it had been
  negotiated. Scan filters (name/service) are now evaluated per subscriber instead of ignored.

- **Client SDK session/transport lifecycle.** `AgentSession` gains an explicit `close()` that
  retires its child scope, fails pending requests, clears replay state, and closes the transport
  before the demo `AgentConnection` closes its `HttpClient` — replacing a connection no longer
  leaves the old transport's reconnect loop running underneath the new one.

- **One release version, enforced in CI.** `scripts/check-release-version.sh` cross-checks
  `gradle.properties`, `agent-rs/Cargo.toml`, the macOS `Info.plist`, the README dependency
  snippet, and the Kotlin agent's `ServerHello.agentInfo` string, and now gates `build.yml`,
  `agent-artifacts.yml`, and `release.yml` (passed the tag as the expected version) — a tag can no
  longer publish while any component reports a different release.

- **Reconcile-on-reconnect now works under identifier translation.** Previously a transport blip
  permanently broke resume for cross-platform clients: the client replays the *translated* handles
  it was issued, but the fresh connection's reverse map was empty and synthesis is one-way, so the
  replayed `connect` reached the backend as an unknown device. Both agents now **re-seed** the
  translator on the handshake by deterministically re-minting mappings for the leases the registry
  still holds for that client (`transportGrace` warm leases), and the client now sends its hello
  and its reconcile replay from one coroutine, hello first. No wire change. Remaining limitation
  (documented): after an *agent restart* there is nothing to re-seed from — a translated client
  must rescan. See docs/proposals/agent-side-identifier-translation.md §"Reconnect & reconcile".
- **Handshake hardening — first hello wins.** `negotiated`/`translator` are published safely
  (@Volatile) in the Kotlin agent; both agents fix negotiation at the first `ClientHello` on a
  connection and answer repeated hellos idempotently (previously a repeated hello renegotiated —
  and in `agent-rs` wiped the translator's reverse map, breaking op routing). `BondState` is now
  capability-gated on emit like `SlotState`. The conformance spec gained the missing
  `hello`/`server_hello` frame definitions and a normative §5.3 (lenient negotiation, v1 baseline
  for pre-hello ops, first-hello-wins), with overclaims about op gating and version selection
  corrected to match both reference implementations.

## [0.8.3] - 2026-07-10

> **GitHub-only agent release** — `agent-artifacts.yml` runs on the `v0.8.3` tag (agent binaries),
> `release.yml`/Maven Central publish stays skipped. This SDK version does not appear on Central;
> Central consumers get these changes in 0.10.0's consolidated publish.
>
> **Shipping CI-validated; on-radio verification batched into the next release.** Both features are
> correct by construction and covered in CI — feature F's exactness is a property of `EngineBleBackend`'s
> Kable suspend calls (which resume on GATT completion callbacks, and have since `d97146f` — not
> polling), and feature C's write ordering is asserted by `BleAgentTest`
> (`concurrentWritesToOneDeviceReachBackendInSubmissionOrder`). What CI *cannot* produce is the live
> radio: the F read/write/notify assertions (`:e2e-runner:jvmRun`) and the C throughput number
> (`:e2e-runner:throughputRun`, before/after the burst API) need a peripheral. Rather than hold the
> release on limited hardware, that live pass is **deferred to the next release's batched hardware
> round** (alongside 0.8.1/0.8.2's pending checks) — see `docs/bringup.md`. No behavior here is
> unverifiable in principle; it just hasn't been exercised on a physical link yet.

### Added

- **Client-side write-without-response pipelining** — `RemotePeripheral.writeWithoutResponseBurst` /
  `RemoteGattClient.writeWithoutResponseBurst`. Keeps up to `window` (default 8) WithoutResponse
  writes in flight instead of paying one full client↔agent round trip per write before sending the
  next — the fix indicated by tracing a serial WWR burst end-to-end: the dominant cost is N
  sequential WebSocket round-trips, not the radio. **No wire change** — frames are still sent one per write, in
  submission order; only the client's await discipline changes. Backed by a new
  `AgentSession.dispatch(op, timeout)` primitive (send now, await the reply later) that shares its
  send-and-track core with `request()`. Submission order is preserved **end-to-end** (see the
  agent-side write ordering below); WWR *delivery* remains best-effort by BLE design.
- **Agent-side per-device write ordering.** `BleAgent` runs each command on its own coroutine, so a
  pipelined write burst could previously race into `backend.write` out of submission order (harmless
  under the old serial-await client, exposed by the new burst API). The agent now **chains writes per
  device** — each write awaits the prior same-device write before reaching the backend, so writes hit
  the radio's FIFO GATT queue in submission order — while writes to other devices and non-write ops
  stay fully concurrent. This per-device write ordering is now part of the agent conformance contract.
- **`:e2e-runner:throughputRun` (`ThroughputMain.kt`)** — the WWR throughput/latency baseline driver
  the burst API's design is measured against (§2a): bursts N MTU-sized WithoutResponse writes
  serially against the `TestProfile` peripheral and reports bytes/s plus per-write latency
  percentiles (min/p50/mean/p90/p99/max).
- **`:e2e-runner:jvmRun` gained exact-completion assertions (feature F)**: read-exactness
  (bump-then-reread must differ), with-response write surfaces `WRITE_FAILED` on a forced
  peripheral error, WWR still returns `Ok` on that same forced error (documents the inherent
  no-ATT-ack limit rather than treating it as a bug), and the notify stream is checked for
  no-miss/no-duplicate delivery. Interactive — pauses for phone-side debug-control toggles; see
  `docs/bringup.md`.

### Fixed

- **`design-decisions.md`'s "write/notify are best-effort on the real engine" boundary row was
  stale, not a real gap.** `EngineBleBackend` has used real Kable suspend calls since `d97146f`
  ("Prepare for open-source release"), not polling: read and write-with-response are exact (they
  resume on Kable's GATT completion callbacks); WWR and notify-delivery are best-effort **by BLE
  design** (neither has an ATT-level acknowledgement to plumb), not an implementation gap. Row
  closed; `bringup.md`'s matching "reads poll / writes have no write-complete callback" prose
  corrected to match, and its live-run transcript updated for the new assertions above.
- **Client-side completion contract documented** (`client-sdk.md`, `getting-started.md`): a
  delivered `Ok` is exact — the agent replies only after the real GATT completion — but a
  `TIMEOUT`/`TRANSPORT_LOST` on a write is ambiguous, since the write may have already succeeded on
  the radio before the Reply was lost. This is why writes/`WriteDescriptor`/`Pair` default to no
  auto-retry and are not replayed on reconnect — a deliberate safety property, not a gap. Added a CI
  regression test
  (`SessionEndToEndTest.writeDropBeforeReplySurfacesTransportLostAndIsNotRetried`) asserting it.

## [0.8.2] - 2026-07-09

> **GitHub-only agent release** — `agent-artifacts.yml` runs on the `v0.8.2` tag (agent binaries),
> `release.yml`/Maven Central publish stays skipped. This SDK version does not appear on Central;
> Central consumers get these changes in 0.10.0's consolidated publish.
>
> **⚠️ Hardware validation pending.** `conn.params`/`conn.priority` and the `CharNode.properties`
> on-device check have been verified against fakes + CI, **not yet on a real Android radio**. Deferred
> to a batched hardware-rig round (alongside 0.8.3's radio-gated work). Drive it with
> `:e2e-runner:connParamsRun` (`setConnParams` on all three profiles → `Ok` on Android; `UNSUPPORTED`
> on iOS/JVM). Until then, treat the Android engine binding as unproven on-device.

### Added

- **Connection parameters over the wire** (capability `conn.params`). A new `Op.SetConnParams`
  requests a coarse `ConnProfile` (`LOW_LATENCY` / `BALANCED` / `LOW_POWER`) — an optional,
  currently-unused `ConnParamHint` is reserved wire space for a future fine-grained engine.
  `RemotePeripheral.setConnParams(profile, hint)` is a RemoteBLE-specific extension beyond Kable's
  `Peripheral` surface. Participates in reconcile-on-reconnect: the last `setConnParams` per device
  replays after a transport reconnect so a blip can't silently revert a peripheral to a
  battery-hungry interval. `agent-rs` mirrors the codec for byte parity; btleplug exposes no
  interval/priority control at all, so agent-rs never advertises the capability.
- **`conn.priority` (0.8.1) now has a real backend.** It shipped wire-only in 0.8.1 — no engine
  implemented it, so every real agent answered `UNSUPPORTED`. Android now implements both
  `conn.priority` and `conn.params` from the same `AndroidPeripheral.requestConnectionPriority`
  binding (`Priority.Low/Balanced/High`); iOS and JVM/btleplug still answer `UNSUPPORTED` and don't
  advertise either capability (no portable or platform API for either exists there).
- **`RemotePeripheral.rssi()`'s capability is now discoverable.** The client's requested-capability
  set never included `Capabilities.RSSI` (a 0.8.1 regression), so `session.supportsCapability(RSSI)`
  was always `false` even against an Android/Apple agent that supports it — `rssi()` itself still
  worked since it doesn't gate on the negotiated set. Fixed by adding `RSSI` to the requested set
  alongside `CONN_PARAMS`.

### Fixed

- **`CharNode.properties` design-decisions row was stale, not a real gap.** The docs claimed
  characteristic property bits were populated only on the macOS engine via a `propertiesOf` seam
  that never existed; `EngineBleBackend.toNode()` has always read Kable's `properties.value`
  directly in `commonMain`, and both the JVM/btleplug and Android engines already carry real native
  property bits. Corrected the doc and added a regression test
  (`EngineBleBackendJvmTest.toNodePreservesNonZeroPropertyBits`) rather than changing any behavior.

## [0.8.1] - 2026-07-09

### Added

- **Connected RSSI over the wire** (capability `rssi`). `RemotePeripheral.rssi()` now issues a new
  `Op.ReadRssi` and returns the live connected link RSSI instead of throwing. Capability-gated: the
  agent advertises `rssi` only where its Kable backend does a real connected read — **Android**
  (`readRemoteRssi`) and **Apple** (`readRSSI`). The JVM/btleplug agent and `agent-rs` have no
  connected-RSSI read (btleplug exposes only advertisement RSSI), so they answer `UNSUPPORTED`. Wire
  protocol stays **1** (additive). `agent-rs` mirrors the codec (`Op.ReadRssi` / `ResultPayload.Rssi`)
  for byte parity.
- **Prebuilt `agent-rs` binaries for more platforms** — the release now attaches `agent-rs` for
  **Linux aarch64** (Raspberry Pi / ARM SBCs) and **Windows x86_64** alongside Linux x86_64. The JVM
  agent fat JAR already runs on all of these (it bundles kable-btleplug natives for linux/darwin/win ×
  x86_64+aarch64).

- **Configurable, well-defined error handling.** `ErrorKind` now classifies each kind as
  `transient` (a retry could plausibly succeed) or permanent, and `Op.isIdempotent` marks which ops
  are safe to repeat (writes and pairing are not). Two policies build on this:
  - **`ReconnectPolicy`** on `WebSocketAgentTransport` (replaces the `autoReconnect`/`backoff`
    constructor args, and `RemoteBleClientConfig.autoReconnect`/`backoff`): adds a bounded
    `maxAttempts` and an `onGaveUp` callback, so the reconnect loop can stop and signal instead of
    retrying forever silently.
  - **`RetryPolicy`**, a stateless `fun interface` — `retryDelay(attempt, error, elapsed): Duration?`
    (return the delay, or `null` to stop) — so arbitrary logic (per-error budgets, deadlines, circuit
    breakers, jitter) is expressible, and one instance is safe to share across concurrent requests.
    Built-ins in `RetryPolicies` (`None`, `maxAttempts(…)`, `untilElapsed(…)`). A policy is chosen
    **per operation**: `DefaultAgentSession` resolves one via `retryPolicyFor` (default
    `defaultRetryPolicyFor`), overridable per call with `request(op, retry = …)`. Defaults derive
    from safety: non-idempotent ops (writes, pairing) default to `None`, `Connect` retries 3×, other
    idempotent ops 2× — only on transient errors. Retrying a write is an explicit per-call opt-in.
- **Prompt spontaneous-disconnect events with a cause.** The agent now surfaces *unsolicited* BLE
  drops (peripheral powered off, out of range, crashed) immediately and with a reason, driven by the
  backend's native connection-state signal — Kable's `Peripheral.state` on the Kotlin agent,
  `CentralEvent::DeviceDisconnected` on `agent-rs` — instead of only via the up-to-15s liveness poll
  (kept as a fallback). `AgentEvent.ConnectionState(DISCONNECTED)` now carries the disconnect
  `reason`. No wire change (the field already existed).

### Changed

- **0.10.0 Central-consumer migration guidance.** The new
  [`docs/migrate-to-0.10.0.md`](docs/migrate-to-0.10.0.md) collects the cumulative dependency and
  platform guidance, prominently including the earlier breaking `authToken` provider change.

- **`WebSocketAgentTransport` auth token is now a suspend provider.** The `authToken` constructor
  parameter changed from `String?` to `suspend () -> String? = { null }` (and likewise
  `RemoteBleClientConfig.authToken`). The provider is invoked once per connection attempt — including
  every reconnect retry — so a rotating/expiring token is refreshed on reconnect instead of replayed
  stale; the SDK never caches the value. Static tokens become `authToken = { "secret" }`. **Breaking**
  for callers that passed a bare string (wrap it in a lambda).
- **Initial connect now self-heals when reconnect is enabled.** Previously only a drop *after* a
  successful connection armed the reconnect/backoff loop; the very first `connect()` was one-shot,
  so a client that started before its agent was reachable would silently never connect. The initial
  attempt now folds into the same backoff loop (when `ReconnectPolicy.enabled`), so it keeps trying
  until the agent appears. With reconnect disabled the initial attempt stays one-shot and `connect()`
  still throws on failure.
- Dropped the `iosX64` (Intel-Mac iOS *simulator*) target from the published `:protocol` and
  `:client-sdk` modules — consistent with the rest of the repo; `iosArm64` (device) and
  `iosSimulatorArm64` (Apple Silicon simulator) remain, so real iOS consumers are unaffected.

### Fixed

- **The mobile agent can now run token-free.** Emptying the auth-token field no longer silently
  mints a random token on Start. A blank field now prompts a confirmation dialog (*"Start without an
  auth token?"*) and, on confirm, runs the agent with no `Authorization` gate; the running header
  reads *"No auth token — any client can connect"* and the blank choice is persisted. The field label
  is now *"Auth token (blank = none)"*, matching the client. A non-blank token still starts
  immediately and persists across restarts.
- **Android on-device agent keeps the BLE radio alive.** Declared `neverForLocation` on
  `BLUETOOTH_SCAN` and hold the screen on while the agent runs, so scanning/connections don't stall
  when the device would otherwise idle.

## [0.8.0] - 2026-07-05

### Added

- **Cross-platform device `Identifier` via agent-side handle translation** (capability
  `identifier.translate`). The client declares its local `IdentifierFormat` in the handshake; a
  supporting agent mints device handles already in that format and reverse-maps ops back to the real
  radio device, so a remote peripheral's Kable `Identifier` now works on every client platform
  regardless of the agent's platform. Same-platform pairings are unaffected (identity translation).
  Implemented in **both** the Kotlin agent and `agent-rs`. See
  [docs/proposals/agent-side-identifier-translation.md](docs/proposals/agent-side-identifier-translation.md).
- **Identifier strict mode** — an agent-side switch that passes handles through untranslated to
  surface cross-platform format mismatches loudly (dev/CI). Live-toggleable from the Kotlin agent's
  dashboard (`POST /api/strict`); a `--strict-identifiers` flag on `agent-rs`.

### Fixed

- Scan and observe streams now issue their `scan.start` / `observe.start` from a flow
  `onSubscription` hook, so the collector is guaranteed registered on the shared event stream before
  the agent can emit — closing a rare race where the first advertisement/notification could be
  dropped under load. `AgentSession.events()` now returns a `SharedFlow<AgentEvent>` (was `Flow`).

### Notes

- Wire protocol version stays **1**: the new `identifier.translate` capability and the optional
  `ClientHello.identifierFormat` field are additive and backward-compatible with 0.7.0 peers.

## [0.7.0] - 2026-07-05

### Added

- Initial public release of RemoteBLE — a Kotlin Multiplatform "remote mode" for
  [Kable](https://github.com/JuulLabs/kable). App code written against Kable's
  `Peripheral`/`Scanner` runs unchanged whether the radio is local or driven by a
  remote **agent** over a WebSocket (CBOR-framed protocol).
- `:client-sdk` — transport → session → GATT/scan ops → Kable adapters. Targets
  JVM (tests), Android, iOS. Published to Maven Central as
  `dev.warsha.remoteble:client-sdk`.
- `:protocol` — the wire contract (`Frame`/`Op`/`OpResult`/`AgentEvent`) + CBOR/JSON
  codec. Published as `dev.warsha.remoteble:protocol`.
- `:agent` — the remote Bluetooth agent (WebSocket server, op handler, Kable radio
  engine, live status dashboard) on JVM/Android/iOS.
- `agent-rs` — a second, independent agent implementation in Rust (tokio,
  `btleplug`), interop-verified byte-for-byte against the Kotlin codec.
- Full GATT surface over the wire: scan, connect, discover, read, write,
  observe/notify, MTU, plus capability-gated descriptors, pairing, connection
  priority, batched scan, and connection-slot telemetry.
- Peripheral ownership/leasing, reconcile-on-reconnect, and independent IP-vs-BLE
  connection state machines.
- A normative, language-agnostic conformance spec
  ([docs/agent-conformance-spec.md](docs/agent-conformance-spec.md)).

[0.17.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.17.0
[0.16.1]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.16.1
[0.16.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.16.0
[0.15.1]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.15.1
[0.15.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.15.0
[0.14.2]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.14.2
[0.14.1]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.14.1
[0.14.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.14.0
[0.13.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.13.0
[0.12.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.12.0
[0.11.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.11.0
[0.10.0]: https://github.com/Yahia-Mohammad/remote-ble/releases/tag/v0.10.0
[0.8.0]: https://central.sonatype.com/artifact/dev.warsha.remoteble/client-sdk/0.8.0
[0.7.0]: https://central.sonatype.com/artifact/dev.warsha.remoteble/client-sdk/0.7.0
