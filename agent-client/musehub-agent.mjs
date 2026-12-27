#!/usr/bin/env node
// MuseHub agent client — protocol v1.
//
// Connects to the MuseHub relay, pairs with the phone (approval popup on the
// device), then sends end-to-end encrypted browser commands to the MuseHub
// app and returns their results. Node >= 22, no external dependencies
// (global WebSocket + node:crypto).
//
// Library:
//   import { MuseHubAgent } from "./musehub-agent.mjs";
//   const agent = new MuseHubAgent({ relayUrl, deviceId, name });
//   await agent.connect();               // auth / pairing (popup on phone)
//   const res = await agent.command("status");
//   await agent.command("switch_account", { accountId: 2 }); // slot kerja background
//   await agent.command("navigate", { url: "https://example.com" });
//   await agent.command("release"); // lepas lock + slot kerja + pill di HP
//   agent.close();
//
// Background semantics: the agent works in its own account slot without
// moving the slot the user is viewing. switch_account picks that background
// work slot (it does NOT switch the user's screen); browser commands without
// accountId target it, and an explicit accountId also sets it. Before a work
// slot is chosen the device rejects browser commands with no_work_account.
// While the agent is active a floating pill shows on the phone; if the user
// taps it (or manually opens the agent's slot) the agent is paused and
// browser/switch_account commands fail with paused_by_user until the user
// taps the pill again to hand control back. status/list_accounts/release
// stay available while paused.
//
// CLI:
//   node musehub-agent.mjs <cmd> [jsonArgs] [--relay URL] [--device ID]
//        [--name NAME] [--out FILE] [--timeout SEC] [--pair-timeout SEC]
//   Prints the JSON result to stdout; progress goes to stderr.
//
// Keys are generated automatically on first run and stored in
// ~/.musehub-agent/keys.json (mode 0600). No manual tokens.
//
// Crypto (must match the Android side exactly):
//   - P-256 sign keypair + P-256 enc keypair; public keys SPKI DER base64url.
//   - Signatures ECDSA P-256 SHA-256, raw r||s (64 bytes), base64url.
//   - agentId = base64url(sha256(signPubBytes)).slice(0, 16)
//   - Shared key: HKDF-SHA256(ikm = ECDH shared secret (32 bytes),
//       salt = "musehub-remote-v1" (UTF-8),
//       info = "<deviceId>|<agentId>" (UTF-8)) -> AES-256-GCM key.
//   - AAD = "musehub-remote-v1|<deviceId>|<agentId>|<from>" (UTF-8),
//       from = deviceId or agentId. iv = 12 random bytes, base64url.
//       ct = ciphertext || 16-byte GCM tag, base64url.
//   - Plaintext JSON: {seq, ts, kind:"command"|"result"|"event", id,
//       cmd?, args?, ok?, data?, error?}. seq is a per-sender counter
//       starting at 1 and strictly increasing; ts is epoch milliseconds.
//   - Device key pinning: the device sign+enc public keys received at
//       pairing (pair_result) are pinned per deviceId in keys.json
//       (devicePins). Later connections (auth_ok) must present the exact
//       same keys or connect() fails, so a relay cannot substitute its
//       own device keys and MITM the ECDH session. Legacy pairings
//       without a pin pin on the first verified connection after upgrade
//       (TOFU, logged with the device fingerprint to compare on the
//       phone) instead of locking the user out.
//   - Pairing fingerprint (shown in the phone popup and by this client
//       while waiting for approval): first 8 bytes of
//       sha256("musehub-pairing-fingerprint-v1|" || signPubBytes ||
//       encPubBytes), uppercase hex grouped by 4. Must match
//       RemoteControl.agentFingerprint on Android exactly.
//   - pair_decision/revoke carry a v2 signature (sig2) binding the
//       agent's sign+enc keys plus a single-use nonce and timestamp;
//       see pairDecisionMessage/revokeMessage below. The legacy sig is
//       still sent so an old relay keeps working during rollout.

import { EventEmitter } from "node:events";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const COMMANDS = [
  "status",
  "list_accounts",
  "switch_account",
  "release",
  "pin_work",
  "unpin_work",
  "navigate",
  "back",
  "forward",
  "reload",
  "read_text",
  "dom",
  "click",
  "type",
  // Aksi semantik (peran + nama aksesibilitas):
  "semantic_snapshot",
  "semantic_find",
  "semantic_act",
  "bulk_act",
  "scroll",
  "screenshot",
  "popup_list",
  "popup_close",
  // Jembatan file dua arah:
  "download_file",
  "download_status",
  "downloads",
  "upload_begin",
  "upload_chunk",
  "upload_commit",
  "upload_status",
  "upload_cancel",
  // Spesialis browser 1.4 (tugas per slot, rencana lokal + langkah):
  "specialist_start",
  "specialist_plan",
  "specialist_wait",
  "specialist_step",
  "specialist_status",
  "specialist_report",
  "specialist_resume",
  "specialist_stop",
];

// Batas jembatan file (harus cocok dengan app): frame relay maks 2 MB dan
// rate-limit 120 pesan/menit per koneksi, jadi chunk 512 KB dan client
// mengatur tempo pengiriman di bawah rate-limit.
export const MAX_UPLOAD_BYTES = 50 * 1024 * 1024;
export const UPLOAD_CHUNK_BYTES = 512 * 1024;
export const MAX_INPUT_ATTACH_BYTES = 25 * 1024 * 1024;
const MAX_FRAMES_PER_MINUTE = 100; // di bawah rate-limit relay (120/menit)

// Nama file aman untuk upload: basename saja, tanpa karakter path/aneh.
export function sanitizeUploadName(name) {
  const base = String(name || "").split(/[\\/]/).pop() || "";
  const clean = base.replace(/[^A-Za-z0-9._ -]/g, "_").replace(/^\.+/, "").trim();
  return (clean || "upload").slice(0, 120);
}

const MIME_BY_EXT = {
  mp4: "video/mp4", mov: "video/quicktime", webm: "video/webm", mkv: "video/x-matroska",
  jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png", gif: "image/gif",
  webp: "image/webp", heic: "image/heic", svg: "image/svg+xml",
  mp3: "audio/mpeg", wav: "audio/wav", ogg: "audio/ogg", m4a: "audio/mp4",
  pdf: "application/pdf", txt: "text/plain", csv: "text/csv", md: "text/markdown",
  json: "application/json", zip: "application/zip",
  doc: "application/msword",
  docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  xls: "application/vnd.ms-excel",
  xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  ppt: "application/vnd.ms-powerpoint",
  pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
};

export function guessMime(fileName) {
  const ext = String(fileName || "").split(".").pop()?.toLowerCase() || "";
  return MIME_BY_EXT[ext] || "application/octet-stream";
}

// Rencana chunk upload: [{index, offset, length}] berurutan tanpa celah.
export function planUploadChunks(size, chunkBytes = UPLOAD_CHUNK_BYTES) {
  if (!Number.isInteger(size) || size <= 0) throw new Error("size harus bilangan bulat > 0");
  if (size > MAX_UPLOAD_BYTES) {
    throw new Error(`File ${size} byte melebihi batas upload ${MAX_UPLOAD_BYTES} byte (50 MB).`);
  }
  const plan = [];
  for (let offset = 0, index = 0; offset < size; offset += chunkBytes, index++) {
    plan.push({ index, offset, length: Math.min(chunkBytes, size - offset) });
  }
  return plan;
}



// ---------------------------------------------------------------------------
// Agen kecil browser 1.4: tiap agent induk punya agen kecilnya sendiri
// yang nempel di WebView slotnya (slot 5 Bodhi kecil, slot Milo Milo
// kecil) dan tidak bisa masuk slot agent lain. Tanpa model AI/API key
// tambahan di app. Tiga jalur:
// 0) Mandiri (bawaan specialist_start tanpa plan): otaknya Muse slot
//    itu sendiri di side-chat khusus tugas pada WebView otak terpisah
//    di HP. Satu tugas masuk, lingkaran snapshot DOM -> keputusan
//    JSON otak lokal -> eksekusi berjalan di HP tanpa snapshot lewat
//    relay, satu laporan keluar. Induk menunggu specialist_wait.
//    maxSteps/decisionTimeoutMs/repeatLimit/brainRotateSteps/
//    brainBusyWaitMs
//    opsional dari induk. decisionTimeoutMs adalah batas SATU
//    keputusan otak, bukan batas total tugas.
// 1) Rencana multi-langkah bersyarat (specialist_plan / plan pada
//    specialist_start): induk menyusun sekali langkah+kondisi DOM+
//    cabang+pengulangan+bukti; agen kecil mengeksekusinya lokal di
//    slotnya dan hanya eskalasi ke induk saat di luar rencana,
//    error, pause, atau selesai. Induk menunggu satu round-trip
//    lewat specialist_wait. Ini memangkas snapshot bolak-balik
//    per langkah.
// 2) specialist_step satu-satu dari snapshot ringkas, untuk
//    keadaan tak terduga di luar rencana.
// Agen kecil tidak punya batasan sendiri: tidak ada batas langkah,
// berhenti paksa captcha/password/OTP/checkout, atau aturan gerak
// dari app; semuanya diatur induk (goal/constraints/stopConditions,
// tiap action termasuk delayMs/dy/snapshotLimit). Yang tetap berlaku
// kendali user/app: pill pause, ACL slot + isolasi antar agen kecil,
// izin Shopee per agent, approval pembayaran/checkout di HP --
// status tugas memisahkannya di controls.parent vs controls.user.
// Error aksi (termasuk approval_denied/forbidden) kembali ke induk
// sebagai actionError, tugas tetap running.
export const SPECIALIST_ACTIONS = [
  "navigate", "semantic_act", "bulk_act", "click", "type", "scroll", "read",
  "back", "done", "fail",
];

// Nama agen kecil dari nama induknya, mis. "Bodhi" -> "Bodhi kecil".
export function childNameFor(parentName) {
  const name = String(parentName ?? "").trim();
  return name ? `${name} kecil` : "agen kecil";
}

// Isolasi antar agen kecil: state tugas hanya boleh dipakai induk
// pemiliknya (parentAgentId/agentId sama). App menegakkan hal yang
// sama; helper ini untuk validasi awal + selftest.
export function assertOwnSpecialistTask(state, parentAgentId) {
  if (!state || typeof state !== "object") throw new Error("state agen kecil kosong");
  const owner = state.parentAgentId ?? state.agentId;
  if (!owner || owner !== parentAgentId) {
    throw new Error("forbidden: tugas agen kecil itu milik induk lain");
  }
  return state;
}

// Validasi + normalisasi format tugas induk -> agen kecilnya.
export function validateSpecialistTask(task) {
  if (!task || typeof task !== "object") throw new Error("tugas agen kecil harus object");
  const goal = String(task.goal ?? "").trim();
  if (!goal) throw new Error("tugas agen kecil butuh goal (tujuan dari induk)");
  const strings = (v) => (Array.isArray(v) ? v : [])
    .map((x) => String(x).trim()).filter(Boolean);
  const out = {
    goal,
    constraints: strings(task.constraints),
    stopConditions: strings(task.stopConditions),
  };
  if (task.snapshotLimit !== undefined) out.snapshotLimit = task.snapshotLimit;
  if (task.startUrl) out.startUrl = String(task.startUrl);
  if (task.accountId !== undefined) out.accountId = task.accountId;
  if (task.mode !== undefined) {
    const mode = String(task.mode).trim().toLowerCase();
    const aliases = {
      autonomous: "autonomous", mandiri: "autonomous",
      local_brain: "autonomous", otak_lokal: "autonomous",
      plan: "plan", rencana: "plan",
      parent: "parent", induk: "parent", step: "parent",
      legacy: "parent",
    };
    if (!aliases[mode]) {
      throw new Error(`mode agen kecil tidak dikenal: ${task.mode} ` +
        "(autonomous|plan|parent)");
    }
    out.mode = aliases[mode];
  }
  if (task.maxSteps !== undefined) {
    if (!Number.isInteger(task.maxSteps) || task.maxSteps <= 0) {
      throw new Error("maxSteps harus bilangan bulat > 0");
    }
    out.maxSteps = task.maxSteps;
  }
  if (task.decisionTimeoutMs !== undefined) {
    if (!Number.isFinite(task.decisionTimeoutMs) ||
        task.decisionTimeoutMs < 10_000 ||
        task.decisionTimeoutMs > 1_800_000) {
      throw new Error("decisionTimeoutMs harus 10000..1800000");
    }
    out.decisionTimeoutMs = task.decisionTimeoutMs;
  }
  if (task.repeatLimit !== undefined) {
    if (!Number.isInteger(task.repeatLimit) ||
        task.repeatLimit < 1 || task.repeatLimit > 20) {
      throw new Error("repeatLimit harus bilangan bulat 1..20");
    }
    out.repeatLimit = task.repeatLimit;
  }
  if (task.brainRotateSteps !== undefined) {
    // Rotasi side-chat otak tiap N keputusan agar konteks snapshot
    // lama tidak menumpuk; 0 = tidak pernah rotasi. Bawaan app 8.
    if (!Number.isInteger(task.brainRotateSteps) ||
        task.brainRotateSteps < 0 || task.brainRotateSteps > 100) {
      throw new Error("brainRotateSteps harus bilangan bulat 0..100");
    }
    out.brainRotateSteps = task.brainRotateSteps;
  }
  if (task.brainBusyWaitMs !== undefined) {
    // Menunggu otak idle sebelum prompt berikutnya (mis. sesudah
    // keputusan ditolak); bukan fatal brain_busy. Bawaan app 120000.
    if (!Number.isFinite(task.brainBusyWaitMs) ||
        task.brainBusyWaitMs < 0 || task.brainBusyWaitMs > 1_800_000) {
      throw new Error("brainBusyWaitMs harus 0..1800000");
    }
    out.brainBusyWaitMs = task.brainBusyWaitMs;
  }
  if (task.doneWhen !== undefined) {
    // Verifier deterministik pilihan induk atas snapshot segar.
    out.doneWhen = validatePlanCondition(task.doneWhen);
  }
  if (task.maxInvalidDecisions !== undefined) {
    if (!Number.isInteger(task.maxInvalidDecisions) ||
        task.maxInvalidDecisions < 0 || task.maxInvalidDecisions > 100) {
      throw new Error("maxInvalidDecisions harus bilangan bulat 0..100");
    }
    out.maxInvalidDecisions = task.maxInvalidDecisions;
  }
  if (task.maxConsecutiveFailures !== undefined) {
    if (!Number.isInteger(task.maxConsecutiveFailures) ||
        task.maxConsecutiveFailures < 0 ||
        task.maxConsecutiveFailures > 100) {
      throw new Error("maxConsecutiveFailures harus bilangan bulat 0..100");
    }
    out.maxConsecutiveFailures = task.maxConsecutiveFailures;
  }
  if (task.plan !== undefined) {
    if (out.mode && out.mode !== "plan") {
      throw new Error("plan hanya untuk mode plan");
    }
    out.mode = "plan";
    out.plan = validateSpecialistPlan(task.plan);
  }
  return out;
}

export function validateSpecialistAction(action) {
  if (!action || typeof action !== "object") {
    throw new Error("aksi spesialis harus object {type,...}");
  }
  const type = String(action.type ?? "").toLowerCase();
  if (!SPECIALIST_ACTIONS.includes(type)) {
    throw new Error(
      `type aksi agen kecil tidak dikenal: ${type} (${SPECIALIST_ACTIONS.join("|")})`);
  }
  if (type === "bulk_act") {
    const act = String(action.action ?? "check").trim().toLowerCase();
    if (!["check", "uncheck", "click"].includes(act)) {
      throw new Error("bulk_act action harus check/uncheck/click");
    }
    if (act === "click" && !String(action.name ?? "").trim()) {
      throw new Error("bulk_act click butuh name (tombol yang diulang)");
    }
    const out = { ...action, type, action: act };
    if (action.maxItems !== undefined) {
      out.maxItems = Math.max(1, Math.min(200,
        Math.round(Number(action.maxItems)) || 50));
    }
    return out;
  }
  return { ...action, type };
}

// --- Rencana lokal multi-langkah -------------------------------------
// Induk menyusun rencana sekali; agen kecil mengeksekusinya lokal
// dari snapshot DOM slotnya dan hanya eskalasi saat di luar rencana,
// error, pause user, atau selesai. Node: {do:aksi}|aksi polos,
// {if:kondisi,then:[],else:[]}, {while:kondisi,do:[]},
// {repeat:{times,until},do:[]}, {forEach:{items:[]},do:[]}
// ({{item}}/{{index}}), {waitFor:kondisi,timeoutMs,pollMs},
// {collect:spesifikasi|[...]}, {try:[],onError:[]|"continue"},
// {escalate:{reason}}, {done:{...}}, {fail:{...}}.
// Kondisi: {all}/{any}/{not}, {element:{role,name,context,enabled,
// checked,exact}}, {textContains}, {urlContains}, {urlMatches},
// {titleContains}, {dialog}, {popup}, {count:{element,atLeast}},
// {price:{element,lt|lte|gt|gte|eq}}.
export const PLAN_CONDITION_KEYS = [
  "all", "any", "not", "element", "exists", "textContains",
  "urlContains", "urlMatches", "titleContains", "dialog", "popup",
  "count", "price",
];

export function validatePlanCondition(cond, path = "kondisi") {
  if (!cond || typeof cond !== "object" || Array.isArray(cond)) {
    throw new Error(`${path} harus object kondisi`);
  }
  const keys = Object.keys(cond);
  if (!keys.some((k) => PLAN_CONDITION_KEYS.includes(k))) {
    throw new Error(
      `${path} tidak dikenal: ${keys.join(",")} ` +
      `(${PLAN_CONDITION_KEYS.join("|")})`);
  }
  for (const k of ["all", "any"]) {
    if (cond[k] !== undefined) {
      if (!Array.isArray(cond[k])) throw new Error(`${path}.${k} harus array`);
      cond[k].forEach((c, i) => validatePlanCondition(c, `${path}.${k}[${i}]`));
    }
  }
  if (cond.not !== undefined) validatePlanCondition(cond.not, `${path}.not`);
  return cond;
}

function validatePlanNodes(nodes, path) {
  if (!Array.isArray(nodes)) throw new Error(`${path} harus array node`);
  nodes.forEach((node, i) => {
    const p = `${path}[${i}]`;
    if (!node || typeof node !== "object" || Array.isArray(node)) {
      throw new Error(`${p} harus object node`);
    }
    if (node.if !== undefined) {
      validatePlanCondition(node.if, `${p}.if`);
      if (node.then !== undefined) validatePlanNodes(node.then, `${p}.then`);
      if (node.else !== undefined) validatePlanNodes(node.else, `${p}.else`);
    } else if (node.while !== undefined) {
      validatePlanCondition(node.while, `${p}.while`);
      validatePlanNodes(node.do ?? [], `${p}.do`);
    } else if (node.repeat !== undefined) {
      if (node.repeat?.until !== undefined) {
        validatePlanCondition(node.repeat.until, `${p}.repeat.until`);
      }
      validatePlanNodes(node.do ?? [], `${p}.do`);
    } else if (node.forEach !== undefined) {
      if (!Array.isArray(node.forEach?.items)) {
        throw new Error(`${p}.forEach.items harus array`);
      }
      validatePlanNodes(node.do ?? [], `${p}.do`);
    } else if (node.waitFor !== undefined) {
      validatePlanCondition(node.waitFor, `${p}.waitFor`);
    } else if (node.collect !== undefined) {
      const specs = Array.isArray(node.collect) ? node.collect : [node.collect];
      for (const s of specs) {
        if (!s?.key) throw new Error(`${p}.collect butuh key`);
      }
    } else if (node.try !== undefined) {
      validatePlanNodes(node.try, `${p}.try`);
      if (Array.isArray(node.onError)) {
        validatePlanNodes(node.onError, `${p}.onError`);
      }
    } else if (node.escalate !== undefined || node.done !== undefined ||
        node.fail !== undefined) {
      // Node akhir/eskalasi pilihan induk.
    } else if (node.do !== undefined) {
      validateSpecialistAction(node.do);
    } else if (node.type !== undefined) {
      validateSpecialistAction(node);
    } else {
      throw new Error(
        `${p} node rencana tidak dikenal: ${Object.keys(node).join(",")}`);
    }
  });
  return nodes;
}

// Validasi + normalisasi rencana induk. Tanpa batas langkah dari
// client/app: pengulangan/timeout/kondisi berhenti pilihan induk.
export function validateSpecialistPlan(plan) {
  const obj = Array.isArray(plan) ? { steps: plan } : plan;
  if (!obj || typeof obj !== "object") {
    throw new Error("rencana agen kecil harus object {steps:[...]} atau array node");
  }
  if (!Array.isArray(obj.steps)) {
    throw new Error("rencana agen kecil butuh steps [node,...]");
  }
  validatePlanNodes(obj.steps, "steps");
  const out = { steps: obj.steps };
  if (obj.evidence !== undefined) {
    if (!Array.isArray(obj.evidence)) throw new Error("plan.evidence harus array");
    for (const s of obj.evidence) {
      if (!s?.key) throw new Error("plan.evidence butuh key");
    }
    out.evidence = obj.evidence;
  }
  if (obj.onComplete !== undefined) out.onComplete = String(obj.onComplete);
  if (obj.summary !== undefined) out.summary = String(obj.summary);
  if (obj.timeoutMs !== undefined) out.timeoutMs = obj.timeoutMs;
  return out;
}

// Evaluator kondisi yang sama dengan app, untuk pratinjau induk dan
// selftest. Otoritas eksekusi tetap app atas snapshot DOM lokalnya.
const planNorm = (s) => String(s ?? "").toLowerCase().replace(/\s+/g, " ").trim();

// --- Otak lokal slot (mode mandiri) ---------------------------------
// Cermin validasi app untuk keputusan otak side-chat slot: hanya JSON
// di antara penanda kaku yang diterima, aksi divalidasi terhadap
// snapshot terakhir, teks bebas tidak pernah ditebak jadi aksi.
export function parseBrainAction(text) {
  // Parser streaming: penanda kaku + kurung seimbang (kurung di
  // dalam string diabaikan), jadi aksi lengkap terdeteksi sebelum
  // penanda akhir selesai digenerasi. Teks bebas ditolak.
  const s = String(text ?? "");
  const start = s.indexOf("<<<MH_ACTION>>>");
  if (start < 0) return null;
  const bodyStart = s.indexOf("{", start);
  if (bodyStart < 0) return null;
  let depth = 0, inString = false, escaped = false;
  for (let i = bodyStart; i < s.length; i++) {
    const ch = s[i];
    if (escaped) { escaped = false; continue; }
    if (inString && ch === "\\") { escaped = true; continue; }
    if (ch === '"') { inString = !inString; continue; }
    if (inString) continue;
    if (ch === "{") depth += 1;
    else if (ch === "}") {
      depth -= 1;
      if (depth === 0) {
        try {
          const parsed = JSON.parse(s.slice(bodyStart, i + 1));
          return parsed && typeof parsed === "object" &&
            !Array.isArray(parsed) ? parsed : null;
        } catch { return null; }
      }
    }
  }
  return null;
}

// Ranking snapshot v2 (cermin app): skor + kuota bucket
// modal > bottom-bar > cocok kata tugas > form/viewport.
// Dipakai selftest fixture; app menegakkan hal yang sama di DOM.
export function rankSnapshotCandidates(candidates, limit, taskTerms = []) {
  const terms = taskTerms.map((t) => planNorm(t)).filter((t) => t.length >= 3);
  const score = (c) => {
    const name = planNorm(c.name ?? "");
    let sc = { modal: 1000, "bottom-bar": 900, form: 350,
      viewport: 500, offscreen: 80 }[c.bucket ?? "viewport"] ?? 80;
    const hay = `${name} ${planNorm(c.context ?? "")}`;
    for (const t of terms) if (hay.includes(t)) sc += 600;
    if (["checkbox", "radio", "switch"].includes(c.role)) sc += 220;
    if (/(pilih semua|select all)/.test(name)) sc += 320;
    if (/(^| )(hapus|delete|remove)( |$)/.test(name)) sc += 260;
    if (/(checkout|bayar|beli sekarang|buy now)/.test(name)) sc += 240;
    if (c.role === "button") sc += 120;
    if (["textbox", "searchbox", "combobox"].includes(c.role)) sc += 160;
    if (c.role === "link") sc -= 60;
    if (!c.name) sc -= 120;
    if (c.enabled === false) sc -= 40;
    return sc;
  };
  const scored = candidates
    .map((c, index) => ({ c, index, score: score(c) }))
    .sort((a, b) => b.score - a.score || a.index - b.index);
  if (scored.length <= limit) return scored.map((x) => x.c);
  const caps = {
    modal: Math.max(4, Math.ceil(limit * 0.45)),
    "bottom-bar": Math.max(3, Math.ceil(limit * 0.3)),
    form: Math.max(4, Math.ceil(limit * 0.35)),
    viewport: Math.max(6, Math.ceil(limit * 0.6)),
    offscreen: Math.max(3, Math.ceil(limit * 0.3)),
  };
  const counts = {}, selected = [], chosen = new Set();
  for (const x of scored) {
    if (selected.length >= limit) break;
    const b = x.c.bucket ?? "viewport";
    if ((counts[b] ?? 0) >= (caps[b] ?? limit)) continue;
    counts[b] = (counts[b] ?? 0) + 1;
    selected.push(x.c); chosen.add(x.c);
  }
  for (const x of scored) {
    if (selected.length >= limit || chosen.has(x.c)) continue;
    selected.push(x.c); chosen.add(x.c);
  }
  return selected;
}

export function validateBrainAction(action, snapshot) {
  const bad = (reason) => {
    throw new Error(`brain_action_invalid: ${reason}`);
  };
  if (!action || typeof action !== "object" || Array.isArray(action)) {
    bad("keputusan otak harus object JSON satu aksi");
  }
  const type = String(action.type ?? "").trim().toLowerCase();
  if (!SPECIALIST_ACTIONS.includes(type)) {
    bad(`type tidak dikenal: ${type}`);
  }
  const out = { type };
  if (action.delayMs !== undefined) {
    if (!Number.isFinite(action.delayMs) ||
        action.delayMs < 0 || action.delayMs > 60_000) {
      bad("delayMs di luar 0..60000");
    }
    out.delayMs = action.delayMs;
  }
  const elementsFor = (target) => target === "popup"
    ? (snapshot?.popupSnapshot?.elements ?? [])
    : (snapshot?.elements ?? []);
  if (type === "navigate") {
    let uri;
    try { uri = new URL(String(action.url ?? "")); }
    catch { bad("url tidak valid"); }
    if (!["http:", "https:"].includes(uri.protocol) ||
        !uri.hostname || uri.username || uri.password) {
      bad("url hanya http/https tanpa kredensial");
    }
    out.url = String(action.url);
  } else if (type === "semantic_act") {
    const act = String(action.action ?? "click").trim().toLowerCase();
    if (!["click", "fill", "type", "select", "check", "uncheck"]
        .includes(act)) bad(`action semantik tidak dikenal: ${act}`);
    out.action = act;
    const target = String(action.target ?? "").trim().toLowerCase();
    if (target && target !== "popup") bad("target hanya boleh popup");
    if (target === "popup") out.target = "popup";
    const elements = elementsFor(target);
    if (action.ref) {
      if (!elements.some((el) => el.ref === action.ref)) {
        bad(`ref ${action.ref} tidak ada di snapshot terakhir`);
      }
      out.ref = action.ref;
    } else if (Number.isInteger(action.n) && action.n > 0) {
      if (!elements.some((el) => el.n === action.n)) {
        bad(`nomor elemen ${action.n} tidak ada di snapshot`);
      }
      out.n = action.n;
    } else if (action.selector) {
      out.selector = String(action.selector);
    } else if (Number.isFinite(action.x) && Number.isFinite(action.y)) {
      out.x = action.x; out.y = action.y;
    } else if (action.name) {
      const name = planNorm(action.name);
      const role = planNorm(action.role);
      const context = planNorm(action.context);
      const match = elements.some((el) =>
        (!role || planNorm(el.role) === role) &&
        planNorm(el.name).includes(name) &&
        (!context || planNorm(el.context).includes(context)));
      if (!match) {
        bad(`elemen "${action.name}" tidak ada di snapshot terakhir`);
      }
      out.name = String(action.name);
      if (role) out.role = String(action.role);
      if (context) out.context = String(action.context);
      if (action.exact !== undefined) out.exact = !!action.exact;
    } else {
      bad("semantic_act butuh ref/n/name/selector/x-y");
    }
    if (["fill", "type", "select"].includes(act)) {
      if (action.value === undefined && action.text === undefined) {
        bad("fill/select butuh value");
      }
      const value = String(action.value ?? action.text ?? "");
      if (value.length > 10_000) bad("value terlalu panjang");
      out.value = value;
    }
    if (action.submit !== undefined) out.submit = !!action.submit;
  } else if (type === "bulk_act") {
    const act = String(action.action ?? "check").trim().toLowerCase();
    if (!["check", "uncheck", "click"].includes(act)) {
      bad("bulk_act action harus check/uncheck/click");
    }
    out.action = act;
    const target = String(action.target ?? "").trim().toLowerCase();
    if (target && target !== "popup") bad("target hanya boleh popup");
    if (target === "popup") out.target = "popup";
    const role = String(action.role ?? "").trim().toLowerCase();
    if (role) out.role = role;
    const name = String(action.name ?? "").trim();
    if (name) {
      const wanted = planNorm(name);
      const exists = elementsFor(target).some((el) =>
        planNorm(el.name).includes(wanted));
      if (!exists) {
        bad(`target bulk "${name}" tidak ada di snapshot terakhir`);
      }
      out.name = name;
    }
    if (act === "click" && !name) {
      bad("bulk_act click butuh name (tombol yang diulang)");
    }
    const context = String(action.context ?? "").trim();
    if (context) out.context = context;
    if (action.exact !== undefined) out.exact = !!action.exact;
    out.maxItems = Math.max(1, Math.min(200,
      Math.round(Number(action.maxItems)) || 50));
    const confirmName = String(action.confirmName ?? "").trim();
    if (confirmName) out.confirmName = confirmName;
  } else if (type === "click") {
    if (String(action.target ?? "").toLowerCase() === "popup") {
      out.target = "popup";
    }
    if (action.selector) out.selector = String(action.selector);
    else if (action.text) {
      const haystack = planNorm([
        snapshot?.title ?? "",
        ...planSnapshotElements(snapshot)
          .flatMap((el) => [el.name ?? "", el.context ?? ""]),
      ].join(" "));
      if (!haystack.includes(planNorm(action.text))) {
        bad(`teks klik "${action.text}" tidak ada di snapshot terakhir`);
      }
      out.text = String(action.text);
    } else if (Number.isFinite(action.x) && Number.isFinite(action.y)) {
      out.x = action.x; out.y = action.y;
    } else bad("click butuh selector/text/x-y");
  } else if (type === "type") {
    if (!action.selector) bad("type butuh selector");
    if (action.text === undefined) bad("type butuh text");
    if (String(action.text).length > 10_000) bad("text terlalu panjang");
    out.selector = String(action.selector);
    out.text = String(action.text);
    out.submit = !!action.submit;
  } else if (type === "scroll") {
    if (!Number.isFinite(action.dy)) bad("scroll butuh dy");
    out.dy = action.dy;
  } else if (type === "done") {
    out.summary = String(action.summary ?? "").slice(0, 2000);
    if (action.evidence && typeof action.evidence === "object") {
      out.evidence = action.evidence;
    }
  } else if (type === "fail") {
    out.summary = String(action.reason ?? action.summary ?? "")
      .slice(0, 2000);
    if (action.evidence && typeof action.evidence === "object") {
      out.evidence = action.evidence;
    }
  }
  return out;
}

// Tanda tangan anti-loop: nilai isian tidak ikut, panjangnya saja.
export function brainActionSignature(action) {
  const copy = { ...action };
  if (copy.value !== undefined) {
    copy.value = `<${String(copy.value).length} char>`;
  }
  if (copy.type === "type" && copy.text !== undefined) {
    copy.text = `<${String(copy.text).length} char>`;
  }
  delete copy.delayMs;
  return JSON.stringify(copy);
}

export function planSnapshotElements(snapshot) {
  return [
    ...(snapshot?.elements ?? []),
    ...(snapshot?.popupSnapshot?.elements ?? []),
  ];
}

export function planElementMatches(el, spec = {}) {
  if (spec.role && planNorm(el.role) !== planNorm(spec.role)) return false;
  if (spec.name) {
    const elName = planNorm(el.name);
    const wanted = planNorm(spec.name);
    if (spec.exact ? elName !== wanted : !elName.includes(wanted)) return false;
  }
  if (spec.context &&
      !planNorm(el.context).includes(planNorm(spec.context))) return false;
  if (spec.enabled !== undefined &&
      (el.enabled ?? true) !== spec.enabled) return false;
  if (spec.checked !== undefined &&
      (el.checked ?? false) !== spec.checked) return false;
  return true;
}

export function planParseNumber(text) {
  // Utamakan angka setelah penanda mata uang ("breadboard 830
  // Rp25.000" -> 25000, bukan nomor model 830).
  const s = String(text ?? "");
  const m = s.match(/(?:rp|idr|\$)\s*(\d{1,3}(?:[.,]\d{3})+(?:[.,]\d+)?|\d+(?:[.,]\d+)?)/i)
    ?.slice(1) ?? s.match(
    /\d{1,3}(?:[.,]\d{3})+(?:[.,]\d+)?|\d+(?:[.,]\d+)?/);
  if (!m) return null;
  let raw = m[0];
  raw = /^\d{1,3}([.,]\d{3})+$/.test(raw)
    ? raw.replaceAll(".", "").replaceAll(",", "")
    : raw.replace(",", ".");
  const n = Number(raw);
  return Number.isFinite(n) ? n : null;
}

export function evaluatePlanCondition(cond, snapshot) {
  validatePlanCondition(cond);
  const elements = planSnapshotElements(snapshot);
  const matching = (spec) => elements.filter((el) => planElementMatches(el, spec));
  const text = [
    snapshot?.title ?? "", snapshot?.url ?? "",
    ...elements.flatMap((el) => [el.name ?? "", el.context ?? ""]),
  ].join("\n");
  if (cond.all) return cond.all.every((c) => evaluatePlanCondition(c, snapshot));
  if (cond.any) return cond.any.some((c) => evaluatePlanCondition(c, snapshot));
  if (cond.not) return !evaluatePlanCondition(cond.not, snapshot);
  if (cond.element || cond.exists) {
    return matching(cond.element ?? cond.exists).length > 0;
  }
  if (cond.textContains !== undefined) {
    return planNorm(text).includes(planNorm(cond.textContains));
  }
  if (cond.urlContains !== undefined) {
    return String(snapshot?.url ?? "").toLowerCase()
      .includes(String(cond.urlContains).toLowerCase());
  }
  if (cond.urlMatches !== undefined) {
    return new RegExp(cond.urlMatches, "i").test(snapshot?.url ?? "");
  }
  if (cond.titleContains !== undefined) {
    return planNorm(snapshot?.title).includes(planNorm(cond.titleContains));
  }
  if (cond.dialog !== undefined) {
    return Boolean(snapshot?.dialogPresent) === cond.dialog;
  }
  if (cond.popup !== undefined) {
    return ((snapshot?.popups?.length ?? 0) > 0) === cond.popup;
  }
  if (cond.count) {
    const n = matching(cond.count.element ?? {}).length;
    if (cond.count.atLeast !== undefined && n < cond.count.atLeast) return false;
    if (cond.count.atMost !== undefined && n > cond.count.atMost) return false;
    if (cond.count.equals !== undefined && n !== cond.count.equals) return false;
    return true;
  }
  if (cond.price) {
    const texts = cond.price.element
      ? matching(cond.price.element).map(
          (el) => `${el.context ?? ""} ${el.name ?? ""}`)
      : [text];
    const price = texts.map(planParseNumber).find((n) => n !== null);
    if (price === undefined || price === null) return false;
    if (cond.price.lt !== undefined && !(price < cond.price.lt)) return false;
    if (cond.price.lte !== undefined && !(price <= cond.price.lte)) return false;
    if (cond.price.gt !== undefined && !(price > cond.price.gt)) return false;
    if (cond.price.gte !== undefined && !(price >= cond.price.gte)) return false;
    if (cond.price.eq !== undefined && price !== cond.price.eq) return false;
    return true;
  }
  throw new Error(`kondisi rencana tidak dikenal: ${Object.keys(cond).join(",")}`);
}

// ---------------------------------------------------------------------------
// Aksi semantik: pencocokan peran + nama aksesibilitas.
// Logika murni ini dicerminkan di JS halaman dalam app (RemoteControl.kt)
// yang menjadi otoritas eksekusi; versi client dipakai untuk validasi awal,
// penjelasan kandidat, dan selftest lokal.
// ---------------------------------------------------------------------------

export const SEMANTIC_SYNONYMS = [
  ["simpan", "save", "simpan perubahan", "save changes"],
  ["hapus", "delete", "remove", "buang"],
  ["cari", "search", "temukan", "find"],
  ["masuk", "login", "log in", "sign in", "signin"],
  ["keluar", "logout", "log out", "sign out"],
  ["daftar", "register", "sign up", "signup", "buat akun", "create account"],
  ["bayar", "pay", "pembayaran", "payment"],
  ["bayar sekarang", "pay now"],
  ["checkout", "check out", "lanjut pembayaran", "proceed to checkout"],
  ["kirim", "send", "submit", "kirimkan"],
  ["batal", "cancel", "batalkan"],
  ["tutup", "close", "dismiss"],
  ["buka", "open"],
  ["lanjut", "continue", "next", "berikutnya", "selanjutnya"],
  ["kembali", "back", "sebelumnya", "previous"],
  ["setuju", "agree", "accept", "terima", "izinkan", "allow"],
  ["tolak", "decline", "reject", "deny"],
  ["unggah", "upload", "upload file", "unggah file"],
  ["unduh", "download"],
  ["tambah", "add", "tambahkan", "buat baru", "create", "new"],
  ["edit", "ubah", "editkan", "perbarui", "update"],
  ["lihat", "view", "tampilkan", "show", "detail", "details"],
  ["beli", "buy", "beli sekarang", "buy now"],
  ["keranjang", "cart", "tambah ke keranjang", "add to cart"],
  ["pesan", "order", "buat pesanan", "place order"],
  ["konfirmasi", "confirm", "ya", "yes", "oke", "ok"],
  ["tidak", "no"],
  ["pilih", "select", "choose"],
  ["email", "e-mail", "surel"],
  ["kata sandi", "password", "sandi"],
  ["nama pengguna", "username", "user name"],
  ["telepon", "phone", "nomor telepon", "phone number", "hp"],
  ["alamat", "address"],
  ["jumlah", "quantity", "qty"],
  ["harga", "price"],
  ["pengaturan", "settings", "setting"],
  ["beranda", "home"],
  ["profil", "profile", "akun", "account"],
  ["notifikasi", "notifications", "notification"],
  ["pesan masuk", "inbox", "messages"],
];

export const SEMANTIC_ROLE_ALIASES = {
  dropdown: ["combobox", "listbox"],
  select: ["combobox", "listbox"],
  input: ["textbox", "searchbox", "spinbutton"],
  textfield: ["textbox", "searchbox"],
  field: ["textbox", "searchbox", "combobox", "spinbutton"],
  toggle: ["switch", "checkbox"],
  check: ["checkbox"],
};

export function normalizeSemanticName(value) {
  return String(value ?? "")
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim()
    .replace(/\s+/g, " ");
}

export function semanticNameVariants(query) {
  const q = normalizeSemanticName(query);
  const variants = new Map([[q, false]]);
  if (!q) return variants;
  for (const group of SEMANTIC_SYNONYMS) {
    const normalized = group.map(normalizeSemanticName);
    if (normalized.includes(q)) {
      for (const term of normalized) if (!variants.has(term)) variants.set(term, true);
      continue;
    }
    // Ganti satu frasa sinonim di dalam query yang lebih panjang,
    // mis. "simpan draft" -> "save draft".
    for (const term of normalized) {
      if (!term || !(` ${q} `).includes(` ${term} `)) continue;
      for (const alt of normalized) {
        const replaced = ` ${q} `.replace(` ${term} `, ` ${alt} `).trim();
        if (!variants.has(replaced)) variants.set(replaced, true);
      }
    }
  }
  return variants;
}

const SEMANTIC_SOURCE_WEIGHTS = {
  visible: 100, aria: 100, label: 100, value: 96, alt: 92,
  placeholder: 88, title: 76, testid: 68, name: 64, id: 60, context: 45,
};

// Konteks cocok bila frasanya muncul apa adanya, atau semua katanya
// muncul dengan urutan bebas (mis. "Backpack Sauce Labs" / "$29.99"
// terhadap konteks kartu "Sauce Labs Backpack ... $29.99").
export function contextMatchesSemantic(haystack, needle) {
  if (!needle) return false;
  if (haystack.includes(needle)) return true;
  const tokens = needle.split(" ");
  if (tokens.length < 2) return false;
  const hay = ` ${haystack} `;
  return tokens.every((token) => hay.includes(` ${token} `));
}

export function scoreSemanticCandidate(candidate, query, { role, context, exact = false } = {}) {
  if (role) {
    const wanted = normalizeSemanticName(role).replace(/ /g, "");
    const aliases = SEMANTIC_ROLE_ALIASES[wanted] || [wanted];
    if (!aliases.includes(String(candidate.role || "").toLowerCase())) return null;
  }
  const variants = semanticNameVariants(query);
  const sources = candidate.names?.length
    ? candidate.names
    : [{ value: candidate.name || "", source: candidate.nameSource || "visible" }];
  let best = null;
  for (const entry of sources) {
    const value = normalizeSemanticName(entry.value);
    if (!value) continue;
    const weight = SEMANTIC_SOURCE_WEIGHTS[entry.source] ?? 70;
    for (const [variant, synonym] of variants) {
      if (!variant) continue;
      let score = null;
      if (value === variant) score = weight;
      else if (!exact && value.startsWith(variant)) score = weight - 12;
      else if (!exact && value.includes(variant)) score = weight - 18;
      else if (!exact && variant.includes(value) && value.length >= 3) score = weight - 24;
      if (score === null) continue;
      if (synonym) score -= 4;
      if (!best || score > best.score) {
        best = { score, source: entry.source, matchedName: entry.value, synonym };
      }
    }
  }
  if (!best) return null;
  if (context) {
    const haystack = normalizeSemanticName(
      `${candidate.context || ""} ${candidate.name || ""}`,
    );
    const needle = normalizeSemanticName(context);
    if (!contextMatchesSemantic(haystack, needle)) return null;
    best = { ...best, score: best.score + 15, contextMatched: true };
  }
  return best;
}

export function rankSemanticCandidates(candidates, query, options = {}) {
  return candidates
    .map((candidate, index) => {
      const match = scoreSemanticCandidate(candidate, query, options);
      return match ? { ...candidate, ...match, _index: index } : null;
    })
    .filter(Boolean)
    .sort((a, b) => b.score - a.score || a._index - b._index)
    .map(({ _index, ...candidate }) => candidate);
}

export function semanticAmbiguity(ranked) {
  if (ranked.length < 2) return null;
  const [first, second] = ranked;
  return first.score >= 60 && first.score - second.score <= 5
    ? ranked.filter((c) => first.score - c.score <= 5).slice(0, 10)
    : null;
}

// Ref snapshot bernomor: "3.12" = snapshot 3 nomor 12; "12"/12/"#12" =
// nomor 12 pada snapshot terakhir. Ref hanya berlaku di URL yang sama,
// maks 10 menit, elemen masih ada dan peran+namanya tidak berubah;
// selain itu app menolak dengan stale_ref (tidak klik elemen lain).
export function parseSemanticRef(ref) {
  if (typeof ref === "number" && Number.isInteger(ref) && ref > 0) {
    return { snapshotId: null, n: ref };
  }
  const raw = String(ref ?? "").trim().replace(/^#/, "");
  let m = raw.match(/^(\d+)\.(\d+)$/);
  if (m && Number(m[1]) > 0 && Number(m[2]) > 0) {
    return { snapshotId: Number(m[1]), n: Number(m[2]) };
  }
  if (/^\d+$/.test(raw) && Number(raw) > 0) {
    return { snapshotId: null, n: Number(raw) };
  }
  return null;
}

// Auto-wait: semantic_act menunggu target siap+stabil maks waitMs
// (default app 10 dtk; click/type 5 dtk), dibatasi 0..30.000 ms.
export function normalizeWaitMs(waitMs, defaultMs = 10_000) {
  if (waitMs === undefined || waitMs === null) return defaultMs;
  const value = Number(waitMs);
  if (!Number.isFinite(value) || value < 0) {
    throw new Error("waitMs harus bilangan >= 0 (maks 30000).");
  }
  return Math.min(30_000, Math.round(value));
}

const PROTOCOL_SALT = "musehub-remote-v1";
const MAX_TS_SKEW_MS = 5 * 60 * 1000;
const DEFAULT_PAIR_TIMEOUT_MS = 120_000;
const DEFAULT_COMMAND_TIMEOUT_MS = 30_000;

// ---------------------------------------------------------------------------
// Encoding / key helpers (exported for tests and reuse)
// ---------------------------------------------------------------------------

export function b64url(buf) {
  return Buffer.from(buf).toString("base64url");
}

export function unb64url(str) {
  return Buffer.from(str, "base64url");
}

export function fingerprint(signPubB64url) {
  return crypto
    .createHash("sha256")
    .update(unb64url(signPubB64url))
    .digest("base64url")
    .slice(0, 16);
}

// Sidik jari pairing yang dicocokkan user: popup di HP menampilkan nilai
// ini untuk kunci agent, agent client menampilkan nilai yang sama saat
// menunggu persetujuan; untuk kunci device, HP menampilkannya di
// pengaturan Kendali Browser dan agent menampilkannya saat mem-pin.
// Derivasi atas BYTES kunci (bukan string base64url) supaya varian
// encoding (padding dsb.) tidak mengubah sidik jari. Harus persis sama
// dengan RemoteControl.agentFingerprint di Android.
export function pairingFingerprint(signPubB64url, encPubB64url) {
  const digest = crypto
    .createHash("sha256")
    .update(Buffer.from("musehub-pairing-fingerprint-v1|", "utf8"))
    .update(unb64url(signPubB64url))
    .update(unb64url(encPubB64url))
    .digest();
  return digest
    .subarray(0, 8)
    .toString("hex")
    .toUpperCase()
    .replace(/(.{4})(?=.)/g, "$1-");
}

// Cek kunci device yang diterima dari relay terhadap pin tersimpan.
// pin null/rusak -> "pin" (simpan sekarang: pairing baru, atau migrasi
// pairing lama pada koneksi pertama setelah upgrade). Kunci persis sama
// -> "ok". Beda -> "mismatch" (relay menyubstitusi kunci, atau kunci
// device memang berganti; koneksi harus ditolak).
export function checkDevicePin(pin, deviceSignPub, deviceEncPub) {
  if (!pin || typeof pin.signPub !== "string" || typeof pin.encPub !== "string") {
    return "pin";
  }
  return pin.signPub === deviceSignPub && pin.encPub === deviceEncPub
    ? "ok"
    : "mismatch";
}

// Pesan yang ditandatangani device untuk keputusan pairing (v2): mengikat
// agentId ke kunci sign+enc agent yang persis disetujui user, plus nonce
// sekali pakai + ts anti-replay. Relay menolak keputusan yang kuncinya
// tidak cocok dengan socket pending, nonce-nya sudah dipakai, atau ts
// basi. Format harus persis sama di Android (RemoteControl) dan relay.
export function pairDecisionMessage({
  deviceId, agentId, approve, always,
  agentSignPub, agentEncPub, nonce, ts,
}) {
  return (
    `pair_decision2|${deviceId}|${agentId}|${approve}|${always}|` +
    `${agentSignPub}|${agentEncPub}|${nonce}|${ts}`
  );
}

// Sama untuk pencabutan: replay revoke lama tidak bisa mencabut agent
// yang sudah pairing ulang dengan kunci baru, karena kuncinya terikat.
export function revokeMessage({
  deviceId, agentId, agentSignPub, agentEncPub, nonce, ts,
}) {
  return (
    `revoke_agent2|${deviceId}|${agentId}|` +
    `${agentSignPub}|${agentEncPub}|${nonce}|${ts}`
  );
}

function generateKeypair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", {
    namedCurve: "P-256",
  });
  return {
    publicKey: b64url(publicKey.export({ type: "spki", format: "der" })),
    privateKey: b64url(privateKey.export({ type: "pkcs8", format: "der" })),
  };
}

export function defaultKeyDir() {
  return path.join(os.homedir(), ".musehub-agent");
}

// Load agent keys from <keyDir>/keys.json, creating them on first run.
// File is written mode 0600 inside a 0700 directory.
export function loadOrCreateKeys(keyDir = defaultKeyDir()) {
  const file = path.join(keyDir, "keys.json");
  if (fs.existsSync(file)) {
    const keys = JSON.parse(fs.readFileSync(file, "utf8"));
    if (!keys.sign?.privateKey || !keys.sign?.publicKey || !keys.enc?.privateKey || !keys.enc?.publicKey) {
      throw new Error(`File kunci rusak: ${file} — hapus file itu untuk membuat kunci baru (perlu pairing ulang).`);
    }
    keys.agentId = fingerprint(keys.sign.publicKey);
    try {
      fs.chmodSync(file, 0o600);
    } catch {
      /* best effort */
    }
    return keys;
  }
  fs.mkdirSync(keyDir, { recursive: true, mode: 0o700 });
  const keys = {
    version: 1,
    sign: generateKeypair(),
    enc: generateKeypair(),
    createdAt: new Date().toISOString(),
  };
  keys.agentId = fingerprint(keys.sign.publicKey);
  fs.writeFileSync(file, JSON.stringify(keys, null, 2) + "\n", { mode: 0o600 });
  fs.chmodSync(file, 0o600);
  return keys;
}

function privateKeyObject(pkcs8B64url) {
  return crypto.createPrivateKey({
    key: unb64url(pkcs8B64url),
    format: "der",
    type: "pkcs8",
  });
}

function publicKeyObject(spkiB64url) {
  return crypto.createPublicKey({
    key: unb64url(spkiB64url),
    format: "der",
    type: "spki",
  });
}

// Sign a UTF-8 string, return raw r||s signature base64url.
export function signString(privatePkcs8B64url, message) {
  const sig = crypto.sign("sha256", Buffer.from(message, "utf8"), {
    key: privateKeyObject(privatePkcs8B64url),
    dsaEncoding: "ieee-p1363",
  });
  return b64url(sig);
}

// Verify a raw r||s signature base64url over a UTF-8 string.
export function verifyString(signPubB64url, sigB64url, message) {
  try {
    return crypto.verify(
      "sha256",
      Buffer.from(message, "utf8"),
      { key: publicKeyObject(signPubB64url), dsaEncoding: "ieee-p1363" },
      unb64url(sigB64url),
    );
  } catch {
    return false;
  }
}

// Derive the AES-256-GCM key shared with the device:
// HKDF-SHA256(ECDH(encPriv, deviceEncPub), salt, info="<deviceId>|<agentId>").
export function deriveSharedKey(encPrivatePkcs8B64url, deviceEncPubB64url, deviceId, agentId) {
  const shared = crypto.diffieHellman({
    privateKey: privateKeyObject(encPrivatePkcs8B64url),
    publicKey: publicKeyObject(deviceEncPubB64url),
  });
  const key = crypto.hkdfSync(
    "sha256",
    shared,
    Buffer.from(PROTOCOL_SALT, "utf8"),
    Buffer.from(`${deviceId}|${agentId}`, "utf8"),
    32,
  );
  return Buffer.from(key);
}

function aad(deviceId, agentId, from) {
  return Buffer.from(`${PROTOCOL_SALT}|${deviceId}|${agentId}|${from}`, "utf8");
}

// Encrypt a plaintext object -> {iv, ct} base64url (ct = ciphertext||tag).
export function encryptMessage(key, plaintextObj, { deviceId, agentId, from }) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", key, iv);
  cipher.setAAD(aad(deviceId, agentId, from));
  const body = Buffer.concat([
    cipher.update(Buffer.from(JSON.stringify(plaintextObj), "utf8")),
    cipher.final(),
  ]);
  const ct = Buffer.concat([body, cipher.getAuthTag()]);
  return { iv: b64url(iv), ct: b64url(ct) };
}

// Decrypt {iv, ct} base64url -> plaintext object. Throws on tamper/AAD mismatch.
export function decryptMessage(key, ivB64url, ctB64url, { deviceId, agentId, from }) {
  const iv = unb64url(ivB64url);
  const ct = unb64url(ctB64url);
  if (iv.length !== 12) throw new Error("iv tidak valid (harus 12 byte)");
  if (ct.length < 17) throw new Error("ciphertext terlalu pendek");
  const body = ct.subarray(0, ct.length - 16);
  const tag = ct.subarray(ct.length - 16);
  const decipher = crypto.createDecipheriv("aes-256-gcm", key, iv);
  decipher.setAAD(aad(deviceId, agentId, from));
  decipher.setAuthTag(tag);
  const plain = Buffer.concat([decipher.update(body), decipher.final()]);
  return JSON.parse(plain.toString("utf8"));
}

// Validate an incoming plaintext's seq/ts. Returns an error string or null.
// seq must strictly increase within a session; ts must be fresh (±5 min).
export function checkSeqTs(lastSeq, msg, now = Date.now()) {
  if (!Number.isInteger(msg.seq) || msg.seq < 1) return "seq tidak valid";
  if (msg.seq <= lastSeq) return `seq tidak naik (${msg.seq} <= ${lastSeq})`;
  if (typeof msg.ts !== "number" || Math.abs(now - msg.ts) > MAX_TS_SKEW_MS) {
    return "ts basi / jam tidak sinkron";
  }
  return null;
}

// ---------------------------------------------------------------------------
// Config: flags > env > ~/.musehub-agent/config.json (last used)
// ---------------------------------------------------------------------------

export function loadSavedConfig(keyDir = defaultKeyDir()) {
  try {
    return JSON.parse(fs.readFileSync(path.join(keyDir, "config.json"), "utf8"));
  } catch {
    return {};
  }
}

export function saveConfig(keyDir, config) {
  fs.mkdirSync(keyDir, { recursive: true, mode: 0o700 });
  const file = path.join(keyDir, "config.json");
  fs.writeFileSync(file, JSON.stringify(config, null, 2) + "\n", { mode: 0o600 });
  try {
    fs.chmodSync(file, 0o600);
  } catch {
    /* best effort */
  }
}

export function resolveConfig({ relayUrl, deviceId, name, keyDir = defaultKeyDir() } = {}) {
  const saved = loadSavedConfig(keyDir);
  return {
    relayUrl: relayUrl || process.env.MUSEHUB_RELAY_URL || saved.relayUrl || null,
    deviceId: deviceId || process.env.MUSEHUB_DEVICE_ID || saved.deviceId || null,
    name: name || process.env.MUSEHUB_AGENT_NAME || saved.name || os.hostname() || "musehub-agent",
    keyDir,
  };
}

// Accept https://host, wss://host, or a full .../ws URL; return the WS URL.
export function relayWsUrl(relayUrl, deviceId) {
  if (!relayUrl) throw new Error("Relay URL belum diset (flag --relay / env MUSEHUB_RELAY_URL).");
  if (!deviceId) throw new Error("Device ID belum diset (flag --device / env MUSEHUB_DEVICE_ID). Ambil dari app MuseHub di HP.");
  let url;
  try {
    url = new URL(relayUrl);
  } catch {
    throw new Error(`Relay URL tidak valid: ${relayUrl}`);
  }
  if (url.protocol === "https:") url.protocol = "wss:";
  else if (url.protocol === "http:") url.protocol = "ws:";
  else if (url.protocol !== "wss:" && url.protocol !== "ws:") {
    throw new Error(`Relay URL harus https:// atau wss:// (dapat ${url.protocol}//)`);
  }
  if (!url.pathname.endsWith("/ws")) {
    url.pathname = url.pathname.replace(/\/$/, "") + "/ws";
  }
  url.searchParams.set("room", deviceId);
  return url.toString();
}

// ---------------------------------------------------------------------------
// MuseHubAgent
// Events: "event" (unsolicited device event plaintext),
//         "device_status" ({online}), "close" ({code, reason})
// ---------------------------------------------------------------------------

export class MuseHubAgent extends EventEmitter {
  constructor(options = {}) {
    super();
    const config = resolveConfig(options);
    this.relayUrl = config.relayUrl;
    this.deviceId = config.deviceId;
    this.name = config.name;
    this.keyDir = config.keyDir;
    this.pairTimeoutMs = options.pairTimeoutMs ?? DEFAULT_PAIR_TIMEOUT_MS;
    this.commandTimeoutMs = options.commandTimeoutMs ?? DEFAULT_COMMAND_TIMEOUT_MS;
    this.onLog = options.onLog || (() => {});

    this.keys = options.keys || loadOrCreateKeys(this.keyDir);
    // Pin hanya ditulis ke keys.json bila kunci memang dimuat dari disk;
    // kunci injeksi (options.keys) tetap di-pin di object-nya untuk
    // disimpan pemanggil, tanpa menimpa file kunci lain.
    this.keysFromDisk = !options.keys;
    this.agentId = this.keys.agentId || fingerprint(this.keys.sign.publicKey);
    // Sidik jari pairing agent ini: harus sama persis dengan popup di HP.
    this.pairingFingerprint = pairingFingerprint(
      this.keys.sign.publicKey,
      this.keys.enc.publicKey,
    );

    this.ws = null;
    this.connected = false;
    this.deviceOnline = null; // null = unknown yet
    this.deviceSignPub = null;
    this.deviceEncPub = null;
    this.sharedKey = null;
    // Device tracks seq persistently per agent (anti-replay), so the
    // counter must survive client restarts: stored in keys.json.
    this.seqOut = Number.isInteger(this.keys.seqOut) ? this.keys.seqOut : 0;
    this.lastSeqIn = 0;
    this.pending = new Map(); // id -> {resolve, reject, timer}
    this.bufferedMsgs = []; // msg frames that arrived before auth finished
    this.sentAt = []; // timestamps frame terkirim (pacing rate-limit relay)
  }

  // Connect + authenticate. If this agent is not approved yet, the phone
  // shows a pairing popup; connect() waits for the decision (pairTimeoutMs).
  async connect() {
    if (this.ws) throw new Error("Sudah connect (atau sedang connect).");
    const url = relayWsUrl(this.relayUrl, this.deviceId);
    saveConfig(this.keyDir, {
      relayUrl: this.relayUrl,
      deviceId: this.deviceId,
      name: this.name,
      savedAt: new Date().toISOString(),
    });

    const ws = new WebSocket(url);
    this.ws = ws;

    await new Promise((resolve, reject) => {
      let settled = false;
      let pairTimer = null;
      const fail = (err) => {
        if (settled) return;
        settled = true;
        clearTimeout(pairTimer);
        try {
          ws.close();
        } catch {
          /* ignore */
        }
        if (this.ws === ws) this.ws = null;
        reject(err);
      };
      const succeed = () => {
        if (settled) return;
        settled = true;
        clearTimeout(pairTimer);
        resolve();
      };

      ws.addEventListener("error", () => {
        // Jangan gagal hanya karena event error: di beberapa jaringan/proxy
        // event ini muncul sesaat padahal socket tetap terbuka dan pairing
        // berlanjut di device. Kegagalan nyata selalu diikuti event close,
        // yang ditangani di bawah.
        if (!settled) this.onLog("Peringatan: event error WebSocket (menunggu close/challenge)…");
      });
      ws.addEventListener("close", (ev) => {
        this.handleSocketClose(ev.code, ev.reason);
        if (!settled) {
          fail(new Error(`Koneksi relay tertutup sebelum auth selesai (code ${ev.code}${ev.reason ? `: ${ev.reason}` : ""}).`));
        }
      });
      ws.addEventListener("message", (ev) => {
        let msg;
        try {
          msg = JSON.parse(ev.data);
        } catch {
          return;
        }
        if (settled) {
          this.handleFrame(msg);
          return;
        }
        switch (msg.t) {
          case "challenge": {
            const sig = signString(
              this.keys.sign.privateKey,
              `auth|agent|${this.deviceId}|${this.agentId}|${msg.nonce}`,
            );
            ws.send(
              JSON.stringify({
                t: "auth",
                role: "agent",
                deviceId: this.deviceId,
                agentId: this.agentId,
                signPub: this.keys.sign.publicKey,
                encPub: this.keys.enc.publicKey,
                name: this.name,
                sig,
              }),
            );
            break;
          }
          case "pair_pending": {
            this.onLog(
              `Menunggu persetujuan pairing di HP (agent "${this.name}", id ${this.agentId}, ` +
                `sidik jari agent ${this.pairingFingerprint})… ` +
                `setujui popup di app MuseHub dalam ${Math.round(this.pairTimeoutMs / 1000)} detik ` +
                `hanya bila sidik jari di popup HP sama persis.`,
            );
            pairTimer = setTimeout(() => {
              fail(
                new Error(
                  `Pairing timeout (${Math.round(this.pairTimeoutMs / 1000)}s): popup izin di HP belum disetujui. ` +
                    "Buka app MuseHub di HP lalu coba lagi.",
                ),
              );
            }, this.pairTimeoutMs);
            break;
          }
          case "pair_result": {
            if (!msg.approved) {
              fail(new Error("Pairing ditolak di HP."));
              break;
            }
            try {
              this.finishAuth(msg.deviceSignPub, msg.deviceEncPub, true, "pairing");
            } catch (err) {
              fail(err);
              break;
            }
            succeed();
            break;
          }
          case "auth_ok": {
            try {
              this.finishAuth(msg.deviceSignPub, msg.deviceEncPub, msg.deviceOnline !== false, "auth_ok");
            } catch (err) {
              fail(err);
              break;
            }
            succeed();
            break;
          }
          case "msg": {
            // Should not normally arrive before auth_ok, but buffer just in case.
            this.bufferedMsgs.push(msg);
            break;
          }
          case "error": {
            fail(new Error(describeRelayError(msg.error)));
            break;
          }
          default:
            break;
        }
      });
    });

    // Drain anything buffered during auth.
    const buffered = this.bufferedMsgs;
    this.bufferedMsgs = [];
    for (const msg of buffered) this.handleFrame(msg);
    return this;
  }

  // Selesaikan auth dengan kunci device dari relay, dengan pinning:
  // kunci pertama yang diterima (pairing baru, atau koneksi pertama
  // pairing lama yang belum punya pin) disimpan per deviceId di
  // keys.json; koneksi berikutnya wajib kunci yang persis sama, kalau
  // tidak ditolak sebelum kunci sesi diturunkan — relay tidak bisa
  // menyubstitusi kunci device untuk MITM. source: "pairing"|"auth_ok".
  finishAuth(deviceSignPub, deviceEncPub, deviceOnline, source = "auth_ok") {
    if (!deviceSignPub || !deviceEncPub) {
      throw new Error("Relay tidak mengirim kunci device (deviceSignPub/deviceEncPub kosong).");
    }
    // Validasi + kanonikalisasi encoding dulu: varian padding base64url
    // dari kunci yang sama tidak boleh dianggap kunci berbeda, dan kunci
    // rusak tidak boleh ter-pin.
    publicKeyObject(deviceSignPub);
    publicKeyObject(deviceEncPub);
    const signPub = b64url(unb64url(deviceSignPub));
    const encPub = b64url(unb64url(deviceEncPub));
    const deviceFp = pairingFingerprint(signPub, encPub);
    const pin = this.keys.devicePins?.[this.deviceId] || null;
    const pinStatus = checkDevicePin(pin, signPub, encPub);
    if (pinStatus === "mismatch") {
      const pinnedFp = pairingFingerprint(pin.signPub, pin.encPub);
      throw new Error(
        `Kunci device tidak cocok dengan pin tersimpan (device_key_pin_mismatch): ` +
          `ter-pin ${pinnedFp}, relay mengirim ${deviceFp}. Koneksi ditolak — ` +
          `relay mungkin menyubstitusi kunci device. Bila kunci HP memang ` +
          `berganti (reinstall/reset), hapus devicePins["${this.deviceId}"] dari ` +
          `${path.join(this.keyDir, "keys.json")} lalu pairing ulang; ` +
          `jangan hapus bila kamu tidak mengganti kunci HP.`,
      );
    }
    if (pinStatus === "pin") {
      if (!this.keys.devicePins || typeof this.keys.devicePins !== "object") {
        this.keys.devicePins = {};
      }
      this.keys.devicePins[this.deviceId] = {
        signPub,
        encPub,
        fingerprint: deviceFp,
        pinnedAt: new Date().toISOString(),
        source,
      };
      if (this.keysFromDisk) {
        try {
          const file = path.join(this.keyDir, "keys.json");
          fs.mkdirSync(this.keyDir, { recursive: true, mode: 0o700 });
          fs.writeFileSync(file, JSON.stringify(this.keys, null, 2) + "\n", { mode: 0o600 });
          fs.chmodSync(file, 0o600);
        } catch (err) {
          // Pin gagal disimpan = perlindungan hilang diam-diam; gagalkan
          // koneksi supaya user tahu, bukan jalan tanpa pin.
          delete this.keys.devicePins[this.deviceId];
          throw new Error(`Gagal menyimpan pin kunci device ke keys.json: ${err.message}`);
        }
      }
      this.onLog(
        source === "pairing"
          ? `Kunci device di-pin dari pairing (sidik jari device ${deviceFp}). ` +
              `Cocokkan dengan sidik jari device di pengaturan Kendali Browser di HP.`
          : `Pairing lama belum punya pin: kunci device di-pin sekarang (TOFU, ` +
              `sidik jari device ${deviceFp}). Cocokkan dengan sidik jari device ` +
              `di pengaturan Kendali Browser di HP; koneksi berikutnya ditolak ` +
              `bila kuncinya berubah.`,
      );
    }
    this.deviceSignPub = signPub;
    this.deviceEncPub = encPub;
    this.deviceFingerprint = deviceFp;
    this.deviceOnline = deviceOnline;
    this.sharedKey = deriveSharedKey(
      this.keys.enc.privateKey,
      encPub,
      this.deviceId,
      this.agentId,
    );
    this.connected = true;
    this.lastSeqIn = 0;
  }

  handleSocketClose(code, reason) {
    const wasConnected = this.connected;
    this.connected = false;
    this.ws = null;
    for (const [, p] of this.pending) {
      clearTimeout(p.timer);
      p.reject(new Error(`Koneksi relay tertutup (code ${code}${reason ? `: ${reason}` : ""}).`));
    }
    this.pending.clear();
    if (wasConnected) this.emit("close", { code, reason });
  }

  handleFrame(msg) {
    switch (msg.t) {
      case "msg":
        this.handleEncrypted(msg);
        break;
      case "device_status": {
        const wasOnline = this.deviceOnline;
        this.deviceOnline = !!msg.online;
        if (msg.online && wasOnline === false) {
          // Device restarted/reconnected: its seq counter may restart at 1.
          this.lastSeqIn = 0;
        }
        this.emit("device_status", { online: this.deviceOnline });
        break;
      }
      case "error": {
        // Routing errors carry no command id (payload is encrypted), so fail
        // the oldest pending command: it is the one that was not delivered.
        if (msg.error === "device_offline" || msg.error === "rate_limited" || msg.error === "not_approved") {
          const first = this.pending.entries().next();
          if (!first.done) {
            const [id, p] = first.value;
            this.pending.delete(id);
            clearTimeout(p.timer);
            p.reject(new Error(describeRelayError(msg.error)));
          }
        } else {
          this.onLog(`Relay error: ${msg.error}`);
        }
        break;
      }
      default:
        break;
    }
  }

  handleEncrypted(msg) {
    if (!this.sharedKey) return;
    // Relay menandai frame device dengan from="device", tetapi AAD yang
    // dipakai Android adalah deviceId-nya sendiri.
    if (msg.from !== "device") return;
    let plain;
    try {
      plain = decryptMessage(this.sharedKey, msg.iv, msg.ct, {
        deviceId: this.deviceId,
        agentId: this.agentId,
        from: this.deviceId,
      });
    } catch {
      this.onLog("Frame dari device gagal didekripsi (diabaikan).");
      return;
    }
    const seqErr = checkSeqTs(this.lastSeqIn, plain);
    if (seqErr) {
      this.onLog(`Frame dari device ditolak: ${seqErr} (diabaikan).`);
      return;
    }
    this.lastSeqIn = plain.seq;

    if (plain.kind === "result" && plain.id && this.pending.has(plain.id)) {
      const p = this.pending.get(plain.id);
      this.pending.delete(plain.id);
      clearTimeout(p.timer);
      if (plain.ok) {
        p.resolve(plain);
      } else {
        const err = new Error(describeDeviceError(plain.error));
        // Machine-readable prefix, e.g. "paused_by_user" / "no_work_account",
        // so callers can branch without parsing the human message.
        err.code = deviceErrorCode(plain.error);
        err.result = plain;
        p.reject(err);
      }
    } else if (plain.kind === "event") {
      this.emit("event", plain);
    }
    // Results with unknown ids (e.g. after timeout) are dropped.
  }

  // Send a browser command to the device. Resolves with the full result
  // plaintext {seq, ts, kind:"result", id, ok:true, data}. Rejects with an
  // Error (err.result holds the plaintext, err.code the device error code
  // such as "paused_by_user" / "no_work_account") when the device reports
  // ok:false, on timeout, or when not connected / device offline.
  // Background mode: call switch_account {accountId} first to pick this
  // agent's work slot (does not move the user's screen); browser commands
  // then target that slot. Call release when done to drop the lock, the
  // work slot, and the activity pill on the phone.
  async command(cmd, args = {}, options = {}) {
    if (!COMMANDS.includes(cmd)) {
      throw new Error(`Perintah tidak didukung: ${cmd}. Yang didukung: ${COMMANDS.join(", ")}`);
    }
    if (args === null || typeof args !== "object" || Array.isArray(args)) {
      throw new Error("args harus berupa object JSON.");
    }
    if (!this.connected || !this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw new Error("Belum connect. Panggil connect() dulu.");
    }
    if (this.deviceOnline === false) {
      throw new Error("Device offline. Buka app MuseHub di HP (dan pastikan HP online), lalu coba lagi.");
    }

    // Pacing: relay membatasi 120 pesan/menit per koneksi. Upload chunk
    // beruntun harus menunggu jendela berikutnya, bukan kena rate_limited.
    for (;;) {
      const now = Date.now();
      this.sentAt = this.sentAt.filter((t) => now - t < 60_000);
      if (this.sentAt.length < MAX_FRAMES_PER_MINUTE) break;
      const waitMs = 60_000 - (now - this.sentAt[0]) + 50;
      this.onLog(`Menunggu ${Math.ceil(waitMs / 1000)}s (pacing rate-limit relay)…`);
      await new Promise((r) => setTimeout(r, waitMs));
    }
    this.sentAt.push(Date.now());

    const id = crypto.randomBytes(8).toString("hex");
    this.seqOut += 1;
    this.keys.seqOut = this.seqOut;
    try {
      const file = path.join(this.keyDir, "keys.json");
      fs.writeFileSync(file, JSON.stringify(this.keys, null, 2) + "\n", { mode: 0o600 });
      fs.chmodSync(file, 0o600);
    } catch { /* best effort: seq tetap naik selama proses ini hidup */ }
    const plain = {
      seq: this.seqOut,
      ts: Date.now(),
      kind: "command",
      id,
      cmd,
      args,
    };
    const { iv, ct } = encryptMessage(this.sharedKey, plain, {
      deviceId: this.deviceId,
      agentId: this.agentId,
      from: this.agentId,
    });

    // Klik/type bisa menunggu approval pembayaran di HP (maks 120 dtk);
    // navigate/download/switch bisa menunggu dialog izin Shopee atau
    // penetapan slot pertama kali (juga maks 120 dtk).
    const timeoutMs =
      options.timeoutMs ??
      (["click", "type", "semantic_act", "bulk_act", "navigate", "download_file",
        "switch_account", "specialist_start", "specialist_step",
        "specialist_plan", "specialist_resume"].includes(cmd)
        ? Math.max(this.commandTimeoutMs, 180_000)
        : this.commandTimeoutMs);
    const result = new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Timeout ${Math.round(timeoutMs / 1000)}s menunggu hasil perintah "${cmd}" dari HP.`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
    });

    this.ws.send(JSON.stringify({ t: "msg", to: "device", iv, ct }));
    return result;
  }

  // --- Pin jendela kerja --------------------------------------------------
  // Jendela browser kerja ditutup otomatis setelah 20 menit nganggur
  // (tanpa aktivitas agent/user) dan ikon globe-nya hilang. Bila halaman
  // sengaja ditinggal untuk dilanjutkan, pin dulu sebelum release;
  // lepas pin saat pekerjaan benar-benar selesai (timer 20 menit mulai
  // dari unpin). Pin hanya untuk slot kerja agent ini sendiri.
  async pinWork() {
    return (await this.command("pin_work")).data;
  }

  async unpinWork() {
    return (await this.command("unpin_work")).data;
  }

  // --- Aksi semantik -----------------------------------------------------
  // Snapshot ringkas elemen interaktif: [{ref, role, name, nameSource,
  // context, enabled, checked, selected, ...}], jauh lebih hemat token
  // daripada DOM mentah. ref berlaku selama halaman yang sama hidup.
  async semanticSnapshot(options = {}) {
    return (await this.command("semantic_snapshot", options)).data;
  }

  // Cari kandidat berdasarkan peran + nama (pencocokan longgar + sinonim
  // ID/EN). Mengembalikan kandidat terurut skor; tidak mengklik apa pun.
  async semanticFind(name, options = {}) {
    return (await this.command("semantic_find", { name, ...options })).data;
  }

  // Aksi semantik: {action:"click"|"fill"|"select"|"check"|"uncheck",
  // role, name, context?, ref?, selector?, x?, y?, value?, submit?}.
  // Ambigu/tidak ditemukan -> error berisi daftar kandidat, tanpa asal klik.
  // Checkout/pembayaran tetap memicu dialog approval di HP.
  async semanticAct(args) {
    const finalArgs = { ...args };
    if (finalArgs.waitMs !== undefined) {
      finalArgs.waitMs = normalizeWaitMs(finalArgs.waitMs);
    }
    return (await this.command("semantic_act", finalArgs)).data;
  }

  // Aksi menyebut nomor snapshot: actByNumber(12, "click") atau
  // actByNumber("3.12", "fill", { value: "..." }).
  async actByNumber(ref, action = "click", options = {}) {
    if (!parseSemanticRef(ref)) {
      throw new Error(`Ref tidak valid: ${ref}. Pakai nomor (12) atau "<snapshotId>.<n>" (3.12).`);
    }
    return this.semanticAct({ action, ref: String(ref), ...options });
  }

  async clickByRole(role, name, options = {}) {
    return this.semanticAct({ action: "click", role, name, ...options });
  }

  async fillByRole(role, name, value, options = {}) {
    return this.semanticAct({ action: "fill", role, name, value, ...options });
  }

  async selectByRole(name, value, options = {}) {
    return this.semanticAct({ action: "select", role: "combobox", name, value, ...options });
  }

  async checkByRole(name, options = {}) {
    return this.semanticAct({ action: "check", role: "checkbox", name, ...options });
  }

  // Aksi massal generik: ulangi aksi yang sama ke banyak elemen
  // sejenis dalam satu perintah (centang/hapus/klik berulang).
  // {action:"check"|"uncheck"|"click", role?, name?, context?,
  //  maxItems? (1..200, bawaan 50), confirmName?, minDelayMs?,
  //  maxDelayMs?}. Hasil angka jujur {attempted, succeeded, failed,
  //  remaining, stoppedReason}; guard pembayaran tetap per elemen.
  // Contoh kosongkan keranjang: bulkAct({action:"check",
  // role:"checkbox", maxItems:50}) lalu bulkAct({action:"click",
  // name:"Hapus", confirmName:"Ya"}) sampai remaining 0.
  async bulkAct(args) {
    const finalArgs = { ...args };
    if (finalArgs.maxItems !== undefined) {
      finalArgs.maxItems = Math.max(1, Math.min(200,
        Math.round(Number(finalArgs.maxItems)) || 50));
    }
    return (await this.command("bulk_act", finalArgs)).data;
  }


  // --- Agen kecil browser 1.4 -----------------------------------------
  // Agen kecil agent induk ini di slot penetapannya sendiri. Induk
  // (pemanggil) memberi tugas + aturan dan menerima laporan. Jalur
  // cepat: rencana multi-langkah bersyarat dieksekusi agen kecil
  // lokal (specialistPlan/runChildPlan), induk hanya dipanggil saat
  // eskalasi. Jalur langkah satu-satu (runSpecialist) tetap ada
  // untuk keadaan tak terduga. App menegakkan kendali user (pill
  // pause, ACL slot, izin Shopee, approval pembayaran), log,
  // isolasi antar induk, dan release otomatis selesai; batasan
  // tugas sepenuhnya dari induk.
  async specialistStart(task) {
    return (await this.command(
      "specialist_start", validateSpecialistTask(task))).data;
  }

  // Kirim rencana multi-langkah ke agen kecil tugas yang berjalan.
  // Kembali secepatnya (planState:"executing"); tunggu eskalasi/
  // selesai dengan specialistWait.
  async specialistPlan(taskId, plan) {
    return (await this.command("specialist_plan", {
      taskId, plan: validateSpecialistPlan(plan),
    })).data;
  }

  // Tunggu satu round-trip sampai rencana lokal eskalasi/selesai/
  // pause/tugas berakhir, atau waitMs pilihan induk habis. Hasil
  // memuat snapshot terakhir + escalation + evidence + planStats.
  async specialistWait(taskId, waitMs = 180_000) {
    const args = { waitMs };
    if (taskId) args.taskId = taskId;
    return (await this.command("specialist_wait", args, {
      timeoutMs: waitMs + 30_000,
    })).data;
  }

  async specialistStep(taskId, action) {
    return (await this.command("specialist_step", {
      taskId, action: validateSpecialistAction(action),
    })).data;
  }

  async specialistStatus(taskId, options = {}) {
    const args = {};
    if (taskId) args.taskId = taskId;
    if (options.snapshot !== undefined) args.snapshot = options.snapshot;
    return (await this.command("specialist_status", args)).data;
  }

  async specialistReport(taskId) {
    return (await this.command(
      "specialist_report", taskId ? { taskId } : {})).data;
  }

  async specialistResume(taskId) {
    return (await this.command(
      "specialist_resume", taskId ? { taskId } : {})).data;
  }

  async specialistStop(taskId, reason) {
    const args = {};
    if (taskId) args.taskId = taskId;
    if (reason) args.reason = reason;
    return (await this.command("specialist_stop", args)).data;
  }

  // Lingkaran induk -> agen kecilnya: decide(state) (otak induk)
  // mengembalikan satu
  // aksi {type,...} dari snapshot terakhir; app yang mengeksekusi
  // persis keputusan induk itu. Berhenti saat status bukan
  // "running" (done/failed/paused/stopped) dan
  // mengembalikan laporan akhir. Contoh:
  //   const report = await agent.runSpecialist(
  //     { goal: "masukkan ke keranjang dari toko haven.store: " +
  //             "breadboard 830, jumper dupont. Jangan checkout.",
  //       constraints: ["toko haven.store", "jangan checkout"],
  //       startUrl: "https://haven.store" },
  //     async (state) => decideNextAction(state.snapshot));
  async runSpecialist(task, decide) {
    if (typeof decide !== "function") {
      throw new Error("runSpecialist butuh fungsi decide(state) -> aksi");
    }
    // Mode lama eksplisit: induk memutuskan tiap langkah.
    let state = await this.specialistStart({ ...task, mode: "parent" });
    while (state.status === "running") {
      const action = await decide(state);
      state = await this.specialistStep(state.taskId, action);
    }
    return state;
  }

  // Nama konsep agen kecil untuk lingkaran yang sama.
  async runChildTask(task, decide) {
    return this.runSpecialist(task, decide);
  }

  // Jalur cepat rencana lokal: induk menyusun rencana sekali, agen
  // kecil mengeksekusinya lokal dari DOM slotnya. Induk hanya
  // dipanggil lewat onEscalate(state) saat keadaan di luar rencana,
  // error, pause, atau rencana selesai tanpa onComplete; balasannya
  // {plan} rencana lanjutan, {action} satu aksi specialist_step,
  // atau {action:{type:"done"|"fail",...}}. Tanpa onEscalate,
  // state eskalasi/selesai dikembalikan apa adanya. Contoh keranjang:
  //   const report = await agent.runChildPlan(
  //     { goal: "masukkan ke keranjang haven.store, jangan checkout",
  //       constraints: ["jangan checkout"],
  //       startUrl: "https://haven.store" },
  //     { steps: [
  //         { forEach: { items: ["breadboard 830", "jumper dupont"] },
  //           do: [
  //             { do: { type: "navigate",
  //                     url: "https://haven.store/search?q={{item}}" } },
  //             { waitFor: { element: { role: "button",
  //                                     name: "Add to cart" } },
  //               timeoutMs: 20000 },
  //             { do: { type: "semantic_act", action: "click",
  //                     role: "button", name: "Add to cart",
  //                     context: "{{item}}" } } ] },
  //         { do: { type: "navigate", url: "https://haven.store/cart" } },
  //         { collect: { key: "total", from: "text",
  //                      pattern: "Total[^0-9]*([0-9.,]+)" } } ],
  //       onComplete: "done", summary: "keranjang terisi" },
  //     async (state) => decideEscalation(state));
  async runChildPlan(task, plan, onEscalate, options = {}) {
    const waitMs = options.waitMs ?? 180_000;
    let state;
    if (task?.taskId) {
      state = await this.specialistPlan(task.taskId, plan);
    } else {
      state = await this.specialistStart({ ...task, plan });
    }
    while (state.status === "running") {
      state = await this.specialistWait(state.taskId, waitMs);
      if (state.status !== "running") break;
      if (state.planState === "executing") continue; // waitMs habis
      // Eskalasi / rencana selesai: keputusan induk.
      if (typeof onEscalate !== "function") return state;
      const decision = await onEscalate(state);
      if (!decision) return state;
      if (decision.plan) {
        state = await this.specialistPlan(state.taskId, decision.plan);
      } else if (decision.action) {
        state = await this.specialistStep(state.taskId, decision.action);
        if (state.status === "running" && decision.planAfter) {
          state = await this.specialistPlan(state.taskId, decision.planAfter);
        } else if (state.status === "running" &&
            state.planState !== "executing") {
          // Satu aksi selesai tanpa rencana lanjutan: induk
          // memutuskan lagi dari snapshot hasil aksi itu.
          continue;
        }
      } else {
        return state;
      }
    }
    return state;
  }

  // Mode mandiri: satu tugas masuk, agen kecil kerja sendiri dengan
  // otak Muse slotnya di HP, satu laporan keluar. Induk hanya
  // menunggu specialist_wait; tidak ada specialist_step dari induk.
  // Cara pakai yang benar (mis. keranjang Shopee): goal+constraints
  // ringkas dan eksplisit ("jangan checkout"), startUrl langsung ke
  // halaman tujuan agar langkah hemat, snapshotLimit kecil di
  // halaman berat (40-60; bawaan app 60 untuk mode ini),
  // maxSteps sebagai pengaman induk, decisionTimeoutMs per
  // keputusan (bukan total tugas). Contoh:
  //   await agent.runAutonomousChild({
  //     goal: "bersihkan keranjang Shopee: hapus semua item",
  //     constraints: ["jangan checkout", "jangan bayar"],
  //     stopConditions: ["keranjang kosong"],
  //     startUrl: "https://shopee.co.id/cart",
  //     snapshotLimit: 50, maxSteps: 60,
  //     decisionTimeoutMs: 120_000 });
  async runAutonomousChild(task, options = {}) {
    const waitMs = options.waitMs ?? 180_000;
    let state = await this.specialistStart({ ...task, mode: "autonomous" });
    while (state.status === "running") {
      state = await this.specialistWait(state.taskId, waitMs);
    }
    return state;
  }

  // --- Jembatan file -----------------------------------------------------
  // Download: unduh URL ke folder Downloads HP (cookies/UA slot kerja).
  // Hasil awal {downloadId, fileName, status:"pending", ...}; cek lanjut
  // dengan downloadStatus(id) / downloads() sampai status "successful".
  async downloadFile(url, { fileName, mime } = {}) {
    const args = { url };
    if (fileName) args.fileName = fileName;
    if (mime) args.mime = mime;
    return (await this.command("download_file", args)).data;
  }

  async downloadStatus(downloadId) {
    return (await this.command("download_status", { downloadId })).data;
  }

  async downloads() {
    return (await this.command("downloads")).data.downloads;
  }

  // Upload file lokal ke halaman browser kerja slot ini.
  //   mode "chooser" (default): file di-arm di HP; setelah ini klik tombol
  //     upload/label/input file halaman ("click"/"semantic_act") dan file
  //     langsung terpasang otomatis tanpa picker manual. Dengan selector,
  //     klik pemicunya dilakukan sekalian saat commit.
  //   mode "input": pasang langsung ke input[type=file] (selector, atau
  //     satu-satunya input file di halaman; maks 25 MB).
  // Mengembalikan data upload_commit {uploadId, state, fileName, size, ...}.
  async uploadFile(filePath, { mode, selector, fileName, mime, onProgress } = {}) {
    const bytes = fs.readFileSync(filePath);
    return this.uploadBytes(bytes, {
      mode,
      selector,
      fileName: fileName || path.basename(filePath),
      mime,
      onProgress,
    });
  }

  async uploadBytes(bytes, { mode, selector, fileName, mime, onProgress } = {}) {
    const buf = Buffer.from(bytes);
    const name = sanitizeUploadName(fileName || "upload");
    const plan = planUploadChunks(buf.length); // melempar bila > 50 MB
    const sha256 = crypto.createHash("sha256").update(buf).digest("hex");
    const begin = (
      await this.command("upload_begin", {
        fileName: name,
        mime: mime || guessMime(name),
        size: buf.length,
        sha256,
      })
    ).data;
    const uploadId = begin.uploadId;
    try {
      for (const chunk of plan) {
        const data = buf
          .subarray(chunk.offset, chunk.offset + chunk.length)
          .toString("base64");
        const res = await this.command(
          "upload_chunk",
          { uploadId, index: chunk.index, data },
          { timeoutMs: 60_000 },
        );
        onProgress?.(res.data.receivedBytes, buf.length);
      }
      const commitArgs = { uploadId };
      if (mode) commitArgs.mode = mode;
      if (selector) commitArgs.selector = selector;
      return (
        await this.command("upload_commit", commitArgs, { timeoutMs: 150_000 })
      ).data;
    } catch (err) {
      // Bersihkan sesi setengah jadi di HP (best effort).
      try {
        await this.command("upload_cancel", { uploadId });
      } catch {
        /* abaikan */
      }
      throw err;
    }
  }

  async uploadStatus(uploadId) {
    return (await this.command("upload_status", { uploadId })).data;
  }

  close() {
    if (this.ws) {
      try {
        this.ws.close(1000, "done");
      } catch {
        /* ignore */
      }
      this.ws = null;
    }
    this.connected = false;
    for (const [, p] of this.pending) {
      clearTimeout(p.timer);
      p.reject(new Error("Agent ditutup."));
    }
    this.pending.clear();
  }
}

// Device errors arrive as "code: detail" (or a bare code). Extract the code.
export function deviceErrorCode(error) {
  if (typeof error !== "string") return null;
  const m = error.match(/^([a-z][a-z0-9_]*)(?::|\s|$)/);
  return m ? m[1] : null;
}

// Turn a device error string into a clear message for CLI/library users.
// The original device text is always preserved; known background-mode codes
// get an extra explanation of what to do next.
export function describeDeviceError(error) {
  if (!error) return "Perintah gagal di device.";
  switch (deviceErrorCode(error)) {
    case "paused_by_user":
      return (
        `${error} — user sedang melihat slot agent ini di HP, jadi agent di-pause. ` +
        "Berhenti mengirim perintah browser/switch_account (jangan retry berulang); " +
        'tunggu user menekan tombol balikin ("Balikin ke <nama>") di pill MuseHub, ' +
        "atau cek berkala lewat status (paused:false = sudah dilepas). " +
        "status/list_accounts/release tetap boleh selama pause."
      );
    case "approval_denied":
      return (
        `${error} — checkout/pembayaran butuh persetujuan user di HP dan ` +
        "tidak diberikan (ditolak/timeout 120 dtk). Aksi tidak dieksekusi; " +
        "jangan retry tanpa user siap menyetujui dialog di HP."
      );
    case "no_work_account":
      return (
        `${error} — agent belum memilih slot kerja background. ` +
        'Panggil switch_account {"accountId":N} dulu (lihat list_accounts), ' +
        "atau sertakan accountId eksplisit pada perintah browser."
      );
    case "ambiguous":
      return `${error} — beberapa kandidat sama kuat; persempit dengan role/context atau pakai ref dari semantic_snapshot. Tidak ada yang diklik.`;
    case "stale_ref":
      return `${error} — ambil semantic_snapshot baru lalu pakai nomor/ref terbarunya.`;
    case "timeout_wait":
      return `${error} — elemen belum siap; naikkan waitMs bila halaman memang lambat.`;
    case "not_found":
      return `${error} — coba semantic_snapshot untuk melihat elemen yang ada, atau longgarkan nama/role.`;
    default:
      return error;
  }
}

function describeRelayError(error) {
  switch (error) {
    case "device_offline":
      return "Device offline: app MuseHub di HP tidak terhubung ke relay. Buka app-nya lalu coba lagi.";
    case "device_key_mismatch":
      return "Kunci device tidak cocok dengan yang terdaftar di relay (device_key_mismatch).";
    case "agent_id_mismatch":
      return "agentId tidak cocok dengan fingerprint kunci (agent_id_mismatch).";
    case "agent_key_mismatch":
      return "Kunci agent tidak cocok dengan keputusan pairing device (agent_key_mismatch). Connect ulang untuk pairing lagi.";
    case "replayed_decision":
      return "Keputusan pairing/pencabutan basi atau sudah dipakai (replayed_decision). Connect ulang untuk pairing lagi.";
    case "bad_signature":
      return "Signature ditolak relay (bad_signature).";
    case "not_approved":
      return "Agent belum / tidak lagi disetujui device (mungkin dicabut atau pairing kedaluwarsa). Connect ulang untuk pairing lagi.";
    case "revoked":
      return "Akses agent dicabut dari HP (revoked).";
    case "rate_limited":
      return "Terlalu banyak pesan (rate_limited, maks 120/menit). Tunggu sebentar.";
    case "frame_too_large":
      return "Frame melebihi batas 2MB (frame_too_large).";
    default:
      return `Relay error: ${error}`;
  }
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------

const USAGE = `Pemakaian:
  node musehub-agent.mjs <cmd> [jsonArgs] [flags]

Perintah: ${COMMANDS.join(", ")}

Flags:
  --relay URL        URL relay, mis. https://musehub-relay.<akun>.workers.dev
                     (atau env MUSEHUB_RELAY_URL; tersimpan untuk run berikutnya)
  --device ID        deviceId dari app MuseHub di HP
                     (atau env MUSEHUB_DEVICE_ID; tersimpan untuk run berikutnya)
  --name NAME        nama agent yang tampil di popup pairing HP
                     (atau env MUSEHUB_AGENT_NAME)
  --out FILE         untuk screenshot: simpan gambar ke FILE
  --file PATH        untuk upload: file lokal yang dikirim ke halaman
  --selector CSS     untuk upload mode input: selector input[type=file]
  --mode MODE        untuk upload: chooser (default) atau input
  --filename NAME    untuk download: nama file tujuan di Downloads HP
  --timeout SEC      timeout hasil perintah (default 30)
  --pair-timeout SEC timeout menunggu persetujuan pairing di HP (default 120)

Contoh (alur background: agent kerja di slotnya sendiri, layar user tidak pindah):
  node musehub-agent.mjs status
  node musehub-agent.mjs list_accounts
  node musehub-agent.mjs switch_account '{"accountId":2}'   # pilih slot kerja background
  node musehub-agent.mjs navigate '{"url":"https://example.com"}'
  node musehub-agent.mjs read_text
  node musehub-agent.mjs screenshot --out /tmp/shot.png
  node musehub-agent.mjs semantic_snapshot                 # elemen interaktif ringkas (ref/role/name)
  node musehub-agent.mjs semantic_find '{"role":"button","name":"Simpan"}'
  node musehub-agent.mjs semantic_act '{"action":"click","role":"button","name":"Simpan"}'
  node musehub-agent.mjs semantic_act '{"action":"fill","role":"textbox","name":"Email","value":"a@b.id"}'
  node musehub-agent.mjs semantic_act '{"action":"select","name":"Kota","value":"Jakarta"}'
  node musehub-agent.mjs semantic_act '{"action":"check","name":"Setuju"}'
  node musehub-agent.mjs semantic_act '{"action":"click","ref":"1.3"}'   # nomor dari snapshot
  node musehub-agent.mjs semantic_act '{"action":"click","role":"button","name":"Simpan","waitMs":15000}'
  node musehub-agent.mjs bulk_act '{"action":"check","role":"checkbox","maxItems":50}'   # centang massal
  node musehub-agent.mjs bulk_act '{"action":"click","name":"Hapus","confirmName":"Ya","maxItems":20}'   # klik berulang+konfirmasi
  node musehub-agent.mjs download '{"url":"https://example.com/laporan.pdf"}'
  node musehub-agent.mjs downloads                          # status unduhan slot ini
  node musehub-agent.mjs upload --file /tmp/video.mp4       # arm file, lalu click tombol upload halaman
  node musehub-agent.mjs upload --file /tmp/foto.jpg --mode input --selector 'input[type=file]'
  node musehub-agent.mjs pin_work                           # tahan jendela kerja (tidak ditutup otomatis 20 mnt)
  node musehub-agent.mjs unpin_work                         # lepas pin (timer tutup otomatis mulai)
  node musehub-agent.mjs specialist_start '{"goal":"cari breadboard 830 di haven.store, masukkan keranjang. Jangan checkout.","constraints":["jangan checkout"],"startUrl":"https://haven.store"}'
  node musehub-agent.mjs specialist_plan '{"taskId":"spec-...","plan":{"steps":[{"forEach":{"items":["breadboard 830","jumper dupont"]},"do":[{"do":{"type":"navigate","url":"https://haven.store/search?q={{item}}"}},{"waitFor":{"element":{"role":"button","name":"Add to cart"}},"timeoutMs":20000},{"do":{"type":"semantic_act","action":"click","role":"button","name":"Add to cart","context":"{{item}}"}}]}],"onComplete":"done","summary":"keranjang terisi, jangan checkout"}}'   # rencana lokal multi-langkah, eskalasi hanya di luar rencana
  node musehub-agent.mjs specialist_wait '{"taskId":"spec-...","waitMs":180000}'   # tunggu eskalasi/selesai rencana lokal
  node musehub-agent.mjs specialist_step '{"taskId":"spec-...","action":{"type":"semantic_act","action":"click","role":"button","name":"Add to cart"}}'
  node musehub-agent.mjs specialist_status                  # status+langkah+snapshot agen kecil induk ini
  node musehub-agent.mjs specialist_stop '{"taskId":"spec-..."}'
  node musehub-agent.mjs release                            # selesai: lepas lock+slot+pill

Catatan background/pause:
  - Perintah browser tanpa accountId menarget slot kerja; belum dipilih ->
    error no_work_account. accountId eksplisit juga menetapkan slot kerja.
  - Saat agent aktif, pill melayang muncul di MuseHub. User tap pill (atau
    manual membuka slot agent) -> agent PAUSE: perintah browser/
    switch_account ditolak paused_by_user sampai user tap tombol balikin
    di pill. status/list_accounts/release/pin_work/unpin_work tetap boleh
    selama pause. Jendela kerja yang nganggur 20 menit ditutup otomatis
    kecuali ter-pin (pin_work) atau masih ada sesi/pause/tontonan/
    approval/upload/download berjalan.

Hasil JSON dicetak ke stdout; progres/pairing ke stderr.`;

function parseCli(argv) {
  const positional = [];
  const flags = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--help" || a === "-h") flags.help = true;
    else if (a.startsWith("--")) {
      const key = a.slice(2);
      const value = argv[i + 1];
      if (value === undefined || value.startsWith("--")) {
        throw new Error(`Flag --${key} butuh nilai.`);
      }
      flags[key] = value;
      i++;
    } else {
      positional.push(a);
    }
  }
  return { positional, flags };
}

// Pull a base64 image out of a screenshot result, tolerating the plausible
// field names. Preferred device format: data = {format:"png", base64:"..."}.
function extractScreenshot(data) {
  if (!data || typeof data !== "object") return null;
  const candidates = [
    ["base64", data.format],
    ["imageBase64", data.format],
    ["pngBase64", "png"],
    ["jpegBase64", "jpeg"],
    ["jpgBase64", "jpeg"],
  ];
  for (const [field, format] of candidates) {
    if (typeof data[field] === "string" && data[field].length > 0) {
      return { base64: data[field], format: format || "png" };
    }
  }
  for (const field of ["dataUrl", "image", "screenshot"]) {
    const v = data[field];
    if (typeof v === "string" && v.startsWith("data:")) {
      const m = v.match(/^data:image\/([a-z0-9.+-]+);base64,(.*)$/i);
      if (m) return { base64: m[2], format: m[1] === "jpg" ? "jpeg" : m[1] };
    }
  }
  return null;
}

async function cliMain(argv) {
  const { positional, flags } = parseCli(argv);
  if (flags.help || positional.length === 0) {
    console.error(USAGE);
    return flags.help ? 0 : 2;
  }
  const [cmd, jsonArgs] = positional;
  // Perintah semu CLI jembatan file: upload/download membungkus beberapa
  // perintah protokol (chunking dsb.) dalam satu panggilan.
  const isFileCli = cmd === "upload" || cmd === "download";
  if (!isFileCli && !COMMANDS.includes(cmd)) {
    console.error(`Perintah tidak didukung: ${cmd}\n\n${USAGE}`);
    return 2;
  }
  let args = {};
  if (jsonArgs !== undefined) {
    try {
      args = JSON.parse(jsonArgs);
    } catch {
      console.error(`jsonArgs bukan JSON valid: ${jsonArgs}`);
      return 2;
    }
  }

  const agent = new MuseHubAgent({
    relayUrl: flags.relay,
    deviceId: flags.device,
    name: flags.name,
    pairTimeoutMs: flags["pair-timeout"] ? Number(flags["pair-timeout"]) * 1000 : undefined,
    commandTimeoutMs: flags.timeout ? Number(flags.timeout) * 1000 : undefined,
    onLog: (m) => console.error(m),
  });
  agent.on("device_status", ({ online }) =>
    console.error(`Device ${online ? "online" : "offline"}.`),
  );

  try {
    await agent.connect();
    if (cmd === "upload") {
      if (!flags.file) {
        console.error("upload butuh --file PATH");
        return 2;
      }
      const data = await agent.uploadFile(flags.file, {
        mode: flags.mode,
        selector: flags.selector,
        onProgress: (got, total) =>
          console.error(`Upload ${got}/${total} byte…`),
      });
      console.log(JSON.stringify({ ok: true, data }, null, 2));
      if (data.state === "armed") {
        console.error(
          "File ter-arm di HP. Sekarang klik tombol upload di halaman " +
            "(perintah click) dalam 5 menit; file-chooser terisi otomatis.",
        );
      }
      return 0;
    }
    if (cmd === "download") {
      const url = args.url || jsonArgs;
      if (!url) {
        console.error('download butuh jsonArgs {"url":"https://..."}');
        return 2;
      }
      const data = await agent.downloadFile(url, { fileName: flags.filename });
      console.log(JSON.stringify({ ok: true, data }, null, 2));
      console.error(
        `Unduhan dimulai (downloadId ${data.downloadId}). Cek: ` +
          `node musehub-agent.mjs download_status '{"downloadId":${data.downloadId}}'`,
      );
      return 0;
    }
    const result = await agent.command(cmd, args);

    if (cmd === "screenshot" && flags.out) {
      const shot = extractScreenshot(result.data);
      if (!shot) {
        console.error("Hasil screenshot tidak berisi gambar base64; JSON mentah dicetak apa adanya.");
        console.log(JSON.stringify(result, null, 2));
        return 1;
      }
      const bytes = Buffer.from(shot.base64, "base64");
      fs.writeFileSync(flags.out, bytes);
      const { base64, imageBase64, pngBase64, jpegBase64, jpgBase64, dataUrl, ...restData } =
        result.data;
      console.log(
        JSON.stringify(
          { ...result, data: { ...restData, format: shot.format, savedTo: flags.out, bytes: bytes.length } },
          null,
          2,
        ),
      );
      return 0;
    }

    console.log(JSON.stringify(result, null, 2));
    return 0;
  } catch (err) {
    if (err.result) {
      console.log(JSON.stringify(err.result, null, 2));
    }
    console.error(`Error: ${err.message}`);
    return 1;
  } finally {
    agent.close();
  }
}

const isMain =
  process.argv[1] && fileURLToPath(import.meta.url) === path.resolve(process.argv[1]);
if (isMain) {
  cliMain(process.argv.slice(2)).then(
    (code) => process.exit(code),
    (err) => {
      console.error(`Error: ${err.message}`);
      process.exit(1);
    },
  );
}
