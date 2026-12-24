// MuseHub remote-control relay — protocol v1.
//
// Cloudflare Worker + one Durable Object per room (room == deviceId).
// The relay only does: challenge/auth (ECDSA P-256 signatures), TOFU device
// key pinning, pairing approval bookkeeping, presence, and routing of
// end-to-end encrypted `msg` frames. It cannot read message contents:
// payloads are AES-256-GCM encrypted between device and agent (ECDH+HKDF).
//
// Wire protocol (JSON text frames over WebSocket GET /ws?room=<deviceId>):
//   relay -> {t:"challenge", nonce}
//   device-> {t:"auth", role:"device", deviceId, signPub, encPub, sig}
//            sig over "auth|device|<deviceId>||<nonce>"
//   agent -> {t:"auth", role:"agent", deviceId, agentId, signPub, encPub, name, sig}
//            sig over "auth|agent|<deviceId>|<agentId>|<nonce>"
//            agentId = base64url(sha256(signPubBytes)).slice(0,16)
//   device-> {t:"pair_decision", agentId, approve, always, sig,
//             agentSignPub, agentEncPub, decisionNonce, decisionTs, sig2}
//            sig  over "pair_decision|<deviceId>|<agentId>|<approve>|<always>"
//            sig2 over "pair_decision2|<deviceId>|<agentId>|<approve>|<always>|
//                       <agentSignPub>|<agentEncPub>|<decisionNonce>|<decisionTs>"
//            (<approve>/<always> are the strings "true"/"false")
//   device-> {t:"revoke_agent", agentId, sig,
//             agentSignPub, agentEncPub, decisionNonce, decisionTs, sig2}
//            sig  over "revoke_agent|<deviceId>|<agentId>"
//            sig2 over "revoke_agent2|<deviceId>|<agentId>|<agentSignPub>|
//                       <agentEncPub>|<decisionNonce>|<decisionTs>"
//            sig2 binds the decision to the exact agent keys the user
//            approved/revoked and carries a single-use nonce + timestamp
//            (anti-replay): a captured approval cannot later approve a
//            different key under the same agentId, and a captured revoke
//            cannot revoke an agent that re-paired with new keys. The
//            legacy sig is still sent/accepted so old app + new relay and
//            new app + old relay both keep working during rollout; when
//            sig2 is present it is verified and enforced instead.
//   either-> {t:"msg", to:"device"|<agentId>, iv, ct}
//            relay forwards with an added `from` field ("device" or agentId).
// Public keys are SPKI DER, base64url. Signatures are ECDSA P-256 SHA-256,
// raw r||s (64 bytes), base64url.

const MAX_FRAME_BYTES = 2 * 1024 * 1024; // 2 MB cap per frame
const RATE_LIMIT_PER_MINUTE = 120; // msg frames per connection
const MAX_UNAUTH_SOCKETS_PER_ROOM = 10; // unauthenticated/pending sockets
const PAIR_NOTIFY_MAX_PER_WINDOW = 5; // pair_request notifications to device
const PAIR_NOTIFY_WINDOW_MS = 10 * 60 * 1000;
const PAIR_NOTIFY_MIN_INTERVAL_MS = 30 * 1000; // per agent re-notify
const PAIRING_TTL_MS = 60 * 60 * 1000; // non-"always" approvals last 1 hour
const DECISION_TS_WINDOW_MS = 10 * 60 * 1000; // sig2 decision freshness window
const ROOM_RE = /^[A-Za-z0-9_-]{8,128}$/;
const B64URL_RE = /^[A-Za-z0-9_-]+={0,2}$/;

// ---------------------------------------------------------------------------
// base64url helpers (no Buffer in Workers)
// ---------------------------------------------------------------------------

export function b64urlEncode(bytes) {
  let bin = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function b64urlDecode(str) {
  if (typeof str !== "string" || !B64URL_RE.test(str)) return null;
  let b64 = str.replace(/-/g, "+").replace(/_/g, "/");
  while (b64.length % 4 !== 0) b64 += "=";
  try {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  } catch {
    return null;
  }
}

// agentId = first 16 chars of base64url(sha256(signPubBytes))
export async function agentFingerprint(signPubB64url) {
  const bytes = b64urlDecode(signPubB64url);
  if (!bytes) return null;
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return b64urlEncode(digest).slice(0, 16);
}

// Verify an ECDSA P-256 SHA-256 raw r||s signature over a UTF-8 string.
// signPubB64url is SPKI DER base64url. Returns true/false, never throws.
export async function verifySignature(signPubB64url, sigB64url, message) {
  try {
    const pubBytes = b64urlDecode(signPubB64url);
    const sigBytes = b64urlDecode(sigB64url);
    if (!pubBytes || !sigBytes || sigBytes.length !== 64) return false;
    const key = await crypto.subtle.importKey(
      "spki",
      pubBytes,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["verify"],
    );
    return await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      key,
      sigBytes,
      new TextEncoder().encode(message),
    );
  } catch {
    return false;
  }
}

// Check that a public key parses as a P-256 key of the expected kind.
// kind: "ECDSA" (signing) or "ECDH" (encryption).
async function isValidPubKey(pubB64url, kind) {
  try {
    const bytes = b64urlDecode(pubB64url);
    if (!bytes) return false;
    await crypto.subtle.importKey(
      "spki",
      bytes,
      { name: kind, namedCurve: "P-256" },
      false,
      kind === "ECDSA" ? ["verify"] : [],
    );
    return true;
  } catch {
    return false;
  }
}

// Signed v2 decision messages; must match Android (RemoteControl) and
// the agent client (pairDecisionMessage/revokeMessage) exactly.
export function pairDecisionMessage({
  deviceId, agentId, approve, always,
  agentSignPub, agentEncPub, nonce, ts,
}) {
  return (
    `pair_decision2|${deviceId}|${agentId}|${approve}|${always}|` +
    `${agentSignPub}|${agentEncPub}|${nonce}|${ts}`
  );
}

export function revokeMessage({
  deviceId, agentId, agentSignPub, agentEncPub, nonce, ts,
}) {
  return (
    `revoke_agent2|${deviceId}|${agentId}|` +
    `${agentSignPub}|${agentEncPub}|${nonce}|${ts}`
  );
}

// Anti-replay check for a sig2 decision nonce. `used` maps nonce ->
// expiry epoch ms (persisted per room). Returns "ok" | "stale" |
// "replayed" | "invalid". Pure: the caller records the nonce on "ok"
// once the decision is actually applied.
export function decisionNonceStatus(used, nonce, ts, now = Date.now()) {
  if (!isNonEmptyString(nonce, 128) || nonce.length < 16) return "invalid";
  if (typeof ts !== "number" || !Number.isFinite(ts)) return "invalid";
  if (Math.abs(now - ts) > DECISION_TS_WINDOW_MS) return "stale";
  if (used && typeof used === "object" && used[nonce] > now) return "replayed";
  return "ok";
}

function isNonEmptyString(v, max = 4096) {
  return typeof v === "string" && v.length > 0 && v.length <= max;
}

function sanitizeName(name) {
  if (typeof name !== "string") return "agent";
  const clean = name.trim().slice(0, 64);
  return clean.length > 0 ? clean : "agent";
}

// ---------------------------------------------------------------------------
// Worker entrypoint
// ---------------------------------------------------------------------------

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === "/health") {
      if (request.method !== "GET") return json({ ok: false, error: "method_not_allowed" }, 405);
      return json({ ok: true });
    }

    if (url.pathname === "/ws") {
      if (request.method !== "GET") return json({ ok: false, error: "method_not_allowed" }, 405);
      const room = url.searchParams.get("room") || "";
      if (!ROOM_RE.test(room)) return json({ ok: false, error: "invalid_room" }, 400);
      if (request.headers.get("Upgrade") !== "websocket") {
        return json({ ok: false, error: "websocket_upgrade_required" }, 426);
      }
      const id = env.ROOMS.idFromName(room);
      const stub = env.ROOMS.get(id);
      return stub.fetch(request);
    }

    return json({ ok: false, error: "not_found" }, 404);
  },
};

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

// ---------------------------------------------------------------------------
// Durable Object: one instance per room/deviceId.
// Storage keys:
//   "device" -> {signPub, encPub, registeredAt}
//   "agents" -> { [agentId]: {name, signPub, encPub, always, approvedAt, expiresAt?} }
//   "decisionNonces" -> { [nonce]: expiryMs } single-use sig2 nonces
// Per-socket session state lives in the WebSocket attachment so it survives
// hibernation: {room, nonce, role, agentId, name, signPub, encPub, authed,
// pending, winStart, winCount, lastRateErrAt}
// ---------------------------------------------------------------------------

export class Room {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.chains = new Map(); // per-socket promise chain, serializes frames
  }

  async fetch(request) {
    const url = new URL(request.url);
    const room = url.searchParams.get("room") || "";
    if (request.headers.get("Upgrade") !== "websocket") {
      return json({ ok: false, error: "websocket_upgrade_required" }, 426);
    }
    // Batasi socket belum terautentikasi per room (anti banjir koneksi).
    let unauth = 0;
    for (const ws of this.sockets()) {
      const st = this.getState(ws);
      if (!st.authed) unauth += 1;
    }
    if (unauth >= MAX_UNAUTH_SOCKETS_PER_ROOM) {
      return json({ ok: false, error: "too_many_connections" }, 429);
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.ctx.acceptWebSocket(server);
    this.attach(server, room);
    return new Response(null, { status: 101, webSocket: client });
  }

  // Register a fresh socket and send the auth challenge.
  attach(ws, room) {
    const nonce = b64urlEncode(crypto.getRandomValues(new Uint8Array(32)));
    this.setState(ws, {
      room,
      nonce,
      role: null,
      agentId: null,
      name: null,
      signPub: null,
      encPub: null,
      authed: false,
      pending: false,
      winStart: 0,
      winCount: 0,
      lastRateErrAt: 0,
    });
    this.send(ws, { t: "challenge", nonce });
  }

  async webSocketMessage(ws, message) {
    await this.handleMessage(ws, message);
  }

  async webSocketClose(ws) {
    this.handleClose(ws);
  }

  async webSocketError(ws) {
    this.handleClose(ws);
  }

  // -- session state helpers -------------------------------------------------

  getState(ws) {
    try {
      return ws.deserializeAttachment() || {};
    } catch {
      return {};
    }
  }

  setState(ws, state) {
    try {
      ws.serializeAttachment(state);
    } catch {
      /* socket already gone */
    }
  }

  send(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
    } catch {
      /* socket already gone */
    }
  }

  sendError(ws, error, extra = {}) {
    this.send(ws, { t: "error", error, ...extra });
  }

  // Send a final error, then close. The short delay lets the error frame
  // flush before the close frame.
  failAndClose(ws, error) {
    this.sendError(ws, error);
    setTimeout(() => {
      try {
        ws.close(1008, error);
      } catch {
        /* already closed */
      }
    }, 50);
  }

  sockets() {
    return this.ctx.getWebSockets();
  }

  deviceSocket(except = null) {
    for (const ws of this.sockets()) {
      if (ws === except) continue;
      const s = this.getState(ws);
      if (s.authed && s.role === "device") return ws;
    }
    return null;
  }

  agentSocket(agentId, except = null) {
    for (const ws of this.sockets()) {
      if (ws === except) continue;
      const s = this.getState(ws);
      if (s.authed && s.role === "agent" && s.agentId === agentId) return ws;
    }
    return null;
  }

  pendingAgentSocket(agentId, except = null) {
    for (const ws of this.sockets()) {
      if (ws === except) continue;
      const s = this.getState(ws);
      if (s.pending && s.role === "agent" && s.agentId === agentId) return ws;
    }
    return null;
  }

  closeSocket(ws, code, reason) {
    try {
      ws.close(code, reason);
    } catch {
      /* already closed */
    }
  }

  // -- storage helpers -------------------------------------------------------

  async getDevice() {
    return (await this.ctx.storage.get("device")) || null;
  }

  async getAgents() {
    return (await this.ctx.storage.get("agents")) || {};
  }

  // Remove expired non-"always" approvals; returns the pruned map.
  async pruneAgents(agents) {
    const now = Date.now();
    let changed = false;
    for (const [agentId, a] of Object.entries(agents)) {
      if (!a.always && a.expiresAt && a.expiresAt <= now) {
        delete agents[agentId];
        changed = true;
      }
    }
    if (changed) await this.ctx.storage.put("agents", agents);
    return agents;
  }

  isApproved(agents, agentId) {
    const a = agents[agentId];
    if (!a) return null;
    if (!a.always && a.expiresAt && a.expiresAt <= Date.now()) return null;
    return a;
  }

  // Verify a v2 (sig2) pair_decision/revoke frame: fields well-formed,
  // agentId really is the fingerprint of agentSignPub, signature valid,
  // nonce fresh and unused. Returns {ok:true, agentSignPub, agentEncPub,
  // nonce} or {ok:false, error}. Does NOT consume the nonce; call
  // consumeDecisionNonce once the decision is applied, so a decision
  // that cannot be applied yet (agent socket gone) stays usable.
  // Frames without sig2 are the legacy app: caller falls back to the
  // legacy signature check (migration path, removed once apps update).
  async verifyDecisionSig2(device, msg, signedMessage, { allowEmptyKeys = false } = {}) {
    const { agentId, agentSignPub, agentEncPub, decisionNonce, decisionTs, sig2 } = msg;
    // A revoke queued before the app upgrade may not know the agent keys
    // (both empty): nonce anti-replay still applies, key binding cannot.
    const emptyKeys = agentSignPub === "" && agentEncPub === "";
    if (
      !(emptyKeys && allowEmptyKeys) &&
      (!isNonEmptyString(agentSignPub, 512) || !isNonEmptyString(agentEncPub, 512))
    ) {
      return { ok: false, error: "invalid_message" };
    }
    if (!isNonEmptyString(sig2, 256)) {
      return { ok: false, error: "invalid_message" };
    }
    if (!emptyKeys && (await agentFingerprint(agentSignPub)) !== agentId) {
      return { ok: false, error: "agent_id_mismatch" };
    }
    const ok = await verifySignature(device.signPub, sig2, signedMessage);
    if (!ok) return { ok: false, error: "bad_signature" };
    const used = (await this.ctx.storage.get("decisionNonces")) || {};
    const status = decisionNonceStatus(used, decisionNonce, decisionTs);
    if (status !== "ok") return { ok: false, error: "replayed_decision" };
    return { ok: true, agentSignPub, agentEncPub, nonce: decisionNonce };
  }

  async consumeDecisionNonce(nonce) {
    const now = Date.now();
    const used = (await this.ctx.storage.get("decisionNonces")) || {};
    for (const [n, expiry] of Object.entries(used)) {
      if (!(expiry > now)) delete used[n]; // prune: window has passed
    }
    used[nonce] = now + DECISION_TS_WINDOW_MS;
    await this.ctx.storage.put("decisionNonces", used);
  }

  // -- presence --------------------------------------------------------------

  notifyDeviceStatus(online) {
    for (const ws of this.sockets()) {
      const s = this.getState(ws);
      if (s.authed && s.role === "agent") {
        this.send(ws, { t: "device_status", online });
      }
    }
  }

  notifyAgentStatus(agentId, online) {
    const device = this.deviceSocket();
    if (device) this.send(device, { t: "agent_status", agentId, online });
  }

  handleClose(ws) {
    const s = this.getState(ws);
    // Clear auth so this socket no longer counts as present even before the
    // runtime drops it from getWebSockets().
    this.setState(ws, { ...s, authed: false, pending: false });
    if (s.authed && s.role === "device") {
      // Only report offline if no other device socket took over.
      if (!this.deviceSocket(ws)) this.notifyDeviceStatus(false);
    } else if (s.authed && s.role === "agent" && s.agentId) {
      if (!this.agentSocket(s.agentId, ws)) this.notifyAgentStatus(s.agentId, false);
    }
  }

  // -- message dispatch ------------------------------------------------------

  // Serialize frames per socket so auth/rate-limit state cannot race.
  async handleMessage(ws, message) {
    const prev = this.chains.get(ws) || Promise.resolve();
    const run = prev.then(() => this.dispatchMessage(ws, message)).catch((err) => {
      console.error("relay dispatch error", err);
      this.sendError(ws, "internal_error");
    });
    this.chains.set(ws, run);
    await run;
    if (this.chains.get(ws) === run) this.chains.delete(ws);
  }

  async dispatchMessage(ws, message) {
    const state = this.getState(ws);

    if (typeof message !== "string") {
      this.sendError(ws, "invalid_message");
      return;
    }
    if (new TextEncoder().encode(message).length > MAX_FRAME_BYTES) {
      this.failAndClose(ws, "frame_too_large");
      return;
    }

    let msg;
    try {
      msg = JSON.parse(message);
    } catch {
      this.sendError(ws, "invalid_message");
      return;
    }
    if (!msg || typeof msg.t !== "string") {
      this.sendError(ws, "invalid_message");
      return;
    }

    switch (msg.t) {
      case "auth":
        await this.handleAuth(ws, state, msg);
        return;
      case "pair_decision":
        await this.handlePairDecision(ws, state, msg);
        return;
      case "revoke_agent":
        await this.handleRevoke(ws, state, msg);
        return;
      case "msg":
        await this.handleMsg(ws, state, msg);
        return;
      default:
        this.sendError(ws, "unknown_message");
    }
  }

  async handleAuth(ws, state, msg) {
    if (state.authed || state.pending) {
      this.sendError(ws, "already_authenticated");
      return;
    }
    const { role, deviceId, signPub, encPub, sig } = msg;
    if (
      (role !== "device" && role !== "agent") ||
      deviceId !== state.room ||
      !isNonEmptyString(signPub, 512) ||
      !isNonEmptyString(encPub, 512) ||
      !isNonEmptyString(sig, 256)
    ) {
      this.failAndClose(ws, "invalid_auth");
      return;
    }
    if (!(await isValidPubKey(signPub, "ECDSA")) || !(await isValidPubKey(encPub, "ECDH"))) {
      this.failAndClose(ws, "invalid_key");
      return;
    }

    if (role === "device") {
      const ok = await verifySignature(
        signPub,
        sig,
        `auth|device|${deviceId}||${state.nonce}`,
      );
      if (!ok) {
        this.failAndClose(ws, "bad_signature");
        return;
      }
      await this.authDevice(ws, state, deviceId, signPub, encPub);
    } else {
      const { agentId } = msg;
      if (!isNonEmptyString(agentId, 64)) {
        this.failAndClose(ws, "invalid_auth");
        return;
      }
      const expected = await agentFingerprint(signPub);
      if (expected !== agentId) {
        this.failAndClose(ws, "agent_id_mismatch");
        return;
      }
      const ok = await verifySignature(
        signPub,
        sig,
        `auth|agent|${deviceId}|${agentId}|${state.nonce}`,
      );
      if (!ok) {
        this.failAndClose(ws, "bad_signature");
        return;
      }
      await this.authAgent(ws, state, deviceId, agentId, signPub, encPub, sanitizeName(msg.name));
    }
  }

  async authDevice(ws, state, deviceId, signPub, encPub) {
    let device = await this.getDevice();
    if (!device) {
      // TOFU: first device to authenticate pins its keys for this room.
      device = { signPub, encPub, registeredAt: Date.now() };
      await this.ctx.storage.put("device", device);
    } else if (device.signPub !== signPub || device.encPub !== encPub) {
      this.failAndClose(ws, "device_key_mismatch");
      return;
    }

    // A reconnecting device replaces any previous device socket.
    const previous = this.deviceSocket(ws);
    this.setState(ws, {
      ...state,
      role: "device",
      agentId: null,
      signPub,
      encPub,
      authed: true,
      pending: false,
    });
    if (previous) this.closeSocket(previous, 1000, "replaced");

    const agents = await this.pruneAgents(await this.getAgents());
    this.send(ws, {
      t: "auth_ok",
      role: "device",
      agents: Object.entries(agents).map(([agentId, a]) => ({
        agentId,
        name: a.name,
        always: !!a.always,
      })),
    });
    this.notifyDeviceStatus(true);
  }

  async authAgent(ws, state, deviceId, agentId, signPub, encPub, name) {
    const agents = await this.pruneAgents(await this.getAgents());
    const approved = this.isApproved(agents, agentId);
    const device = await this.getDevice();
    const deviceWs = this.deviceSocket();

    if (approved && approved.signPub === signPub && approved.encPub === encPub && device) {
      // Known, approved agent: straight in, even if the device is offline.
      const previous = this.agentSocket(agentId, ws);
      this.setState(ws, {
        ...state,
        role: "agent",
        agentId,
        name,
        signPub,
        encPub,
        authed: true,
        pending: false,
      });
      if (previous) this.closeSocket(previous, 1000, "replaced");
      this.send(ws, {
        t: "auth_ok",
        role: "agent",
        deviceSignPub: device.signPub,
        deviceEncPub: device.encPub,
        deviceOnline: !!deviceWs,
      });
      this.notifyAgentStatus(agentId, true);
      return;
    }

    // Not approved (or keys changed, or approval expired): needs pairing,
    // which requires the device to be online to show the approval popup.
    if (!device || !deviceWs) {
      this.failAndClose(ws, "device_offline");
      return;
    }

    // Rate-limit notifikasi pairing ke device per room + per agent, supaya
    // yang tahu deviceId tidak bisa spam popup. Agent yang sudah approved
    // tidak lewat sini (jalur auth_ok di atas).
    const nowMs = Date.now();
    const pairRate = (await this.ctx.storage.get("pairRate")) || {
      winStart: nowMs, count: 0, agents: {},
    };
    if (nowMs - pairRate.winStart >= PAIR_NOTIFY_WINDOW_MS) {
      pairRate.winStart = nowMs;
      pairRate.count = 0;
      pairRate.agents = {};
    }
    const lastNotify = pairRate.agents[agentId] || 0;
    const alreadyPendingSocket = this.pendingAgentSocket(agentId, ws);
    const renotifyTooSoon = alreadyPendingSocket &&
      nowMs - lastNotify < PAIR_NOTIFY_MIN_INTERVAL_MS;
    if (!renotifyTooSoon && pairRate.count >= PAIR_NOTIFY_MAX_PER_WINDOW) {
      this.failAndClose(ws, "pair_rate_limited");
      return;
    }

    // If the same agent already has a pairing request outstanding, replace
    // its socket but do not re-notify the device (avoids popup spam; the
    // eventual decision is matched by agentId and reaches the new socket).
    const alreadyPending = this.pendingAgentSocket(agentId, ws);
    this.setState(ws, {
      ...state,
      role: "agent",
      agentId,
      name,
      signPub,
      encPub,
      authed: false,
      pending: true,
    });
    if (alreadyPending) this.closeSocket(alreadyPending, 1000, "replaced");

    this.send(ws, { t: "pair_pending" });
    if (!renotifyTooSoon) {
      // Beri tahu device, walau ada socket pending lama: socket lama bisa
      // saja sudah mati di sisi agent tapi belum terdeteksi relay
      // (hibernation), dan tanpa notifikasi ulang popup tidak akan pernah
      // muncul lagi. Device men-dedupe berdasarkan agentId / auto-approve
      // agent yang dikenal. Re-notify agent sama dibatasi interval minimum.
      pairRate.count += 1;
      pairRate.agents[agentId] = nowMs;
      await this.ctx.storage.put("pairRate", pairRate);
      this.send(deviceWs, { t: "pair_request", agentId, name, signPub, encPub });
    }
  }

  async handlePairDecision(ws, state, msg) {
    if (!state.authed || state.role !== "device") {
      this.sendError(ws, "not_authenticated");
      return;
    }
    const { agentId, approve, always, sig } = msg;
    if (
      !isNonEmptyString(agentId, 64) ||
      typeof approve !== "boolean" ||
      typeof always !== "boolean" ||
      !isNonEmptyString(sig, 256)
    ) {
      this.sendError(ws, "invalid_message");
      return;
    }
    const device = await this.getDevice();
    if (!device) {
      this.sendError(ws, "device_not_registered");
      return;
    }
    // sig2 (new app) binds the exact agent keys + single-use nonce;
    // without it this is the legacy app and only the legacy sig is
    // checked (migration path).
    let boundKeys = null;
    if (msg.sig2 !== undefined) {
      const v = await this.verifyDecisionSig2(
        device,
        msg,
        pairDecisionMessage({
          deviceId: state.room,
          agentId,
          approve,
          always,
          agentSignPub: msg.agentSignPub,
          agentEncPub: msg.agentEncPub,
          nonce: msg.decisionNonce,
          ts: msg.decisionTs,
        }),
      );
      if (!v.ok) {
        this.sendError(ws, v.error, { agentId });
        return;
      }
      boundKeys = v;
    } else {
      const ok = await verifySignature(
        device.signPub,
        sig,
        `pair_decision|${state.room}|${agentId}|${approve}|${always}`,
      );
      if (!ok) {
        this.sendError(ws, "bad_signature");
        return;
      }
    }

    const pendingWs = this.pendingAgentSocket(agentId);
    if (!pendingWs) {
      this.sendError(ws, "agent_not_pending", { agentId });
      return;
    }
    const pendingState = this.getState(pendingWs);
    // The decision only applies to the socket presenting the exact keys
    // the user approved; a swapped pending socket gets nothing.
    if (
      boundKeys &&
      (pendingState.signPub !== boundKeys.agentSignPub ||
        pendingState.encPub !== boundKeys.agentEncPub)
    ) {
      this.sendError(ws, "agent_key_mismatch", { agentId });
      return;
    }
    if (boundKeys) await this.consumeDecisionNonce(boundKeys.nonce);

    if (!approve) {
      this.setState(pendingWs, { ...pendingState, pending: false });
      this.send(pendingWs, { t: "pair_result", approved: false });
      return;
    }

    const now = Date.now();
    const record = {
      name: pendingState.name || "agent",
      signPub: pendingState.signPub,
      encPub: pendingState.encPub,
      always,
      approvedAt: now,
    };
    if (!always) record.expiresAt = now + PAIRING_TTL_MS;
    const agents = await this.getAgents();
    agents[agentId] = record;
    await this.ctx.storage.put("agents", agents);

    const previous = this.agentSocket(agentId, pendingWs);
    this.setState(pendingWs, { ...pendingState, pending: false, authed: true });
    if (previous) this.closeSocket(previous, 1000, "replaced");

    this.send(pendingWs, {
      t: "pair_result",
      approved: true,
      deviceSignPub: device.signPub,
      deviceEncPub: device.encPub,
    });
    this.notifyAgentStatus(agentId, true);
  }

  async handleRevoke(ws, state, msg) {
    if (!state.authed || state.role !== "device") {
      this.sendError(ws, "not_authenticated");
      return;
    }
    const { agentId, sig } = msg;
    if (!isNonEmptyString(agentId, 64) || !isNonEmptyString(sig, 256)) {
      this.sendError(ws, "invalid_message");
      return;
    }
    const device = await this.getDevice();
    if (!device) {
      this.sendError(ws, "device_not_registered");
      return;
    }
    // sig2 (new app) binds the revoked agent keys + single-use nonce;
    // without it this is the legacy app (migration path).
    let boundKeys = null;
    if (msg.sig2 !== undefined) {
      const v = await this.verifyDecisionSig2(
        device,
        msg,
        revokeMessage({
          deviceId: state.room,
          agentId,
          agentSignPub: msg.agentSignPub,
          agentEncPub: msg.agentEncPub,
          nonce: msg.decisionNonce,
          ts: msg.decisionTs,
        }),
        { allowEmptyKeys: true },
      );
      if (!v.ok) {
        this.sendError(ws, v.error, { agentId });
        return;
      }
      boundKeys = v;
    } else {
      const ok = await verifySignature(
        device.signPub,
        sig,
        `revoke_agent|${state.room}|${agentId}`,
      );
      if (!ok) {
        this.sendError(ws, "bad_signature");
        return;
      }
    }

    const agents = await this.getAgents();
    const record = agents[agentId];
    // A revoke bound to old keys must not delete a re-paired agent that
    // now holds different keys under the same agentId.
    if (
      boundKeys?.agentSignPub &&
      record &&
      (record.signPub !== boundKeys.agentSignPub ||
        record.encPub !== boundKeys.agentEncPub)
    ) {
      this.sendError(ws, "agent_key_mismatch", { agentId });
      return;
    }
    if (boundKeys) await this.consumeDecisionNonce(boundKeys.nonce);
    if (record) {
      delete agents[agentId];
      await this.ctx.storage.put("agents", agents);
    }
    // Drop any live or pending socket for that agent (with key binding,
    // only sockets presenting the revoked keys).
    for (const other of this.sockets()) {
      if (other === ws) continue;
      const s = this.getState(other);
      if (
        s.role === "agent" && s.agentId === agentId && (s.authed || s.pending) &&
        (!boundKeys?.agentSignPub ||
          (s.signPub === boundKeys.agentSignPub && s.encPub === boundKeys.agentEncPub))
      ) {
        this.setState(other, { ...s, authed: false, pending: false });
        this.sendError(other, "revoked");
        setTimeout(() => this.closeSocket(other, 1008, "revoked"), 50);
      }
    }
    this.send(ws, { t: "revoke_ok", agentId });
  }

  async handleMsg(ws, state, msg) {
    if (!state.authed) {
      this.sendError(ws, "not_authenticated");
      return;
    }
    const { to, iv, ct } = msg;
    if (!isNonEmptyString(to, 64) || !isNonEmptyString(iv, 64) || !isNonEmptyString(ct, MAX_FRAME_BYTES)) {
      this.sendError(ws, "invalid_message");
      return;
    }
    const ivBytes = b64urlDecode(iv);
    if (!ivBytes || ivBytes.length !== 12 || !b64urlDecode(ct)) {
      this.sendError(ws, "invalid_message");
      return;
    }

    // Simple fixed-window rate limit per connection.
    const now = Date.now();
    let { winStart, winCount, lastRateErrAt } = state;
    if (now - winStart >= 60_000) {
      winStart = now;
      winCount = 0;
    }
    winCount += 1;
    if (winCount > RATE_LIMIT_PER_MINUTE) {
      const shouldNotify = now - lastRateErrAt >= 5_000;
      this.setState(ws, { ...state, winStart, winCount, lastRateErrAt: shouldNotify ? now : lastRateErrAt });
      if (shouldNotify) this.sendError(ws, "rate_limited", { to });
      return;
    }
    this.setState(ws, { ...state, winStart, winCount });

    const agents = await this.getAgents();

    if (state.role === "agent") {
      // Agent -> device only.
      if (to !== "device") {
        this.sendError(ws, "invalid_destination", { to });
        return;
      }
      if (!this.isApproved(agents, state.agentId)) {
        this.sendError(ws, "not_approved", { to });
        this.failAndClose(ws, "not_approved");
        return;
      }
      const deviceWs = this.deviceSocket();
      if (!deviceWs) {
        this.sendError(ws, "device_offline", { to });
        return;
      }
      // Device memeriksa to === deviceId-nya; "device" hanya alias di sisi agent.
      this.send(deviceWs, { t: "msg", from: state.agentId, to: state.room, iv, ct });
      return;
    }

    // Device -> a specific approved agent only.
    if (to === "device" || !this.isApproved(agents, to)) {
      this.sendError(ws, "agent_not_approved", { to });
      return;
    }
    const agentWs = this.agentSocket(to);
    if (!agentWs) {
      this.sendError(ws, "agent_offline", { to });
      return;
    }
    this.send(agentWs, { t: "msg", from: "device", to, iv, ct });
  }
}
