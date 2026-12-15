# Build, Targets & Testing

[← back to index](README.md)

How the project is assembled, how the multiplatform targets and Kable fit together, the
build-environment quirks, and the test suite. CI runs the same commands in
[`.github/workflows/build.yml`](../.github/workflows/build.yml) (JVM tests + Android/iOS klib
compile checks) and [`.github/workflows/rust.yml`](../.github/workflows/rust.yml) (`agent-rs`).

## Modules & targets

| Module | Targets | Plugin set |
|---|---|---|
| [`:log`](../log/build.gradle.kts) | JVM, Android, iOS (arm64/sim), macOS (arm64) | `kotlin.multiplatform`, `android.kotlin.multiplatform.library` |
| [`:protocol`](../protocol/build.gradle.kts) | JVM, Android, iOS (arm64/sim), macOS (arm64) | `kotlin.multiplatform`, `kotlin.serialization`, `android.kotlin.multiplatform.library` |
| [`:client-sdk`](../client-sdk/build.gradle.kts) | JVM (tests), Android, iOS (arm64/sim), macOS (arm64) | same |
| [`:agent-core`](../agent-core/build.gradle.kts) | JVM, Android, iOS (arm64/sim), macOS (arm64) | `kotlin.multiplatform`, `kotlin.serialization`, `android.kotlin.multiplatform.library` |
| [`:agent`](../agent/build.gradle.kts) | JVM, Android, iOS (arm64/sim) | `kotlin.multiplatform`, `kotlin.serialization`, `android.kotlin.multiplatform.library`, Compose Multiplatform |
| [`:e2e-runner`](../e2e-runner/build.gradle.kts) | JVM only | `kotlin.multiplatform` |
| [`:android-client`](../android-client/build.gradle.kts) | Android app | `com.android.application` (AGP 9 built-in Kotlin — no separate kotlin-android) |
| [`:android-agent`](../android-agent/build.gradle.kts) | Android app | same as `:android-client` |

`:protocol` is pure `commonMain`, so its Android/Apple targets add **no source** — they
just publish the klibs the client SDK consumes. `:client-sdk` keeps a `jvm()` target
**only for fast tests** (the session/transport/adapters are BLE-agnostic); the shipping
targets are Android, iOS and macOS. Every Apple actual lives in `appleMain`, shared by iOS and
macOS: CoreBluetooth, NSURLSession and Kable's `Uuid` identifier are the same on both. `:agent` targets all three — JVM for a host beside the device
(radio engine: Kable's JVM `btleplug` backend), Android/iOS for the phone itself as the
agent (radio engine: Kable's own native Android BLE / CoreBluetooth backends, no
`btleplug`). Its Compose UI + mobile entry points (`AgentRunner`, `AgentService`,
`IosAgentEntry`) live in a `mobileMain` source set the `jvm()` target doesn't see — see
[agent.md](agent.md#android--ios-a-phone-as-the-agent).

Source layout for the two `expect`/`actual` pairs (`defaultWebSocketHttpClient()` — the Ktor
engine; and `deviceHandleToIdentifier()` — the platform-safe handle→`Identifier` conversion
that skips Android's MAC validation, see [client-sdk.md](client-sdk.md)):

```
client-sdk/src/
  commonMain/…/WebSocketClient.kt          expect fun defaultWebSocketHttpClient()
  jvmMain/…/WebSocketClient.jvm.kt          actual → Ktor OkHttp (CIO's TLS client is unreliable)
  androidMain/…/WebSocketClient.android.kt  actual → Ktor OkHttp
  appleMain/…/WebSocketClient.apple.kt      actual → Ktor Darwin (iOS + macOS)

  commonMain/…/WebSocketClient.kt          expect fun pinnedWebSocketHttpClient(fingerprint)
  jsseMain/…/PinnedWebSocketClient.jsse.kt  actual → OkHttp + PinningTrustManager (JVM + Android)
  appleMain/…/PinnedWebSocketClient.apple.kt actual → Darwin challenge handler + certificateSpki

  commonMain/…/RemoteIdentifier.kt         expect fun deviceHandleToIdentifier(value)
  jvmMain/…/RemoteIdentifier.jvm.kt         actual → value.toIdentifier() (opaque PeripheralId)
  androidMain/…/RemoteIdentifier.android.kt actual → the String as-is (no MAC check)
  appleMain/…/RemoteIdentifier.apple.kt     actual → Uuid.parse(value) (iOS + macOS)
```

## Common commands

```sh
./gradlew build                      # all modules + targets compile; JVM tests run
./gradlew :protocol:jvmTest          # round-trip + Rust-interop suite (41 tests)
./gradlew :client-sdk:jvmTest        # session / transport / kable / error-path / identifier suites
./gradlew conformanceTest            # named cross-agent conformance gate
(cd agent-rs && cargo test)          # native Rust agent: 208 unit, interop and TLS tests
agent/run-agent.sh 8080                                       # run the real macOS JVM agent (NOT :agent:jvmRun)
./gradlew :agent:jvmRun --args="--simulate agent/simulation/sim-hrm.json" # deterministic no-radio JVM agent
agent-rs/run-agent-rs.sh 8080                                 # run the native Rust agent on macOS (Linux/Win: cargo run --bin agent-rs)
REMOTE_BLE_TOKEN=secret agent/run-agent.sh 8080              # …with bearer auth
REMOTE_BLE_TOKEN=client REMOTE_BLE_OPERATOR_TOKEN=operator agent/run-agent.sh 8080 # …with protected dashboard
./gradlew :e2e-runner:scanRun --args "ws://localhost:8080/agent 15"   # radio-less scan smoke test
./gradlew :e2e-runner:scanConcurrencyRun --args "ws://localhost:8080/agent <svc> same-client 60 15 10" # two staggered scans, graded
./gradlew :android-client:assembleDebug                      # build the emulator client APK
```

For the 0.10.0 release-candidate consumer gate, publish the three modules to Maven local and compile
the independent fixtures. There are **three**, one per published variant, because the `jvm`,
`android` (`.aar`) and Apple (klib) artifacts resolve through different Gradle metadata and can fail
independently — a closure that is complete for one can be broken for another.

```sh
./gradlew :protocol:publishToMavenLocal :log:publishToMavenLocal :client-sdk:publishToMavenLocal \
  -PRELEASE_SIGNING_ENABLED=false
./gradlew -p consumer-tests/jvm     clean compileKotlin        -PremoteBleVersion=0.10.0
./gradlew -p consumer-tests/kmp     compileKotlinIosArm64 compileKotlinIosSimulatorArm64 \
  -PremoteBleVersion=0.10.0
ANDROID_HOME=<sdk> ./gradlew -p consumer-tests/android checkDebugAarMetadata compileDebugKotlin \
  -PremoteBleVersion=0.10.0
```

Each fixture is a standalone Gradle build resolving **coordinates only**, never a project dependency,
and each fails on an unpublished version — verified, so the gates have teeth.

The Android fixture compiles at `compileSdk 36`, one below the SDK's own, and runs
`checkDebugAarMetadata`: the AARs' `minCompileSdk` metadata is only read there, never by a compile.
0.12.0 failed it, forcing every consumer onto 37; the floor is now pinned by `android-minCompile` in
the version catalog.

> **Android consumers on AGP 9 must put KGP 2.4+ on the build classpath.** AGP 9.3.0's *built-in*
> Kotlin compiler is 2.2.0, which reads metadata only up to 2.3.0, while this SDK publishes 2.4.0
> metadata — so a stock AGP 9 Android module fails to compile against it with
> *"was compiled with an incompatible version of Kotlin"*. Declaring
> `id("org.jetbrains.kotlin.multiplatform") version "2.4.10" apply false` in the consumer's `plugins`
> block fixes it (the mechanism the root build already relies on for `:android-client`). Note the
> separate `org.jetbrains.kotlin.android` plugin is a hard error under AGP 9. This is a real
> downstream requirement found by the Android fixture and belongs in the release notes.

The full gate inventory and intentional hardware boundaries are in
[release-gates.md](release-gates.md).

> `agent/run-agent.sh` exists because a bare `:agent:jvmRun` is killed by macOS TCC on first
> CoreBluetooth use — see [agent.md](agent.md#the-runnable-agent-jvm--main) for the full story.

`build` compiles **every** target (JVM/Android/iOS klibs) but runs the unit suite on
the **JVM only** (see [the iOS-test caveat](#the-ios-test-caveat)).

## Kable

Kable is a plain Maven Central dependency: `com.juul.kable:kable-core:0.43.1`, pinned in
[`gradle/libs.versions.toml`](../gradle/libs.versions.toml). One BLE library across the whole
stack — `Peripheral`/`Scanner` for the client, and for the agent's radio engine on every target
(the JVM `btleplug` backend, Android's platform BLE, Apple's CoreBluetooth). `0.43.1` is the
first release to ship the JVM `btleplug` backend (merged in
[kable#901](https://github.com/JuulLabs/kable/pull/901)), so nothing has to be built from source
and there is no `mavenLocal()` step — `./gradlew build` resolves everything from Central. The JVM
`kable-btleplug-ffi` artifact ships prebuilt native libraries, so no Rust toolchain is needed to
build this project.

## Build-environment notes (the non-obvious bits)

Adding the Android + iOS targets surfaced four environment requirements, all encoded
in the build so `./gradlew build` is reproducible:

1. **Root plugin classpath.** AGP is declared `apply false` in the root
   [`build.gradle.kts`](../build.gradle.kts) so every subproject shares one AGP
   classpath — required for AGP's version inference under the plugins DSL. Without it:
   *"Can't infer current AndroidGradlePluginVersion."*
2. **AndroidX opt-in.** Kable's Android variant pulls AndroidX (`androidx.core`,
   `androidx.startup`), so [`gradle.properties`](../gradle.properties) sets
   `android.useAndroidX=true`.
3. **Daemon memory.** The multiplatform + AGP + Kotlin/Native build exhausts the
   default daemon Metaspace; `gradle.properties` bumps `org.gradle.jvmargs`
   (`-Xmx3g -XX:MaxMetaspaceSize=1g`). It also sets `kotlin.native.jvmArgs=-Xmx6g`: the
   Kotlin/Native compiler runs in its own JVM, and its default heap is too small for the
   whole-program LTO devirtualization when linking the **release** iOS framework over this
   dependency graph (Compose/Ktor/Kable) — without it the release
   `assembleRemoteBleAgent…XCFramework` OOMs (Java heap space) in `DevirtualizationAnalysis`.
4. **Android SDK location.** Resolved from `local.properties` (`sdk.dir`) — gitignored,
   machine-specific.

AGP `9.2.1`, `compileSdk 37`, `minSdk 24` — pinned to match the Kable checkout this project
builds against, so the consumed klibs line up. The `:android-client` **app** applies `com.android.application`
only: AGP 9 has built-in Kotlin, so adding `org.jetbrains.kotlin.android` is an error.
All AGP plugins are declared `apply false` in the root build so the app and the KMP
library modules share one AGP classpath.

### The iOS-test caveat

`build` compiles the iOS library klibs (verifying the targets) but **does not link or
run iOS unit-test binaries**. Linking a native test executable needs a full Xcode
simulator toolchain (`xcode-select` pointed at `Xcode.app`, not the Command Line
Tools). Both `:protocol` and `:client-sdk` therefore disable iOS test tasks:

```kotlin
tasks.matching { it.name.contains("Test") && it.name.contains("ios", ignoreCase = true) }
    .configureEach { enabled = false }
```

The shared logic is fully covered by the JVM suite (and would run on iOS once a
simulator toolchain is selected). To re-enable: `sudo xcode-select -s
/Applications/Xcode.app` and drop those two blocks.

**macOS is the exception.** A `macosArm64` test executable runs directly on the host, with no
simulator, and the name filter above does not match it. CI's macOS job runs
`:log:macosArm64Test :protocol:macosArm64Test :client-sdk:macosArm64Test :agent-core:macosArm64Test`, so the commonTest
suites execute natively on an Apple target on every push.

## The test suite

**Counts as of 2026-11-02 (0.15.1):** `:protocol` 68 (run on the JVM, the iOS simulator and
macOS), `:log` 14, `:agent` 248 on the JVM and 200 as Android host tests (largely the same
`commonTest`), `:client-sdk` 124 on the JVM, 8 Android host and 6 on Apple, `:client-ui` 34 Android
host; `agent-rs` 219. Since the `:agent-core` split the agent's share divides as `:agent-core` 191 on
the JVM, 178 as Android host tests and 181 on macOS, and `:agent` 59 on the JVM and 22 as host
tests. The tables name the main suites; the end-to-end tests stand up a real agent
via the test-only `:client-sdk → :agent` dependency.

| Module | Suite | Tests | What it proves |
|---|---|---|---|
| `:protocol` | [`ProtocolCodecTest`](../protocol/src/commonTest/kotlin/dev/warsha/remoteble/protocol/ProtocolCodecTest.kt) | 37 | every wire variant round-trips through the codec (structural equality) — incl. the handshake frames and the extension ops/events (`rssi`, `conn.params` with/without `hint`) |
| `:protocol` | [`RustAgentInteropTest`](../protocol/src/commonTest/kotlin/dev/warsha/remoteble/protocol/RustAgentInteropTest.kt) | 11 | the **native Rust agent**'s exact CBOR output (definite-length, signed-byte arrays, `gattStatus`) decodes to the right Kotlin frames — cross-language wire compat |
| `:agent-core` | [`BleAgentTest`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/BleAgentTest.kt) | 63 | op routing, slot cap + release, backend→`ErrorKind` mapping, scan/observe streaming, capability-handshake intersection, descriptor/pairing/conn-priority/conn-params/rssi dispatch + `UNSUPPORTED` fallback, slot events, batched scan |
| `:agent-core` | [`PeripheralRegistryTest`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/PeripheralRegistryTest.kt) | 16 | exclusive peripheral ownership: lease/resume, transport- and BLE-disconnect grace windows, unsolicited-drop propagation |
| `:agent-core` | [`ConnectionWatcherTest`](../agent-core/src/jvmTest/kotlin/dev/warsha/remoteble/agent/ConnectionWatcherTest.kt) | 6 | unsolicited-drop detection via `BleBackend.isConnected`/liveness probe: starts the release grace on a drop, leaves a live link alone, a throwing client can't kill the watcher |
| `:agent-core` | [`HandleTranslatorTest`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/HandleTranslatorTest.kt) | 12 | agent-side device-handle translation into each client's `IdentifierFormat`: identity fast-paths, cross-platform rewrite + reverse-map, deterministic UUID/MAC synthesis, strict-mode + Android pass-through |
| `:agent` | [`EngineBleBackendJvmTest`](../agent/src/jvmTest/kotlin/dev/warsha/remoteble/agent/EngineBleBackendJvmTest.kt) | 19 | the JVM/`btleplug` engine advertises `descriptors` but not `rssi`/`conn.params`/`conn.priority` (degrade to `UNSUPPORTED`), and `CharNode.properties` carries real bits |
| `:client-sdk` | [`SessionEndToEndTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/SessionEndToEndTest.kt) | 23 | session over in-memory transport: ops resolve, observe/scan stream + tear down, timeout, drop, per-op timeouts, capability negotiation + `awaitCapabilities`/`supportsCapability` helpers, descriptor/pairing/conn-priority/conn-params round-trips, batched-scan flattening |
| `:client-sdk` | [`WebSocketEndToEndTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/WebSocketEndToEndTest.kt) | 24 | full op set over a real WS, restart→reconnect, subscription + conn-params replay, disconnect-not-replayed, auth accept/reject |
| `:client-sdk` | [`BleAgentOverWebSocketTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/BleAgentOverWebSocketTest.kt) | 3 | the **production** agent handler over a real WS (stub radio) |
| `:client-sdk` | [`KableAdapterTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/KableAdapterTest.kt) | 6 | app code vs Kable's `Peripheral` runs unchanged remotely; observe; scan+factory; negotiated-MTU; factory threads an injected `DispatcherProvider` into the peripheral scope |
| `:client-sdk` | [`RetryPolicyTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/RetryPolicyTest.kt) | 5 | default retry policy per op: connect retries a transient error, writes don't; per-call override + `None`; a permanent error is never retried |
| `:client-sdk` | [`ErrorPathTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/ErrorPathTest.kt) | 5 | write/read rejection surfaces + session stays usable; disconnect reflected in Kable state |
| `:client-sdk` | [`RemoteAdvertisementIdentifierTest`](../client-sdk/src/commonTest/kotlin/dev/warsha/remoteble/client/RemoteAdvertisementIdentifierTest.kt) | 1 | reading a remote advertisement's `identifier` for a UUID handle doesn't throw (the Android MAC-validation crash) |
| `:client-sdk` | [`RemoteIdentifierJvmTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/RemoteIdentifierJvmTest.kt) | 2 | a peripheral's `identifier` round-trips a UUID handle on a macOS host; a foreign-format handle surfaces a clear exception off-macOS |

### Encryption and pairing

| Module | Suite | What it proves |
|---|---|---|
| `:protocol` | [`AgentFingerprintTest`](../protocol/src/commonTest/kotlin/dev/warsha/remoteble/protocol/AgentFingerprintTest.kt), [`AgentPairingTest`](../protocol/src/commonTest/kotlin/dev/warsha/remoteble/protocol/AgentPairingTest.kt) | `sha256:<hex>` parses ASCII hex only; the pairing URI parses strictly, writes back exactly, keeps the token out of `toString`, and shares one example string with the Rust agent |
| `:agent` | [`AgentIdentityTest`](../agent/src/jvmTest/kotlin/dev/warsha/remoteble/agent/AgentIdentityTest.kt) | the self-signed certificate's shape, a stable identity across loads, owner-only file, a key not matching its certificate refused, the certificate SHA-256 as browsers show it |
| `:agent`, `:agent-core` | [`JsseTlsFrontTest`](../agent/src/jvmTest/kotlin/dev/warsha/remoteble/agent/JsseTlsFrontTest.kt), [`TlsFrontFailureTest`](../agent/src/jvmTest/kotlin/dev/warsha/remoteble/agent/TlsFrontFailureTest.kt), [`AwaitListeningTest`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/AwaitListeningTest.kt) | the JVM/Android front's handshake deadline, its own thread pool, per-host and total limits, accept-loop recovery, AEAD-only suites; a late listener failure reaching the activity log; the iOS listener's bounded start |
| `:agent`, `:agent-core` | [`MainTest`](../agent/src/jvmTest/kotlin/dev/warsha/remoteble/agent/MainTest.kt), [`ClientCredentialsTest`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/ClientCredentialsTest.kt), [`PairingQrTest`](../agent/src/commonTest/kotlin/dev/warsha/remoteble/agent/PairingQrTest.kt) | TLS-PIN-05's cleartext gate, `--print-pairing`, one pairing per live credential, the pairing host, the QR code's shape and SVG |
| `:agent` | [`AgentIdentityLoaderTest`](../agent/src/androidHostTest/kotlin/dev/warsha/remoteble/agent/ui/AgentIdentityLoaderTest.kt) | the phone UI never offers an identity a failed reset deleted |
| `:client-sdk` | [`TlsPinningEndToEndTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/TlsPinningEndToEndTest.kt) | `TLS-PIN-01`–`04`, `07` against the real front with the SDK's OkHttp client, and fresh connections that must all connect on the first attempt (Ktor CIO's TLS client failed about one in 150): pinned ops, a wrong pin refused before any request, restart and reset, lease resume, the real peer behind the relay (also during startup), a pairing URI connecting, the dashboard's pairing |
| `:client-sdk` | [`OkHttpPinningTest`](../client-sdk/src/androidHostTest/kotlin/dev/warsha/remoteble/client/OkHttpPinningTest.kt), [`CertificateSpkiTest`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/CertificateSpkiTest.kt), [`PendingRefusalsTest`](../client-sdk/src/commonTest/kotlin/dev/warsha/remoteble/client/PendingRefusalsTest.kt) | the Android client's pinning; the SPKI the Apple client hashes equals the JDK's; Apple refusals keyed by origin |
| `:client-ui` | [`PairingFlowTest`](../client-ui/src/commonTest/kotlin/dev/warsha/remoteble/androidclient/PairingFlowTest.kt) | a pairing link is held for confirmation, applied whole, dismissible, and its pin dropped when the address is edited |

Hardware-only checks (the phone agents, the Apple client end to end) use
`./gradlew :e2e-runner:pinRun`; the evidence is in
[the decision record](proposals/agent-transport-encryption.md#10-progress).

### The test doubles

The fakes are first-class — they're what made hardware-free development possible.

| Double | Stands in for | Notes |
|---|---|---|
| [`InMemoryTransport`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/InMemoryTransport.kt) | `AgentTransport` | two channel-joined endpoints in one process; `drop()` simulates an abrupt loss |
| [`FakeAgent`](../agent-core/src/commonMain/kotlin/dev/warsha/remoteble/agent/FakeAgent.kt) | a whole agent | canned replies; periodic scan/notify; `replyDelay` to hold requests in-flight; `activeScanCount`/`activeNotifyCount` for teardown assertions |
| [`FakeBleBackend`](../agent-core/src/commonTest/kotlin/dev/warsha/remoteble/agent/FakeBleBackend.kt) | `BleBackend` (agent tests) | deterministic; `failConnectFor`, `characteristicNotFound`, records calls |
| [`StubBleBackend`](../client-sdk/src/jvmTest/kotlin/dev/warsha/remoteble/client/StubBleBackend.kt) | `BleBackend` (client E2E) | drives the **real** `BleAgent` from client tests; `failWrites`/`failReads` inject radio errors |
| `BlackholeBackend` | `AgentBackend` | never replies — exercises client request timeouts |

### Notable testing techniques

- **Virtual time.** `SessionEndToEndTest` uses `runTest`; `FakeAgent.replyDelay` and
  `withTimeoutOrNull` advance on the virtual clock, so timing assertions (e.g.
  "connect's 1s budget absorbs a 200ms agent but a 50ms read times out") are
  deterministic, not wall-clock-flaky.
- **Real-network reconnect.** `WebSocketEndToEndTest` actually stops and restarts a
  Ktor server on a free port to prove the transport's backoff reconnect and the
  session's subscription replay against a *fresh* agent that holds no state.
- **Production-path coverage.** `BleAgentOverWebSocketTest`, `KableAdapterTest`, and
  `ErrorPathTest` run through the real `BleAgent` op handler over a real WebSocket
  (only the radio is stubbed), so the wiring that ships is the wiring under test.

## The native Rust agent (`agent-rs`) tests

Run with `cd agent-rs && cargo test` — **208 tests**, no hardware. Alongside the codec
round-trips and `PeripheralRegistry` lease/slot tests, the key suite is
[`src/protocol/interop_tests.rs`](../agent-rs/src/protocol/interop_tests.rs): it decodes
**byte-for-byte CBOR captured from the Kotlin codec** and asserts the reconstructed
frames, locking the Rust agent to the Kotlin wire contract. The reverse direction —
Kotlin decoding the Rust agent's exact (definite-length) output — is covered by
`:protocol`'s `RustAgentInteropTest` above, so both ends are pinned. These guard the
subtle bits: `ByteArray` as an array of *signed* bytes (`0xFF → -1`), `gattStatus`
casing, SCREAMING_SNAKE_CASE enum strings, and `[tag, payload]` polymorphic framing.

`cargo fmt --check` and `cargo clippy --all-targets` are both clean (no warnings).
