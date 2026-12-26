# RemoteBLE Agent / Proxy Conformance Specification

**Spec version:** `1.0` &nbsp;·&nbsp; **Status:** stable &nbsp;·&nbsp; [← back to index](README.md)

This document is the **normative, implementation-agnostic contract** for a RemoteBLE
**agent** (a.k.a. proxy): the process that owns a Bluetooth radio and serves the protocol
over an IP link. Any program that satisfies this spec interoperates with any conformant
client — including the reference `:client-sdk` — regardless of language, BLE stack, or OS.
A conformant **client** is specified here too, because some agent guarantees only hold if
the client upholds its side (identity, reconcile).

The reference implementation lives in this repo (`:agent`, `:client-sdk`, `:protocol`); the
prose docs ([protocol.md](protocol.md), [agent.md](agent.md), [design-decisions.md](design-decisions.md))
explain *why*. **This file is the *what*.** Where they differ, this file governs interop.

## 1. Conformance language

The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT**, and **MAY** are used per
[RFC 2119](https://www.rfc-editor.org/rfc/rfc2119). "The agent" / "the client" denote a
conformant implementation of each role. "The reference" denotes this repo's implementation.

An implementation is **conformant** if it satisfies every MUST in §§3–10 for its role and the
checklist in §13. Optional features (§12) do not affect conformance.

## 2. Roles & model

- **Client** — issues operations and consumes results/events. Holds no radio.
- **Agent / proxy** — owns exactly one BLE *central* radio (or a façade over one), executes
  operations against physical peripherals, and is the **authority** on peripheral ownership.

One agent serves zero or more concurrent clients over independent connections. The agent's
radio is a single shared resource; §10 governs how it is arbitrated. There is no
agent-to-agent federation in this version (a client talks to one agent at a time).

```
client ──Command──▶ agent ──▶ radio ──▶ peripheral
client ◀──Reply──── agent          (one Reply per Command)
client ◀──Event──── agent          (unsolicited; scan results, notifications, BLE state)
```

## 3. Transport binding (WebSocket)

The reference binding is WebSocket. Another message-oriented, ordered, reliable, bidirectional
binding MAY be substituted, but both peers MUST agree on it; this section specifies the
WebSocket binding that all reference-compatible implementations MUST provide.

1. The agent MUST expose a WebSocket endpoint at a configurable path; the reference default is
   **`/agent`**.
2. Each protocol **frame** (§5) MUST be carried as exactly **one binary WebSocket message**
   (`opcode 0x2`). One message = one frame. Implementations MUST NOT split a frame across
   messages or pack multiple frames into one message. Text messages are not part of this spec.
3. The link MUST preserve **order** within a connection. Replies and events are delivered in
   the order the agent emits them.
4. Either side MAY close the connection at any time. Closure is a transport-level event
   (§9, §10) — it is **not** in itself a BLE disconnect.
5. The endpoint locator (URL / host:port / DNS name) is out of scope; it is supplied to the
   client out of band, or by a pairing URI (§3.2).
6. A listener reachable from other devices (any non-loopback bind) MUST serve the encrypted
   binding of §3.1, unless the operator explicitly opts into cleartext; it MUST NOT fall back to
   cleartext on its own. Loopback MAY serve cleartext, since a tunnel or a TLS proxy in front of it
   keeps the traffic off the network.

### 3.1 Encrypted binding (`wss://` with a pinned identity)

An agent MAY serve the binding over TLS with its own identity instead of cleartext. The design and
its rationale are in [proposals/agent-transport-encryption.md](proposals/agent-transport-encryption.md).
An agent that does:

1. MUST present a self-signed X.509 certificate for a long-lived key. Its **identity** is the SHA-256
   of the certificate's SubjectPublicKeyInfo, written `sha256:<64 lowercase hex>`, and it MUST stay
   the same across restarts until the operator explicitly resets it.
2. MUST include the DNS name `agent.remoteble.invalid` in the certificate's subjectAltName. Clients
   reach agents by IP address, and some TLS stacks verify the server name even when the pin decides
   trust; such a client presents this name.
3. MUST offer TLS 1.2 with an ECDHE-ECDSA AES-GCM suite, because the reference JVM client speaks
   nothing newer, and SHOULD offer TLS 1.3 too. An agent whose platform has no TLS 1.3 server
   (Android before 10) conforms on 1.2 alone. It SHOULD offer only AEAD suites (AES-GCM,
   ChaCha20-Poly1305); every agent here does.
4. MUST complete the TLS handshake before reading the upgrade request, so a client that rejects the
   identity never sends its bearer token.
5. MUST apply every peer-address decision (authentication rate limiting, the dashboard's own-device
   gate) to the real TCP peer, even where TLS is terminated in front of the WebSocket server.

A client that paired with an agent's identity MUST trust exactly that key, MUST fail with a distinct
identity error on any other, and MUST NOT retry that failure as if the agent were unreachable.

| ID | Scenario | Required outcome | Kotlin adapter (`TlsPinningEndToEndTest`) | Rust adapter (`transport::server::tests`) |
|---|---|---|---|---|
| TLS-PIN-01 | A client pinning the agent's identity | Connects, handshakes and runs ops over `wss://`. | `aPinnedClientConnectsAndRunsOpsOverWss` | `tls_pin_01_06_a_pinned_client_upgrades_over_tls_13_and_12` |
| TLS-PIN-02 | A client pinning another identity | Identity error; the agent never reads the upgrade request. | `aDifferentIdentityFailsBeforeTheAgentSeesAnyRequest` | `tls_pin_02_a_different_identity_fails_before_any_request_is_read`, `tls_accept_loop_serves_pinned_clients_over_real_tcp` |
| TLS-PIN-03 | Restart, then reset | Identity stable across the restart; a reset breaks the pin. | `theIdentitySurvivesARestartAndAResetBreaksThePin` | `identity::tests::the_identity_is_stable_across_loads_and_changes_on_reset` |
| TLS-PIN-04 | Agent restart; transport drop inside grace | Reconnect over `wss://` restores subscriptions, and the same principal and client id resume the lease. | `aPinnedClientReconnectsAndResumesItsSubscriptionAfterARestart`, `aLeaseHeldThroughATransportDropResumesOverWss` | `tls_pin_04_a_lease_held_through_a_drop_resumes_over_tls` |
| TLS-PIN-05 | Non-loopback cleartext bind | Refused without the explicit opt-in; loopback `ws://` keeps working. | `MainTest.tlsPin05ANonLoopbackBindServesCleartextOnlyWhenAllowed` | `tests::tls_pin_05_a_non_loopback_bind_serves_cleartext_only_when_allowed` |
| TLS-PIN-06 | A TLS 1.2-only client | Connects. | `JsseTlsFrontTest.onlyAeadSuitesAreNegotiated` (1.2-only handshakes with each AEAD suite). | `tls_pin_01_06_a_pinned_client_upgrades_over_tls_13_and_12` |
| TLS-PIN-07 | Peer address behind TLS termination | Rate limiting and the dashboard gate see the real peer. | `theAgentRecordsTheRealPeerNotTheRelay`, `theDashboardStillRefusesANonLoopbackPeerBehindTheFront` | Not applicable: rustls terminates in-process, so the peer address is native. |

**The Android agent** runs the Kotlin adapter's server and front unchanged: `JsseTlsFront` is
shared by the JVM and Android, and only the identity's storage differs (Android Keystore). What
only a device can show is checked on hardware: `./gradlew :e2e-runner:pinRun` drives `TLS-PIN-01`,
`02` and `06` against a running agent, the app's restart and **New identity** give `03`, and its
activity log shows the peer address for `07`.

**The iOS agent** runs the same server behind a Network.framework front of its own, so its scenarios
are checked the same way, on the simulator so far: `pinRun` for `01`, `02` and `06`, and the app's
relaunch and **New identity** for `03`. For `07`, the dashboard's own-device gate serves a request
over loopback and refuses one sent to the Mac's LAN address, which reaches the simulator's agent from a
non-loopback peer.

**The Apple client** pins in NSURLSession's challenge handler. No host test can stand a TLS server up
for it, so `01` and `02` are checked on the iOS simulator against the JVM agent; the SPKI it pins is
read by `certificateSpki`, which `CertificateSpkiTest` checks against the JDK.

**The Android client** pins through OkHttp: `OkHttpPinningTest`, an Android host test, runs
`TLS-PIN-01` and `02` against the Kotlin agent's front.

### 3.2 Agent pairing URI

How a client takes in everything it needs to reach an agent at once: the address, the bearer token
and the identity to pin. This is pairing a client with an agent, not BLE pairing (`Op.Pair`).

```
remoteble://<host>:<port>?token=<token>&fp=sha256:<hex>
```

1. The scheme is `remoteble`, compared case-insensitively. The authority is `host:port` with an
   explicit port; an IPv6 host is bracketed (`[fe80::1]:8080`) and carries no zone. There is no user
   information, path, or fragment.
2. `token` is the bearer token, percent-encoded as RFC 3986 UTF-8, every byte outside the unreserved
   set; `+` stands for itself. Absent for an agent that needs no token.
3. `fp` is the fingerprint of §3.1. Present exactly when the agent serves `wss://`: the client then
   connects to `wss://<host>:<port>/agent` and MUST pin it. Absent, the endpoint is
   `ws://<host>:<port>/agent`, and a client SHOULD say that the connection is not encrypted.
4. A client MUST refuse a repeated parameter and SHOULD ignore an unknown one, so a later version
   can add parameters.
5. The URI carries the token, so an agent shows or prints it only on request (a QR code behind a
   control, `--print-pairing`), never in a log. A client that is opened with one MUST ask the user
   before it replaces the agent it talks to, since any app or page can open a link.

`AgentPairing` in `:protocol` implements this; `AgentPairingTest` and the Rust agent's
`transport::pairing` tests write and read one shared example, so the two agents print the same URI
for the same pairing.

## 4. Handshake

On the WebSocket upgrade request:

1. **Authentication (optional, agent-configured).** If the agent is configured with a bearer
   token, it MUST require the header `Authorization: Bearer <token>` and MUST reject a missing
   or non-matching credential with HTTP **401** *before* completing the upgrade (the client
   never reaches a connected state). If no token is configured, the endpoint is open. The
   protocol defines no other identity/authorization system.
2. **Client identity (required for resume).** The client SHOULD send header
   **`X-RemoteBle-Client: <stable-id>`** — an opaque, stable string identifying the *client
   session*, generated once and re-sent **unchanged on every reconnect**. It is an identifier,
   **not** a credential. The agent MUST use it as the ownership key (§10). A client that omits
   it MUST still be served, but the agent MUST treat each of its connections as a distinct
   owner (such a client cannot resume a lease across a drop — §10.4).
3. The agent MAY assign its own per-connection id for logging/monitoring; that id is internal
   and MUST NOT be used as the ownership key.

This section covers the **transport-level** handshake only. The in-band **protocol** handshake —
version and capability negotiation via the `hello` / `server_hello` frames — happens after the
upgrade, over the established link (§5.3).

## 5. Serialization & message envelope

### 5.1 Codec

- The **canonical wire codec is CBOR**, as produced by kotlinx.serialization's CBOR format
  with **default class-discriminated polymorphism**: each polymorphic value carries a
  discriminator field **`type`** whose value is the type's `@SerialName` (the strings in §6),
  alongside that type's own fields. A **JSON** codec with the identical model is defined for
  debugging. Two peers MUST agree on one codec; the reference uses CBOR in production.
- All `@SerialName` discriminator strings in §6 are **frozen wire identity**. Changing,
  removing, or renaming one is a breaking change and MUST bump the spec major version.
- Unknown discriminators or fields: a decoder MAY reject a frame it cannot understand; it MUST
  NOT crash the connection for the *peer's* other frames. Producers MUST NOT emit types/fields
  not in this spec on a `1.x` link.

The JSON form of a `Command` is illustrative of the model (CBOR is the binary equivalent):

```json
{ "type": "cmd", "cid": 7, "op": { "type": "read",
  "device": { "value": "AA:BB:CC:DD:EE:FF" },
  "char": { "service": "180d…", "characteristic": "2a37…", "instance": 0 } } }
```

### 5.2 Envelope — `Frame`

Five frame types (discriminator `type`):

| `type` | Direction | Fields | Meaning |
|---|---|---|---|
| `cmd`   | client → agent | `cid: i64`, `op: Op` | A request (§7). |
| `reply` | agent → client | `cid: i64`, `result: OpResult` | The response to the `cmd` with the same `cid`. |
| `event` | agent → client | `event: AgentEvent` | Unsolicited (§8). |
| `hello` | client → agent | `minVersion: i32 = 1`, `maxVersion: i32 = 1`, `capabilities: [string] = []`, `identifierFormat?: string` | In-band handshake: the protocol-version range the client speaks and the capability strings it understands (§5.3). `identifierFormat` is one of §6.1's values. |
| `server_hello` | agent → client | `version: i32`, `capabilities: [string]`, `agentInfo?: string` | The agent's handshake answer: the chosen version and the negotiated capability set (§5.3). `agentInfo` is an optional human-readable engine/platform label for logs. |

Rules:
- `cid` is **client-assigned** and MUST be unique among the client's in-flight requests on a
  connection; the reference mints a per-session monotonically increasing `i64`. The agent MUST
  echo it verbatim in the matching `reply` and MUST NOT mint or reorder it.
- The agent MUST emit **exactly one** `reply` per `cmd` it accepts. (`Event`s carry no `cid`.)
- `Event`s are routed by ids inside the event (`scanId` / `subId` / `device`), not by `cid`.
- The `hello` frames carry no `cid`; a `hello` is answered by a `server_hello`, not a `reply`.

### 5.3 Handshake & capability negotiation (`hello` / `server_hello`)

Optional features beyond the §7/§8 baseline are gated by **capability strings** agreed in the
in-band `hello` exchange:

1. The client SHOULD send a `hello` as its first frame on every connection, declaring the
   protocol-version range it speaks and the capability strings it understands. A client
   requesting `identifier.translate` SHOULD also declare its `identifierFormat` (§6.1).
2. The agent MUST answer every `hello` with a `server_hello` carrying the protocol version it
   speaks and the negotiated capability set — `clientCapabilities ∩ agentSupported`. (With only
   protocol version 1 defined, the reference agents answer `1` unconditionally and do not yet
   inspect the client's declared range; version *selection* becomes meaningful only when a
   second protocol version exists. On a repeated `hello` the reply restates the first
   negotiation regardless of the range it declares — see first-hello-wins below.)
3. The agent MUST NOT advertise a capability it does not actually implement, and MUST NOT send
   a capability-gated event type to a client that has not negotiated that capability — an
   unnegotiated event type would break the client's decode loop. Negotiation does **not** gate
   op execution: an agent MAY serve a capability-specific op the client never negotiated (both
   reference agents do), and `UNSUPPORTED` (§9) signals only that the agent itself does not
   implement the op — so a client MUST gate capability-specific ops on the negotiated set
   rather than rely on rejection.

Properties:

- **Negotiation is lenient, not a gate.** A client MAY issue `cmd`s before — or without ever —
  sending a `hello`. The agent MUST serve such commands at the **v1 baseline**: empty
  capability set, untranslated handles. The baseline is read live, not latched per-command:
  an event stream opened before the hello (e.g. a scan) starts carrying translated handles
  once a later hello negotiates translation, so a client that interleaves commands with its
  `hello` must tolerate the switch — or simply send the `hello` first, as the reference
  client does.
- **First hello wins (per connection).** The negotiated set (and the §6.1 translation
  configuration) is fixed by the **first** `hello` the agent receives on a connection. A
  repeated `hello` MUST be answered idempotently — a `server_hello` carrying the
  already-negotiated set — and MUST NOT renegotiate: renegotiating mid-session could un-gate
  event types the client's decode loop no longer expects and invalidate handle translation
  already in force. A reconnect is a new connection and negotiates from scratch.
- **Unknown capability strings are harmless.** Capabilities are strings, not an enum: a decoder
  MUST accept capability strings it does not know; they simply never intersect. This is the
  forward-compat mechanism — new optional features ship without a version bump.
- The `hello` exchange carries **no auth credential or ownership id** — those stay on the
  upgrade headers (§4).

#### Agent-level versus backend-level capabilities

Every capability is one or the other, and the distinction decides what a client may assume when it
points the same command at a different agent.

- **Agent-level** capabilities are radio-independent: the agent implements them itself, over
  bookkeeping it already keeps. A conforming agent MUST advertise **all** of them, unconditionally
  — the backend has no say, and no host, platform, or radio library may narrow the set. Today these
  are `slots`, `scan.batch`, `identifier.translate`, `agent.status` (§6.2), `write.policy`, and
  `lease.holder` (§5.5).
- **Backend-level** capabilities describe what a host's radio can actually do, so they legitimately
  differ between an Android phone and a Linux box. But two agents on the **same host** MUST
  advertise the same backend-level set: a divergence there is a defect in one of them, not a
  platform difference. `descriptors`, `rssi`, `conn.priority`, `conn.params`, `pairing`, and
  `scan.fields` (§5.6) are backend-level.

Both rules are subordinate to rule 3 above: an agent that cannot honour an agent-level capability
MUST NOT advertise it, and MUST be treated as non-conforming until it can. Advertising a capability
one would answer `UNSUPPORTED` is worse than the gap it papers over, because a client cannot
discover the difference until the op fails.

Capability strings are defined where their feature is specified (this spec defines
`identifier.translate`, §6.1); the reference registry is
[`Capabilities.kt`](../protocol/src/commonMain/kotlin/dev/warsha/remoteble/protocol/Capabilities.kt)
in `:protocol`.

### 5.4 Per-principal write policy (capability `write.policy`)

An agent that implements `write.policy` MUST advertise it as an agent-level capability. The policy
is an optional, read-once startup configuration keyed by the authenticated principal. With no
configured policy source, every mutation remains allowed for compatibility. A configured policy
MUST deny an unlisted principal and a listed principal with no matching rule; malformed JSON,
unknown fields, unsupported schema versions, unknown principals, and invalid byte bounds MUST fail
startup before the listener or BLE backend starts. The reference agents treat a supplied blank or
whitespace-only policy path as unconfigured and emit a startup warning; an absent path is silent.

The current schema version is `1`. A valid policy JSON document has unique member names in every
object, a top-level `version`, and an optional `principals` object. Each principal may contain
`writes`, `descriptorWrites`, and `pairing`; no other members are valid. A write rule requires
`service` and `characteristic`, with optional `device` (defaulting to `"*"`), optional nullable
`maximumBytes` (a nonnegative signed 32-bit integer) and nullable `withResponse`. A descriptor rule
requires `service`, `characteristic`, and `descriptor`, with optional `device` (defaulting to `"*"`)
and optional nullable `maximumBytes`. `null` means unlimited and `0` permits only
an empty payload; the normal 512-byte operation ceiling still applies. UUID fields compare
case-insensitively to the wire form, and `"*"` is the only wildcard, independently in each field.

`device` matches the peripheral's **device handle** — the value the registry leases and
`agent.status` reports — case-insensitively, so an operator writes the identity the agent already
shows them. It is optional so that a policy written before the field existed keeps its meaning
unchanged; supplying it scopes a rule to one peripheral, which is what separates "this principal may
write this control point" from "…on its own device" on a shared rig.

The agent MUST authorize the lease before evaluating policy. It then evaluates `write`,
`descriptor-write`, `pair`, and `unpair` before invoking the backend; descriptor permission is
independent of characteristic-write permission. A policy refusal is `POLICY_DENIED` only for a
client that negotiated `write.policy`, otherwise it is the wire-safe `INVALID_REQUEST` fallback.
`agent.status.settings.writePolicyEnforced` reports whether a nonblank policy source was loaded.

Duplicate JSON member names are invalid and portable policy files MUST NOT rely on last-value
semantics. Reference-agent rejection of this invalid input is deferred hardening: Kotlin can retain
the last duplicate value, Rust rejects duplicate DTO fields, and duplicate principal-map behavior is
not guaranteed.

### 5.5 Lease-holder diagnostics (capability `lease.holder`)

An agent that refuses an op with `PERIPHERAL_BUSY` MUST name the holder in `AgentError.message`, and
MUST additionally populate the structured `AgentError.holder` (`principal`, optional `clientId`) for
a client that negotiated `lease.holder`. An agent MUST NOT send `holder` to a client that did not:
the error frame is decoded strictly, so an unrecognized key fails the decode of the whole frame
rather than being ignored — the same hazard that gates `RADIO_OFF` and `POLICY_DENIED`, reached
through an unknown key instead of an unknown enum name.

Disclosure is scoped to the caller, and both renderings MUST reflect the same decision:

| Holder relative to the caller | `principal` | `clientId` |
|---|---|---|
| Same principal | disclosed | disclosed |
| Another principal, operator scope | disclosed | disclosed |
| Another principal, no operator scope | disclosed | withheld |

A principal name is operator-assigned and already shared context between tenants of one agent; a
client id is chosen by the client and can carry a hostname or username it never intended to publish.

Both fields carry text the *holder* chose and are rendered by whatever client was refused — a
terminal, a log, a coding agent's context. An agent MUST therefore length-bound them and escape
control characters, including the bidirectional overrides and line separators an `isISOControl`-style
check misses, in the structured field exactly as in the message. A machine-readable field is *more*
likely to be logged or forwarded verbatim, so it is not the place to relax this.

### 5.6 Scan fields (capability `scan.fields`)

`AdvertisementDto` carries four fields beyond the v1 baseline: `serviceData` (a map from the full
128-bit service UUID, written as `serviceUuids` writes it, to the bytes), `txPower` (dBm, in
-127..127), `isConnectable`, and `peripheralName` (the name the agent's platform remembers, which can
differ from the advertised `name`). An agent whose backend reads any of them from its radio SHOULD
advertise `scan.fields` and fill each field it can.

An agent MUST NOT send any of the four to a client that did not negotiate `scan.fields`, in a
`scan.result` or a `scan.batch`, and MUST leave each off the wire when it has nothing for it rather
than sending an empty map or a null: advertisement frames are decoded strictly, so a v1 client fails
the whole frame over an unknown key, even an empty one. The fallback is the v1 advertisement itself.

Even when negotiated, each field says only what the platform reports, and a client MUST read an
absent field as "not reported", never as "false" or "none". Coverage today:

| Agent backend | `serviceData` | `txPower` | `isConnectable` | `peripheralName` |
|---|---|---|---|---|
| Kotlin, Android | every entry (from the raw record) | ✅ | ✅ | ✅ |
| Kotlin, iOS and JVM | entries for advertised service UUIDs only | ✅ | iOS ✅, JVM absent | ✅ |
| Rust (btleplug) | every entry | ✅ (macOS since btleplug 0.12) | absent | absent |
| Simulation | as the profile declares | as declared | as declared | absent |

Kable exposes service data on Apple and through btleplug only as a lookup by UUID, so the Kotlin
agent cannot list entries for UUIDs it was not told about; the Rust agent reads btleplug's map
directly. Manufacturer data is part of the v1 baseline and is not gated; the same lookup limit means
the Kotlin JVM agent sends only the first manufacturer entry (Kable keeps btleplug's map private),
where Android and the Rust agent send every entry. CoreBluetooth reports a single manufacturer
entry, so the iOS agent sends all there is.

## 6. Identifiers

| Id | Assigned by | Scope | Rules |
|---|---|---|---|
| `cid` | client | one connection | §5.2. Reply echoes it. |
| `DeviceHandle.value` | **agent** | agent | Opaque token (a MAC, a CoreBluetooth UUID, …). The client MUST treat it as **opaque** and MUST NOT parse, construct, or assume a format. The client MUST obtain it from a scan result (`AdvertisementDto.device`) or a handle it already holds. |
| `scanId` / `subId` | client | client session | **Session-global**, not per-peripheral — unique across the whole client session so two streams never collide. The client MUST reuse the *same* id when replaying a stream (§9). |

### 6.1 Handle translation (capability `identifier.translate`)

A `DeviceHandle.value` is minted in the **agent's** platform format, which a client on a different
platform may be unable to represent as its own local identifier. The optional, additive
`identifier.translate` capability lets the agent translate handles into the client's format:

- The client MAY request `identifier.translate` and declare its local format via the
  `hello` frame's `identifierFormat` field (§5.3) — one of `STRING`, `UUID`, `MAC_ADDRESS`, `BLUEZ_JSON`
  (a client that omits the field or the capability gets untranslated handles).
- When the capability is negotiated, the agent MUST mint every **outgoing** `DeviceHandle.value`
  (in `scan.result`/`scan.batch`, `conn.state`, `bond.state`) in the client's declared format, and
  MUST reverse-map handles on **incoming** ops back to the real radio device so routing is
  unaffected. The mapping MUST be stable for a given real handle within the client session.
- A handle issued on a connection MUST keep mapping to its device for the rest of that connection,
  including after the peripheral drops or is disconnected: the client still holds it and may connect
  again without another scan. Whether the radio can still reach the device is a separate matter. An
  agent MAY bound the table (the reference agents keep 4096 entries and discard the one used longest
  ago).
- Translation is a per-client concern; the value stays **opaque** to the client (§6). Handles are
  still not comparable across clients — `.handle` semantics are unchanged.
- An agent MAY offer a **strict mode** in which it passes handles through untranslated even when the
  capability is negotiated (a diagnostic aid to surface client/agent format mismatches). Absent the
  capability, or under strict mode, a client whose local type can't hold the format MUST fall back
  to using the handle as opaque identity.
- **Resume interaction (leases, §10).** A reconnecting client replays ops carrying the translated
  handles its *previous* connection was issued. Translation synthesis is one-way, so an agent that
  implements both this capability and ownership leases MUST re-establish the reverse mappings for
  the leases the reconnecting client still holds — the reference agents re-mint them
  deterministically from the held real handles when the `hello` configures translation. Without
  this, reconcile-on-reconnect silently fails for translated clients.
- **Handles kept from an earlier connection.** An agent SHOULD also recognise a handle that it
  issued on an earlier connection and that no lease covers, so a relaunched client can connect
  without another scan. It does so by synthesizing the handles of the devices it knows and
  comparing. The reference agents remember the 4096 most recently used devices from scan results
  sent to translated clients; a handle that only a client has named SHOULD NOT be remembered.
  After an agent restart that memory is empty, so a translated client must rescan (a documented
  limitation), unless the agent knows its devices some other way.

This is a backward-compatible `1.x` addition: peers that don't name the capability are unaffected.

### 6.2 Agent status (capability `agent.status`)

The `agent.status` op answers, over the session a client already has, what the agent is and what it
currently holds. **Agent-level** (§5.3): every field comes from bookkeeping the agent already keeps,
so no host or radio library may narrow it, and a conforming agent MUST advertise it.

Request `agent.status` carries **no fields** — the reply is scoped by *who is asking*, which the
authenticated session already establishes, not by anything the client could request. Its wire
payload is an empty map (`["agent.status", {}]`).

Reply payload `status` (`Ok{ status }`):

| Field | Type | Meaning |
|---|---|---|
| `agentInfo?` | string | The same engine/platform label `server_hello` carries. |
| `protocolVersion` | i32 = 1 | The version this agent speaks. |
| `uptimeMs` | i64 | How long this agent process has been serving. |
| `settings` | object | `leaseGraceMs`, `transportGraceMs`, `exclusiveByDefault`, `scanConcurrency` (the mode's lowercased name), `strictIdentifiers`, `writePolicyEnforced`. The values **in force**, not the defaults. |
| `slots` | `{ free: i32, total: i32 }` | Host occupancy, agent-global and lease-aware — the same accounting `conn.slots` reports (§8). |
| `connectedClients` | i32 | Live client sessions, across every principal. |
| `leases` | `[LeaseStatus]` | The leases this caller may see in full — see disclosure below. |
| `otherLeases` | i32 = 0 | Leases held by someone else and therefore absent from `leases`. |
| `operatorScope` | bool = false | Whether this caller presented valid operator scope. |

`LeaseStatus` = `{ handle: string, name?: string, holder?: string, mine: bool = false,
connected: bool, inGrace: bool, remainingGraceMs?: i64 }`. `handle` MUST be minted in the caller's
identifier format (§6.1) like any other outgoing handle, so a handle read here is routable in the
caller's next op. `remainingGraceMs` MUST be present whenever `inGrace` is true, and MUST NOT be
negative — a past-due timer reports `0`.

#### Disclosure

A lease's holder is another tenant's identity, so what a caller may see depends on who is asking —
the same question `PERIPHERAL_BUSY` answers (§10.1), decided by the same policy.

- A caller **without** operator scope MUST receive only the leases its own session key holds. Every
  other lease MUST be reducible to `otherLeases` and the aggregate `slots` count, which together
  answer "can I connect?" without naming anyone.
- A caller **with** operator scope MUST receive every lease, each with `holder` named.
- `holder` is `principal` alone, or `principal/clientId` where the caller is entitled to the client
  id: its own principal's, or any principal's under operator scope. It MUST be length-bounded and
  control-character escaped at the point of disclosure — both halves are text the *holder* chose and
  the string is rendered by whatever received it.

**Operator scope** is presented on the WebSocket upgrade as `X-RemoteBle-Operator: Bearer <secret>`,
validated against a credential the agent MUST require to be **distinct from every client
credential** — a normal bearer token must not silently gain operator reach. An absent or wrong value
MUST NOT fail the connection: the session proceeds at normal scope and reports `operatorScope:
false`, so a client that asked for operator-only fields without the secret can tell that apart from
an unreachable agent, or one too old to advertise the capability at all.

#### Why not HTTP

An agent MAY additionally expose a versioned `GET /api/v1/status`, but MUST NOT treat it as the
contract: the JVM agent's `/api/state` is a loopback-gated plaintext dashboard feed whose schema is
not a compatibility surface, and `agent-rs` runs no HTTP server at all. A status surface that
reaches one of three agent implementations, on localhost only, does not answer the question the op
exists for. The reference agents implement the op and nothing else.

## 7. Operations (`Op`)

Every `Op` is a variant of `Command.op`. The agent MUST implement all of them. Unless stated,
a successful op replies `OpResult.Ok` with no payload; failures reply `OpResult.Err` (§9).

**Stream-opening ops MUST be acknowledged before they deliver.** For `scan.start` and
`observe.start`, the agent MUST write the op's `Reply` to the transport **before** any event that op
produces — a `scan.result`/`scan.result.batch` for that `scanId`, or a `notification` for that
`subId`. A client must never receive results for a stream it has not yet been told was admitted, and
one that reads its reply before switching to event handling would otherwise lose the stream's first
result outright.

This is observable wherever a stream can produce a result immediately: a guaranteed-mode
`scan.start` delivers its replay cache synchronously at admission, and a characteristic may notify
on subscribe. Admission itself still happens while handling the command — the ordering and fencing
rules below depend on it — so agents defer *delivery*, not registration.

The rule holds in **every** scan-concurrency mode, `uncontrolled` included: a mode selects how
scans share the radio, not whether the client can trust the frame order.

| `type` | Fields | Agent MUST | Reply payload |
|---|---|---|---|
| `scan.start` | `scanId: i64`, `filters: [ScanFilter]` | Begin scanning; emit a `scan.result` event (§8) per matching advertisement, tagged with `scanId`. Starting a `scanId` already active MUST replace (cancel + restart) it — **replay-safe**. The agent MUST apply `scan.start`/`scan.stop` for the **same** `scanId` in the order it received their `cmd`s, even when handling commands concurrently, so a client may pipeline a replacement without awaiting the first reply. Different `scanId`s need not be ordered. | `Ok` |
| `scan.stop` | `scanId: i64` | Stop the scan for `scanId` (no-op if unknown). Same-`scanId` receive ordering applies as for `scan.start`. | `Ok` |
| `connect` | `device: DeviceHandle` | Acquire ownership (§10) then establish the GATT connection. On success emit `conn.state = CONNECTED`. Connecting an already-connected device **owned by the same client** MUST be an **idempotent** `Ok` (no re-emit). | `Ok` |
| `disconnect` | `device: DeviceHandle` | Tear down the GATT link; emit `conn.state = DISCONNECTED`; start the lease release grace (§10.3). | `Ok` |
| `discover` | `device: DeviceHandle` | Discover services + characteristics. | `Ok{ services }` (`Services`) |
| `read` | `device`, `char: CharRef` | Read the characteristic value. | `Ok{ bytes }` (`Bytes`) |
| `write` | `device`, `char`, `value: bytes`, `withResponse: bool` | Write. `withResponse=false` is write-without-response (best-effort; no completion guarantee). The agent MUST apply writes to the **same** `device` in the order it received their `cmd`s, even when handling commands concurrently — a client may pipeline write-without-response writes without awaiting each reply, and relies on submission order reaching the radio. Writes to different devices need not be ordered. | `Ok` |
| `mtu` | `device`, `mtu: i32` | Request an MTU change; reply the negotiated value. | `Ok{ mtu }` (`Mtu`) |
| `observe.start` | `subId: i64`, `device`, `char` | Subscribe (CCCD); emit a `notification` event per value, tagged with `subId`. Re-issuing an active `subId` MUST replace it — **replay-safe**. | `Ok` |
| `observe.stop` | `subId: i64` | Unsubscribe `subId` (no-op if unknown). | `Ok` |

### Scan concurrency modes

An agent advertises exactly one of `scan.concurrency.multiplexed`,
`scan.concurrency.single`, or `scan.concurrency.uncontrolled`. In `multiplexed` and `single`,
logical scan ownership is `(stable client key, scanId)` and survives a transport drop through the
configured grace; replay of the same key rebinds it, while stale stop/expiry actions are no-ops.
`multiplexed` guarantees agent-side filter correctness and lifecycle isolation with bounded
best-effort delivery, not discovery completeness equal to an independent Apple scan. `single`
refuses a different key without disturbing its incumbent. `SCAN_UNAVAILABLE` is sent only when
`scan.concurrency.single` was negotiated; otherwise the legacy `AGENT_BUSY` error is used.
`uncontrolled` makes no cross-scan isolation guarantee.

`CharRef` = `{ service: uuid-string, characteristic: uuid-string, instance: i32=0 }`; `instance`
disambiguates duplicate-UUID characteristics. `ScanFilter` = `{ service?: uuid-string, name?: string }`.

Idempotency requirements (`connect`, `observe.start`, `scan.start`) exist so a client's
reconcile (§9) is safe whether or not the agent retained state across a blip.

## 8. Events (`AgentEvent`)

Unsolicited, agent → client, inside an `event` frame (discriminator `type`):

| `type` | Fields | When |
|---|---|---|
| `scan.result` | `scanId: i64`, `advertisement: AdvertisementDto` | One per (de-duplicated) advertisement matching an active scan. |
| `notification` | `subId: i64`, `value: bytes` | One per characteristic notification/indication on an active subscription. |
| `conn.state` | `device: DeviceHandle`, `state: BleConnState`, `reason?: AgentError` | The **physical** BLE link state changed. |

- `BleConnState` ∈ `{ CONNECTING, CONNECTED, DISCONNECTING, DISCONNECTED }`.
- `AdvertisementDto` = `{ device: DeviceHandle, name?: string, rssi: i32, serviceUuids: [uuid-string]=[], manufacturerData: { i32 → bytes }={} }`. The agent **mints** `device` here.
- `conn.state` reflects the **BLE** link only. It is independent of the transport (§9). The
  agent MUST NOT emit a synthetic BLE state change merely because the transport dropped.

## 9. Result & error model

`OpResult` is `Ok{ payload?: ResultPayload }` (`type:"ok"`) or `Err{ error: AgentError }`
(`type:"err"`). `ResultPayload` variants: `bytes` (`{value: bytes}`), `services`
(`{services: [ServiceNode]}`), `mtu` (`{mtu: i32}`). `ServiceNode = {uuid, characteristics:
[CharNode]}`; `CharNode = {uuid, properties: i32, descriptors: [uuid-string]=[]}` where
`properties` is the standard GATT property bitmask.

`AgentError = { kind: ErrorKind, gattStatus?: i32, message?: string }`. The taxonomy splits on
**did the call reach the radio** — this is the information a caller needs to decide whether a
retry could help:

| `kind` | Group | Minted by | Meaning |
|---|---|---|---|
| `CONNECTION_FAILED` | reached radio | agent | The radio tried and the link failed. |
| `DISCONNECTED` | reached radio | agent | Operated on a link that dropped. |
| `GATT_ERROR` | reached radio | agent | Generic GATT-layer failure (`gattStatus` MAY be set). |
| `READ_FAILED` | reached radio | agent | Read rejected/failed at the peer. |
| `WRITE_FAILED` | reached radio | agent | Write rejected/failed at the peer. |
| `CHARACTERISTIC_NOT_FOUND` | reached radio | agent | `CharRef` did not resolve. |
| `NOT_CONNECTED` | reached radio | agent | Op needs a connection that isn't established. |
| `UNKNOWN_DEVICE` | never reached | agent | `DeviceHandle` not known to the agent. |
| `NO_CONNECTION_SLOT` | never reached | agent | The agent's per-client connection cap is full. |
| `PERIPHERAL_BUSY` | never reached | agent | The peripheral is owned by **another** client (§10). |
| `POLICY_DENIED` | never reached | agent | A configured per-principal write policy refused the mutation; emitted only after negotiating `write.policy`. |
| `AGENT_BUSY` | never reached | agent | The agent transiently cannot service the op. |
| `UNSUPPORTED` | never reached | agent | The op/feature isn't supported by this agent. |
| `TIMEOUT` | never reached | **client** | No reply within the client's deadline (§11). |
| `TRANSPORT_LOST` | never reached | **client** | The link dropped with the request in flight. |

Rules:
- The agent MUST NOT emit `TIMEOUT` or `TRANSPORT_LOST` — by definition they describe the agent
  being *unreachable*, so the client mints them locally; everything else originates at the agent.
- `gattStatus` MUST only be present for "reached radio" kinds, carrying the raw BLE-stack status.
- The ungated `ErrorKind` set is frozen for `1.x`; a new wire-breaking kind MUST be capability-gated
  and have a pre-existing fallback for clients that did not negotiate it. `POLICY_DENIED`, for
  example, is gated by `write.policy` and falls back to `INVALID_REQUEST`. Clients MUST treat an
  unknown kind as a generic failure (fail the op; do not crash).

## 10. Peripheral ownership & leasing

BLE permits only one central↔peripheral link, and all clients share the agent's one radio. The
agent therefore **leases** each peripheral to one client at a time. This is the agent's core
stateful responsibility; an agent MUST implement it.

### 10.1 Exclusivity
- Each peripheral is **exclusive by default**: while client A holds a peripheral's lease, a
  `connect` from any other client B MUST be rejected with `PERIPHERAL_BUSY` **before** any radio
  call. `connect` by the current owner is idempotent `Ok` (§7).
- For the 0.9.0 conformance surface, exclusivity MUST remain enabled. A shared-mode extension is
  conformant only if it records every participant, scopes each participant's streams and grace,
  fans out physical disconnects, and tears down the physical link only after the last participant
  departs. Granting an untracked "guest" is non-conformant. The reference implementations MUST
  use exclusive mode in 0.9.0 until that model is implemented under the 0.9.1 plan.

### 10.2 Lease model
The lease lifecycle is uniform: an **"owner temporarily gone"** event schedules a per-lease
release timer; an **"owner back"** event cancels it. The cause only sets the delay and whether
the radio link is kept warm.

### 10.3 BLE-disconnect grace (`leaseGrace`)
On a BLE disconnect of an owned peripheral — explicit `disconnect` **or** an unsolicited drop
(the agent SHOULD detect these; the reference polls connection state) — the agent MUST schedule
release after a configurable `leaseGrace` (reference default **10 s**). If the owner reconnects
the peripheral within the window, the lease MUST persist; otherwise the agent MUST release it
(making it available to others). This debounces flaps and quick disconnect/reconnect cycles.

### 10.4 Transport-drop grace (`transportGrace`) & resume
When a client's **transport** (WebSocket) drops, the agent:
- MUST NOT immediately surrender the client's leases; it MUST keep the **radio link warm** and
  schedule release after a configurable `transportGrace` (reference default **120 s**, sized for
  clients that run one command per process and resume on the next).
- MUST allow a client that **reconnects with the same `X-RemoteBle-Client` id within the window**
  to **resume** — re-acquiring its own leases (its replayed `connect`s succeed as the owner, with
  no re-pair/rediscovery), which cancels the pending release.
- MUST NOT re-drive the radio for a resumed lease whose link is still up. A replayed `connect` on
  such a lease is an **idempotent success**: the agent replies `Ok` and emits
  `ConnectionState(CONNECTED)` without calling its backend's connect. "Keep the link warm" is the
  whole point of the window, and an agent that reconnected anyway would satisfy the letter of the
  two clauses above while charging every resuming client a full physical reconnect and
  rediscovery — the exact cost the window exists to avoid, and invisible to the client, which sees
  a slow `Ok` either way. Note that per-connection state cannot decide this, because a resuming
  client is by definition a new connection; the lease is what knows.
- MUST release (and tear down the warm link) if no matching client returns before expiry.

Resume therefore **requires** the client identity of §4.2. A client that sends no identity
cannot be recognized on return; the agent MUST still release such a client's leases after
`transportGrace`, but a different connection from that client will be treated as a new owner
(and blocked by §10.1 until the grace elapses).

### 10.5 Configuration
`leaseGrace` and `transportGrace` MUST be operator-configurable. A conformant implementation may
expose ownership mode only after it implements the participant rules in §10.1. Specific knob
names/UI are not normative; the *behaviors* above are.

## 11. Client obligations (reconnect, reconcile, timeouts)

These hold up the agent guarantees above; a conformant client MUST:

1. **Identity.** Send a stable `X-RemoteBle-Client` id, unchanged across reconnects (§4.2), to
   be eligible for resume (§10.4).
2. **Reconcile on reconnect.** After the transport reconnects, re-issue — with their **original
   `scanId`/`subId`** — every `connect`, `observe.start`, and `scan.start` it believes is live.
   This relies on the agent's idempotency (§7). The replay set MUST be built from **successful**
   ops only, and a `disconnect` MUST drop that device's subscriptions from it.
3. **Timeouts.** Apply a per-request deadline and, on expiry, mint `TIMEOUT` locally (§9). On
   transport drop, fail all in-flight requests with `TRANSPORT_LOST`. The reference uses
   per-op-class deadlines (connect ~30 s, discover ~20 s, ordinary ops ~15 s) tuned for the
   relayed worst case; exact values are the client's choice.
4. **Two state machines.** Keep transport state and BLE state distinct (§8); a transport blip
   MUST NOT be surfaced as a BLE disconnect.

An agent MUST NOT assume a client does more than this, and MUST remain correct if a client
reconnects without reconciling (it simply forfeits resume).

## 12. Optional features (non-normative)

These do not affect conformance; an agent MAY provide them:
- A **status/observability surface** (the reference serves an HTTP dashboard at `/` and
  `GET /api/state`, plus the per-peripheral exclusivity toggle). Such a surface MUST be
  read-mostly and MUST NOT let a client bypass §10.
- Additional `Op`s/fields **beyond** this spec — only on a link that has negotiated a higher
  minor version both peers understand (§13). On a plain `1.0` link they MUST NOT appear.

## 13. Conformance checklists

**An agent MUST:**
- [ ] Serve binary, one-frame-per-message framing over the agreed transport (§3).
- [ ] Enforce bearer auth when configured (401 pre-upgrade) and accept the client-id header (§4).
- [ ] Encode/decode all §6 types with the frozen `@SerialName` discriminators and `type` key (§5).
- [ ] Echo `cid`; emit exactly one `reply` per accepted `cmd` (§5.2).
- [ ] Answer every `hello` with the negotiated intersection; first hello wins (a repeated
      `hello` MUST NOT renegotiate); serve pre-hello commands at the v1 baseline; never emit
      an unnegotiated capability-gated event (§5.3).
- [ ] Implement every `Op` with the stated semantics, payloads, and idempotency (§7).
- [ ] Emit `scan.result` / `notification` / `conn.state` events as specified; keep BLE state
      independent of transport state (§8).
- [ ] Use the §9 error taxonomy; never mint `TIMEOUT` / `TRANSPORT_LOST`; set `gattStatus` only
      for reached-radio kinds.
- [ ] Enforce exclusive ownership with `PERIPHERAL_BUSY`; do not expose shared mode without the
      participant model required by §10; honor `leaseGrace`, `transportGrace`, and identity-based
      resume (§10).

**A client MUST:**
- [ ] Treat `DeviceHandle` as opaque and obtain it from the agent (§6).
- [ ] Assign unique `cid`s and session-global `scanId`/`subId`; reuse ids when replaying (§6, §9).
- [ ] Send a stable client-id header to be resume-eligible (§4.2, §10.4).
- [ ] Reconcile on reconnect and mint `TIMEOUT`/`TRANSPORT_LOST` locally (§11).

## 14. Versioning

This spec is versioned `MAJOR.MINOR`.
- **MAJOR** bumps on any breaking wire change: a changed/removed `@SerialName`, a changed field
  meaning, or a changed mandatory behavior. Implementations of different MAJOR versions are not
  interoperable.
- **MINOR** bumps on backward-compatible additions (new `Op`/`ErrorKind`/event/field that older
  peers can ignore). A `1.x` agent and a `1.y` client MUST interoperate at the lower minor: each
  MUST ignore unknown additive types/fields rather than fail the connection.

The reference implementation tracks the latest `1.x`. When in doubt, the wire types in
[`:protocol`](../protocol/src/commonMain/kotlin/dev/warsha/remoteble/protocol) are the source of
truth for *shape*; this document is the source of truth for *behavior*.
