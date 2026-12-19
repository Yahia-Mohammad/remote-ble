package dev.warsha.remoteble.agent

import dev.warsha.remoteble.log.Logger
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import dev.warsha.remoteble.protocol.AgentPairing
import kotlin.io.encoding.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The agent's live status dashboard: a single responsive (mobile-friendly) HTML page
 * served at `/`, backed by a JSON snapshot at `/api/state` that the page polls. Shows
 * connected RemoteBLE clients, peripheral ownership, and a rolling activity log.
 *
 * Read-only status surface. Management mutations are deliberately absent in the 0.9.0 release:
 * shared-mode and live dashboard settings are not safe to expose without an authenticated operator
 * plane. Every route still requires a separate operator credential because the read surface exposes
 * client addresses, device names/handles, ownership, and activity.
 */
internal fun Routing.dashboardRoutes(
    monitor: AgentMonitor,
    operatorCredentials: ClientCredentials,
    authLimiter: FailedAuthLimiter,
    registry: PeripheralRegistry? = null,
    strictMode: StrictModeState? = null,
    allowRemoteDashboard: Boolean = false,
    qrSvg: ((String) -> String)? = null,
    pairings: () -> List<Pair<String?, AgentPairing>> = { emptyList() },
) {
    get("/") {
        if (!call.allowedOrigin(allowRemoteDashboard)) return@get
        if (!call.requireOperator(operatorCredentials, authLimiter)) return@get
        call.respondText(DASHBOARD_HTML, ContentType.Text.Html)
    }
    get("/api/state") {
        if (!call.allowedOrigin(allowRemoteDashboard)) return@get
        if (!call.requireOperator(operatorCredentials, authLimiter)) return@get
        val leases = registry?.snapshot().orEmpty()
        call.respondText(monitor.snapshotJson(leases, registry?.settings()), ContentType.Application.Json)
    }
    // Identifier strict-mode status. There is intentionally no mutation endpoint in 0.9.0.
    get("/api/strict") {
        if (!call.allowedOrigin(allowRemoteDashboard)) return@get
        if (!call.requireOperator(operatorCredentials, authLimiter)) return@get
        if (strictMode == null) call.respond(HttpStatusCode.NotFound)
        else call.respondText(strictMode.enabled.toString())
    }
    // The pairing code clients scan: it carries the client token, which the operator may hand out.
    // Fetched only when the operator asks to see it, never part of the polled state.
    get("/api/pairing") {
        if (!call.allowedOrigin(allowRemoteDashboard)) return@get
        if (!call.requireOperator(operatorCredentials, authLimiter)) return@get
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val views = pairings().map { (principal, pairing) ->
            PairingView(principal, pairing.toUri(), pairing.encrypted, qrSvg?.invoke(pairing.toUri()))
        }
        call.respondText(pairingJson.encodeToString(views), ContentType.Application.Json)
    }
    get("/api/log-level") {
        if (!call.allowedOrigin(allowRemoteDashboard)) return@get
        if (!call.requireOperator(operatorCredentials, authLimiter)) return@get
        call.respondText(Logger.level?.name?.lowercase() ?: "off")
    }
}

@Serializable
// [svg] is null when the host supplied no QR renderer (see AgentWebSocketServer.pairingQrSvg).
private data class PairingView(val principal: String?, val uri: String, val encrypted: Boolean, val svg: String?)

private val pairingJson = Json

/**
 * Whether this request may see the dashboard at all, **before** any credential is considered.
 *
 * The dashboard is the agent's high-privilege plane: it exposes every client's address, every
 * peripheral lease and the activity log. It is also served over the same **unencrypted** HTTP the
 * agent already uses for `ws://`, so a LAN-reachable dashboard puts the operator token — and the
 * responses — in the clear for anyone on the network. The desktop agent already refuses this shape by
 * default (`Main.kt` requires a credential for a non-loopback bind and gates the insecure case behind
 * `REMOTE_BLE_ALLOW_INSECURE_LAN`); this is the same policy applied to the dashboard plane, which
 * matters most on mobile, where the agent deliberately binds all interfaces and no TLS-terminating
 * proxy can sit in front of it — Ktor's CIO server has no TLS support on Kotlin/Native at all.
 *
 * Default: loopback only. The dashboard is still reachable from the device's own browser, or through
 * a USB tunnel (`adb forward tcp:8080 tcp:8080` on Android, `iproxy` on iOS) which costs nothing and
 * keeps the secret off the network. [allowRemoteDashboard] is the deliberate, documented opt-out.
 *
 * **404, not 403** — consistent with an unconfigured operator credential, and it does not advertise
 * that a dashboard exists here.
 *
 * The check is sound because [peer] is the real TCP peer: a source address cannot be forged through a
 * completed handshake. Behind a [TlsFront] every request reaches CIO from loopback, so [peer] resolves
 * the relayed connection through the front's registry instead; reading `request.origin` here would
 * open the dashboard to the whole network. That holds only while Ktor's `ForwardedHeaders` plugin is
 * **not** installed — it isn't, and installing it would make this attacker-controlled.
 */
private suspend fun ApplicationCall.allowedOrigin(allowRemoteDashboard: Boolean): Boolean {
    if (allowRemoteDashboard || peer.host.isLoopback()) return true
    Logger.warn(LogTags.SERVER) {
        "dashboard request from a non-loopback address refused; tunnel to it, or opt in explicitly"
    }
    respond(HttpStatusCode.NotFound)
    return false
}

/** IPv4/IPv6 loopback, including the IPv4-mapped form a dual-stack listener reports. */
internal fun String.isLoopback(): Boolean =
    this == "localhost" || this == "::1" || this == "0:0:0:0:0:0:0:1" ||
        startsWith("127.") || removePrefix("::ffff:").startsWith("127.")

@OptIn(ExperimentalEncodingApi::class)
private suspend fun ApplicationCall.requireOperator(
    credentials: ClientCredentials,
    authLimiter: FailedAuthLimiter,
): Boolean {
    val authorization = request.headers[HttpHeaders.Authorization]
    val bearer = authorization?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")
    // Browsers persist a successful same-origin Basic challenge and then attach it to the
    // dashboard's fetches, so the protected HTML page remains usable without putting a secret in
    // its source, URL, or local storage. Bearer is also accepted for scripted operators.
    val basic = authorization?.takeIf { it.startsWith("Basic ") }
        ?.removePrefix("Basic ")
        ?.let { encoded ->
            runCatching { Base64.decode(encoded).decodeToString() }.getOrNull()
                ?.let { decoded ->
                    decoded.removePrefix("operator:")
                        .takeIf { decoded.startsWith("operator:") && it.isNotEmpty() }
                }
        }
    val candidate = bearer ?: basic
    // Asked before the credential, so a peer over its budget is refused even when it guesses right.
    if (candidate != null) {
        val admission = authLimiter.admit(peer.host)
        if (!admission.allowed) {
            if (admission.shouldLog) {
                Logger.warn(LogTags.SERVER) { "operator rejected: authentication rate limited (429)" }
            }
            respond(HttpStatusCode.TooManyRequests)
            return false
        }
    }
    if (candidate != null && credentials.authenticate("Bearer $candidate") != null) return true
    // Only a *provided but wrong* credential is a brute-force attempt worth rate-limiting; a missing
    // credential is the normal first leg of the Basic challenge and must not lock out an operator.
    if (candidate != null) {
        val decision = authLimiter.recordFailure(peer.host)
        if (!decision.allowed) {
            if (decision.shouldLog) {
                Logger.warn(LogTags.SERVER) { "operator rejected: authentication rate limited (429)" }
            }
            respond(HttpStatusCode.TooManyRequests)
            return false
        }
    }
    response.headers.append(HttpHeaders.WWWAuthenticate, "Basic realm=\"RemoteBLE Operator\"")
    respond(HttpStatusCode.Unauthorized)
    return false
}

private val DASHBOARD_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>RemoteBLE Agent</title>
<style>
  :root {
    --bg:#0d1117; --panel:#161b22; --border:#30363d; --text:#e6edf3;
    --muted:#8b949e; --accent:#3fb950; --accent2:#58a6ff; --warn:#d29922; --mono:ui-monospace,SFMono-Regular,Menlo,monospace;
  }
  * { box-sizing:border-box; }
  body { margin:0; background:var(--bg); color:var(--text);
    font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Helvetica,Arial,sans-serif; }
  header { position:sticky; top:0; background:var(--panel); border-bottom:1px solid var(--border);
    padding:12px 16px; display:flex; align-items:center; gap:12px; flex-wrap:wrap; z-index:10; }
  header h1 { font-size:16px; margin:0; display:flex; align-items:center; gap:8px; }
  .dot { width:9px; height:9px; border-radius:50%; background:var(--accent); box-shadow:0 0 8px var(--accent); }
  .dot.stale { background:var(--warn); box-shadow:0 0 8px var(--warn); }
  .stats { margin-left:auto; display:flex; gap:16px; flex-wrap:wrap; font-size:13px; color:var(--muted); }
  .stats b { color:var(--text); }
  main { padding:16px; display:grid; gap:16px; grid-template-columns:1fr 1fr; max-width:1200px; margin:0 auto; }
  .panel { background:var(--panel); border:1px solid var(--border); border-radius:10px; overflow:hidden; }
  .panel.full { grid-column:1 / -1; }
  .panel h2 { font-size:13px; text-transform:uppercase; letter-spacing:.05em; color:var(--muted);
    margin:0; padding:12px 14px; border-bottom:1px solid var(--border); display:flex; justify-content:space-between; }
  .panel h2 .count { color:var(--accent2); }
  .rows { padding:6px 0; max-height:46vh; overflow:auto; }
  .row { padding:9px 14px; border-bottom:1px solid #21262d; display:flex; align-items:baseline; gap:10px; }
  .row:last-child { border-bottom:none; }
  .row .name { font-weight:600; }
  .row .meta { color:var(--muted); font-size:12px; font-family:var(--mono); }
  .row .ago { margin-left:auto; color:var(--muted); font-size:12px; white-space:nowrap; }
  .empty { padding:22px 14px; color:var(--muted); font-size:13px; text-align:center; }
  .row.grace { opacity:.55; }
  .tag { font-size:11px; padding:1px 6px; border-radius:10px; border:1px solid var(--border); color:var(--muted); }
  .tag.excl { color:var(--warn); border-color:var(--warn); }
  .tag.grace { color:var(--warn); border-color:var(--warn); }
  .log { font-family:var(--mono); font-size:12.5px; }
  .log .row { padding:5px 14px; border-bottom:none; }
  .log .t { color:var(--muted); }
  pre { margin:0; }
  .pair { padding:12px 14px; font-size:13px; color:var(--muted); }
  .pair button { background:var(--bg); color:var(--accent2); border:1px solid var(--border); border-radius:6px;
    padding:6px 12px; font-size:13px; cursor:pointer; }
  .codes { display:flex; flex-wrap:wrap; gap:16px; margin-top:12px; }
  .code { max-width:300px; }
  .code .qr { background:#fff; padding:0; border-radius:6px; }
  .code .qr svg { display:block; width:100%; height:auto; }
  .code .uri { font-family:var(--mono); font-size:11px; word-break:break-all; margin-top:6px; }
  @media (max-width:760px) {
    main { grid-template-columns:1fr; padding:10px; gap:10px; }
    .stats { width:100%; margin-left:0; }
    .rows { max-height:38vh; }
  }
</style>
</head>
<body>
<header>
  <h1><span class="dot" id="dot"></span> RemoteBLE Agent</h1>
  <div class="stats">
    <span>uptime <b id="uptime">—</b></span>
    <span>clients <b id="cN">0</b></span>
    <span>owned <b id="dN">0</b></span>
    <span>grace <b id="grace">—</b></span>
  </div>
</header>
<main>
  <section class="panel">
    <h2>Connected clients <span class="count" id="cCount">0</span></h2>
    <div class="rows" id="clients"></div>
  </section>
  <section class="panel">
    <h2>Peripheral ownership <span class="count" id="dCount">0</span></h2>
    <div class="rows" id="devices"></div>
  </section>
  <section class="panel full">
    <h2>Pair a client</h2>
    <div class="pair">
      <button id="pairToggle">Show pairing code</button>
      <span>Scan it with the client phone's camera, or paste the link. It carries the client token.</span>
      <div class="codes" id="codes" hidden></div>
    </div>
  </section>
  <section class="panel full">
    <h2>Activity log <span class="count" id="lCount">0</span></h2>
    <div class="rows log" id="logs"></div>
  </section>
</main>
<script>
  const ${'$'} = id => document.getElementById(id);
  function ago(ms, now) {
    let s = Math.max(0, Math.round((now - ms) / 1000));
    if (s < 60) return s + "s";
    let m = Math.floor(s / 60); if (m < 60) return m + "m " + (s % 60) + "s";
    let h = Math.floor(m / 60); return h + "h " + (m % 60) + "m";
  }
  function esc(s) { return (s ?? "").replace(/[&<>]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;'}[c])); }
  function time(ms) { return new Date(ms).toLocaleTimeString(); }

  const short = id => (id && id.length > 8) ? id.slice(0, 8) : id;

  function render(s) {
    const now = s.nowMs;
    ${'$'}("uptime").textContent = ago(s.startedAtMs, now);
    ${'$'}("cN").textContent = ${'$'}("cCount").textContent = s.clients.length;
    ${'$'}("dN").textContent = ${'$'}("dCount").textContent = s.leases.length;
    ${'$'}("lCount").textContent = s.logs.length;
    if (s.settings) {
      const sec = ms => Math.round(ms / 1000) + "s";
      ${'$'}("grace").textContent = "lease " + sec(s.settings.leaseGraceMs) +
        " · link " + sec(s.settings.transportGraceMs);
    }

    ${'$'}("clients").innerHTML = s.clients.length ? s.clients.map(c =>
      `<div class="row"><span class="name">#${'$'}{c.id}</span>` +
      `<span class="meta">${'$'}{esc(c.address)}</span>` +
      `<span class="ago">${'$'}{ago(c.connectedAtMs, now)}</span></div>`).join("")
      : `<div class="empty">No clients connected.</div>`;

    ${'$'}("devices").innerHTML = s.leases.length ? s.leases.map(l => {
      const state = l.inGrace ? `<span class="tag grace">releasing…</span>` : "";
      const excl = `<span class="tag excl">exclusive</span>`;
      return `<div class="row${'$'}{l.inGrace ? " grace" : ""}"><span class="name">${'$'}{esc(l.name || "(unnamed)")}</span>` +
        `<span class="meta">${'$'}{esc(l.handle)} · via ${'$'}{esc(short(l.owner))}</span>` +
        ` ${'$'}{state} ${'$'}{excl}</div>`;
    }).join("")
      : `<div class="empty">No peripherals owned. Clients can still scan.</div>`;

    ${'$'}("logs").innerHTML = s.logs.length ? s.logs.slice().reverse().map(l =>
      `<div class="row"><span class="t">${'$'}{time(l.atMs)}</span>&nbsp; ${'$'}{esc(l.message)}</div>`).join("")
      : `<div class="empty">No activity yet.</div>`;
  }

  // Fetched on request only: the codes carry the client token, so they are not part of the polled state.
  async function togglePairing() {
    const codes = ${'$'}("codes"), toggle = ${'$'}("pairToggle");
    if (!codes.hidden) { codes.hidden = true; codes.innerHTML = ""; toggle.textContent = "Show pairing code"; return; }
    try {
      const r = await fetch("/api/pairing", { cache: "no-store" });
      const pairings = await r.json();
      // The SVG is the agent's own rendering of the code; the other values are escaped.
      codes.innerHTML = pairings.length ? pairings.map(p =>
        `<div class="code">${'$'}{p.svg ? `<div class="qr">${'$'}{p.svg}</div>` : ""}` +
        `<div>${'$'}{p.principal ? esc(p.principal) + " · " : ""}${'$'}{p.encrypted ? "encrypted, pinned" : "not encrypted"}</div>` +
        `<div class="uri">${'$'}{esc(p.uri)}</div></div>`).join("")
        : `<div>No LAN address to pair over: bind a specific address.</div>`;
      codes.hidden = false;
      toggle.textContent = "Hide pairing code";
    } catch (e) {
      codes.hidden = false;
      codes.textContent = "Could not load the pairing code.";
    }
  }
  ${'$'}("pairToggle").addEventListener("click", togglePairing);

  async function poll() {
    try {
      const r = await fetch("/api/state", { cache: "no-store" });
      render(await r.json());
      ${'$'}("dot").classList.remove("stale");
    } catch (e) {
      ${'$'}("dot").classList.add("stale");
    }
  }
  poll();
  setInterval(poll, 1000);
</script>
</body>
</html>
""".trimIndent()
