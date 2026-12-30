#!/usr/bin/env node
// Self-test for the MuseHub agent client crypto/protocol helpers.
//
// Simulates the device (phone) side in plain Node with an independent
// implementation (raw node:crypto, not the library helpers) so format
// mistakes — signature encoding, HKDF salt/info, AAD, tag placement —
// are caught. No relay needed.
//
//   node selftest.mjs

import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";

import {
  COMMANDS,
  MuseHubAgent,
  checkDevicePin,
  checkSeqTs,
  contextMatchesSemantic,
  decryptMessage,
  deriveSharedKey,
  describeDeviceError,
  deviceErrorCode,
  encryptMessage,
  fingerprint,
  MAX_UPLOAD_BYTES,
  UPLOAD_CHUNK_BYTES,
  guessMime,
  loadOrCreateKeys,
  planUploadChunks,
  relayWsUrl,
  normalizeSemanticName,
  normalizeWaitMs,
  pairDecisionMessage,
  pairingFingerprint,
  parseSemanticRef,
  rankSemanticCandidates,
  revokeMessage,
  sanitizeUploadName,
  scoreSemanticCandidate,
  semanticAmbiguity,
  semanticNameVariants,
  signString,
  verifyString,
  SPECIALIST_ACTIONS,
  childNameFor,
  assertOwnSpecialistTask,
  validateSpecialistTask,
  validateSpecialistAction,
  validateSpecialistPlan,
  validatePlanCondition,
  evaluatePlanCondition,
  parseBrainAction,
  rankSnapshotCandidates,
  validateBrainAction,
  brainActionSignature,
  planParseNumber,
} from "./musehub-agent.mjs";
// Relay diimpor langsung untuk menguji verifikasi sig2 + anti-replay
// nonce pada implementasi aslinya (Room dengan storage/socket mock).
import * as relay from "../relay/src/index.js";

let passed = 0;
function ok(name) {
  passed++;
  console.log(`  ok - ${name}`);
}

// --- independent device-side primitives (as the Android app would do) ------

function deviceKeypair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", {
    namedCurve: "P-256",
  });
  return {
    pub: publicKey.export({ type: "spki", format: "der" }).toString("base64url"),
    privObj: privateKey,
    pubObj: publicKey,
  };
}

function deviceSign(privObj, message) {
  return crypto
    .sign("sha256", Buffer.from(message, "utf8"), {
      key: privObj,
      dsaEncoding: "ieee-p1363",
    })
    .toString("base64url");
}

function deviceVerify(pubB64url, sigB64url, message) {
  return crypto.verify(
    "sha256",
    Buffer.from(message, "utf8"),
    {
      key: crypto.createPublicKey({
        key: Buffer.from(pubB64url, "base64url"),
        format: "der",
        type: "spki",
      }),
      dsaEncoding: "ieee-p1363",
    },
    Buffer.from(sigB64url, "base64url"),
  );
}

function deviceDeriveKey(deviceEncPrivObj, agentEncPubB64url, deviceId, agentId) {
  const shared = crypto.diffieHellman({
    privateKey: deviceEncPrivObj,
    publicKey: crypto.createPublicKey({
      key: Buffer.from(agentEncPubB64url, "base64url"),
      format: "der",
      type: "spki",
    }),
  });
  assert.equal(shared.length, 32, "ECDH shared secret harus 32 byte");
  return Buffer.from(
    crypto.hkdfSync(
      "sha256",
      shared,
      Buffer.from("musehub-remote-v1", "utf8"),
      Buffer.from(`${deviceId}|${agentId}`, "utf8"),
      32,
    ),
  );
}

function deviceDecrypt(key, ivB64url, ctB64url, deviceId, agentId, from) {
  const iv = Buffer.from(ivB64url, "base64url");
  const ct = Buffer.from(ctB64url, "base64url");
  const decipher = crypto.createDecipheriv("aes-256-gcm", key, iv);
  decipher.setAAD(Buffer.from(`musehub-remote-v1|${deviceId}|${agentId}|${from}`, "utf8"));
  decipher.setAuthTag(ct.subarray(ct.length - 16));
  const plain = Buffer.concat([
    decipher.update(ct.subarray(0, ct.length - 16)),
    decipher.final(),
  ]);
  return JSON.parse(plain.toString("utf8"));
}

function deviceEncrypt(key, obj, deviceId, agentId, from) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", key, iv);
  cipher.setAAD(Buffer.from(`musehub-remote-v1|${deviceId}|${agentId}|${from}`, "utf8"));
  const body = Buffer.concat([
    cipher.update(Buffer.from(JSON.stringify(obj), "utf8")),
    cipher.final(),
  ]);
  return {
    iv: iv.toString("base64url"),
    ct: Buffer.concat([body, cipher.getAuthTag()]).toString("base64url"),
  };
}

// --- test -------------------------------------------------------------------

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "musehub-agent-test-"));
try {
  const deviceId = crypto.randomBytes(16).toString("hex"); // 32 hex
  const deviceSignKeys = deviceKeypair();
  const deviceEncKeys = deviceKeypair();

  // Keys: auto-created, persisted, mode 0600, stable across loads.
  const keys = loadOrCreateKeys(tmp);
  const mode = fs.statSync(path.join(tmp, "keys.json")).mode & 0o777;
  assert.equal(mode, 0o600, `keys.json mode harus 0600, dapat ${mode.toString(8)}`);
  const keys2 = loadOrCreateKeys(tmp);
  assert.equal(keys2.agentId, keys.agentId);
  assert.equal(keys2.sign.publicKey, keys.sign.publicKey);
  ok("kunci agent dibuat otomatis, persisten, mode 0600");

  // agentId fingerprint, computed independently.
  const expectedId = crypto
    .createHash("sha256")
    .update(Buffer.from(keys.sign.publicKey, "base64url"))
    .digest("base64url")
    .slice(0, 16);
  assert.equal(keys.agentId, expectedId);
  assert.equal(fingerprint(keys.sign.publicKey), expectedId);
  assert.equal(keys.agentId.length, 16);
  ok("agentId = 16 char pertama base64url(sha256(signPub))");

  // Public keys are SPKI DER (91 bytes for P-256).
  assert.equal(Buffer.from(keys.sign.publicKey, "base64url").length, 91);
  assert.equal(Buffer.from(keys.enc.publicKey, "base64url").length, 91);
  ok("public key SPKI DER P-256 (91 byte)");

  // Agent auth signature verified by independent device code.
  const nonce = crypto.randomBytes(32).toString("base64url");
  const authMsg = `auth|agent|${deviceId}|${keys.agentId}|${nonce}`;
  const agentSig = signString(keys.sign.privateKey, authMsg);
  assert.equal(Buffer.from(agentSig, "base64url").length, 64, "sig raw r||s 64 byte");
  assert.equal(deviceVerify(keys.sign.publicKey, agentSig, authMsg), true);
  assert.equal(deviceVerify(keys.sign.publicKey, agentSig, authMsg + "x"), false);
  ok("signature auth agent (raw r||s) terverifikasi sisi device");

  // Device signatures (auth / pair_decision / revoke) verified by library.
  const devAuthSig = deviceSign(deviceSignKeys.privObj, `auth|device|${deviceId}||${nonce}`);
  assert.equal(
    verifyString(deviceSignKeys.pub, devAuthSig, `auth|device|${deviceId}||${nonce}`),
    true,
  );
  const pairSig = deviceSign(
    deviceSignKeys.privObj,
    `pair_decision|${deviceId}|${keys.agentId}|true|false`,
  );
  assert.equal(
    verifyString(deviceSignKeys.pub, pairSig, `pair_decision|${deviceId}|${keys.agentId}|true|false`),
    true,
  );
  assert.equal(
    verifyString(deviceSignKeys.pub, pairSig, `pair_decision|${deviceId}|${keys.agentId}|true|true`),
    false,
  );
  const revokeSig = deviceSign(deviceSignKeys.privObj, `revoke_agent|${deviceId}|${keys.agentId}`);
  assert.equal(
    verifyString(deviceSignKeys.pub, revokeSig, `revoke_agent|${deviceId}|${keys.agentId}`),
    true,
  );
  ok("signature device (auth/pair_decision/revoke) terverifikasi library");

  // --- Batch keamanan kripto/pairing -----------------------------------
  // Sidik jari pairing: derivasi independen (domain + bytes kunci, 8 byte
  // pertama hex berkelompok 4) harus sama dengan library; inilah nilai
  // yang ditampilkan popup HP (RemoteControl.agentFingerprint) dan agent
  // client saat menunggu persetujuan. Varian padding encoding tidak
  // mengubahnya; ganti salah satu kunci mengubahnya.
  const expectedPairFp = crypto
    .createHash("sha256")
    .update(Buffer.from("musehub-pairing-fingerprint-v1|", "utf8"))
    .update(Buffer.from(keys.sign.publicKey, "base64url"))
    .update(Buffer.from(keys.enc.publicKey, "base64url"))
    .digest()
    .subarray(0, 8)
    .toString("hex")
    .toUpperCase()
    .replace(/(.{4})(?=.)/g, "$1-");
  assert.match(expectedPairFp, /^[0-9A-F]{4}(-[0-9A-F]{4}){3}$/);
  assert.equal(pairingFingerprint(keys.sign.publicKey, keys.enc.publicKey), expectedPairFp);
  const padded = (s) => s + "=".repeat((4 - (s.length % 4)) % 4);
  assert.equal(
    pairingFingerprint(padded(keys.sign.publicKey), padded(keys.enc.publicKey)),
    expectedPairFp,
  );
  assert.notEqual(
    pairingFingerprint(keys.sign.publicKey, deviceEncKeys.pub),
    expectedPairFp,
  );
  ok("sidik jari pairing sama di agent & popup HP (derivasi bytes kanonis)");

  // Ikatan agentId<->kunci sign (dicek device di pair_request): agentId
  // hanya sah untuk kunci sign-nya sendiri, bukan kunci penyerang yang
  // mengaku memakai agentId agent yang sudah disetujui.
  const attackerSignKeys = deviceKeypair();
  const attackerEncKeys = deviceKeypair();
  assert.equal(fingerprint(keys.sign.publicKey), keys.agentId);
  assert.notEqual(fingerprint(attackerSignKeys.pub), keys.agentId);
  ok("agentId terikat ke kunci sign (kunci lain tidak bisa mengaku)");

  // Pesan sig2 pair_decision/revoke: builder agent == builder relay,
  // tanda tangan device terverifikasi, dan mengubah kunci agent/nonce
  // di dalamnya membuat verifikasi gagal (keputusan terikat kunci).
  const decisionNonce = crypto.randomBytes(16).toString("base64url");
  const decisionTs = Date.now();
  const pairMsgArgs = {
    deviceId, agentId: keys.agentId, approve: true, always: false,
    agentSignPub: keys.sign.publicKey, agentEncPub: keys.enc.publicKey,
    nonce: decisionNonce, ts: decisionTs,
  };
  assert.equal(pairDecisionMessage(pairMsgArgs), relay.pairDecisionMessage(pairMsgArgs));
  assert.equal(
    pairDecisionMessage(pairMsgArgs),
    `pair_decision2|${deviceId}|${keys.agentId}|true|false|` +
      `${keys.sign.publicKey}|${keys.enc.publicKey}|${decisionNonce}|${decisionTs}`,
  );
  const pairSig2 = deviceSign(deviceSignKeys.privObj, pairDecisionMessage(pairMsgArgs));
  assert.equal(verifyString(deviceSignKeys.pub, pairSig2, pairDecisionMessage(pairMsgArgs)), true);
  assert.equal(
    verifyString(deviceSignKeys.pub, pairSig2,
      pairDecisionMessage({ ...pairMsgArgs, agentEncPub: attackerEncKeys.pub })),
    false,
  );
  assert.equal(
    verifyString(deviceSignKeys.pub, pairSig2,
      pairDecisionMessage({ ...pairMsgArgs, nonce: crypto.randomBytes(16).toString("base64url") })),
    false,
  );
  const revokeMsgArgs = {
    deviceId, agentId: keys.agentId,
    agentSignPub: keys.sign.publicKey, agentEncPub: keys.enc.publicKey,
    nonce: decisionNonce, ts: decisionTs,
  };
  assert.equal(revokeMessage(revokeMsgArgs), relay.revokeMessage(revokeMsgArgs));
  const revokeSig2 = deviceSign(deviceSignKeys.privObj, revokeMessage(revokeMsgArgs));
  assert.equal(verifyString(deviceSignKeys.pub, revokeSig2, revokeMessage(revokeMsgArgs)), true);
  assert.equal(
    verifyString(deviceSignKeys.pub, revokeSig2,
      revokeMessage({ ...revokeMsgArgs, agentSignPub: attackerSignKeys.pub })),
    false,
  );
  ok("sig2 pair_decision/revoke mengikat kunci agent + nonce (agent == relay)");

  // Pin kunci device di agent: pairing pertama mem-pin, koneksi berikut
  // dengan kunci sama lolos, substitusi kunci sign/enc oleh relay
  // ditolak. Pairing lama tanpa pin mem-pin pada koneksi pertama
  // (migrasi TOFU), tidak terkunci keluar.
  assert.equal(checkDevicePin(null, deviceSignKeys.pub, deviceEncKeys.pub), "pin");
  assert.equal(
    checkDevicePin(
      { signPub: deviceSignKeys.pub, encPub: deviceEncKeys.pub },
      deviceSignKeys.pub, deviceEncKeys.pub,
    ),
    "ok",
  );
  assert.equal(
    checkDevicePin(
      { signPub: deviceSignKeys.pub, encPub: deviceEncKeys.pub },
      attackerSignKeys.pub, deviceEncKeys.pub,
    ),
    "mismatch",
  );
  const pinTmp = fs.mkdtempSync(path.join(os.tmpdir(), "musehub-agent-pin-"));
  try {
    const pinLogs = [];
    const mkAgent = () => new MuseHubAgent({
      relayUrl: "https://relay.example.invalid",
      deviceId, name: "selftest-pin", keyDir: pinTmp,
      onLog: (m) => pinLogs.push(m),
    });
    // Koneksi pertama pairing lama (auth_ok, belum ada pin) -> pin TOFU.
    const legacy = mkAgent();
    assert.equal(legacy.pairingFingerprint,
      pairingFingerprint(legacy.keys.sign.publicKey, legacy.keys.enc.publicKey));
    legacy.finishAuth(deviceSignKeys.pub, deviceEncKeys.pub, true, "auth_ok");
    assert.equal(legacy.connected, true);
    assert.match(pinLogs.join("\n"), /TOFU/);
    const savedKeys = JSON.parse(fs.readFileSync(path.join(pinTmp, "keys.json"), "utf8"));
    assert.equal(savedKeys.devicePins[deviceId].signPub, deviceSignKeys.pub);
    assert.equal(savedKeys.devicePins[deviceId].encPub, deviceEncKeys.pub);
    assert.equal(savedKeys.devicePins[deviceId].fingerprint,
      pairingFingerprint(deviceSignKeys.pub, deviceEncKeys.pub));
    // Instance baru (restart) dengan kunci device sama -> lolos.
    const again = mkAgent();
    again.finishAuth(deviceSignKeys.pub, deviceEncKeys.pub, true, "auth_ok");
    assert.equal(again.connected, true);
    // Relay menyubstitusi kunci enc (MITM) atau sign -> ditolak.
    const mitmEnc = mkAgent();
    assert.throws(
      () => mitmEnc.finishAuth(deviceSignKeys.pub, attackerEncKeys.pub, true, "auth_ok"),
      /device_key_pin_mismatch/,
    );
    assert.equal(mitmEnc.connected, false);
    const mitmSign = mkAgent();
    assert.throws(
      () => mitmSign.finishAuth(attackerSignKeys.pub, deviceEncKeys.pub, true, "pairing"),
      /device_key_pin_mismatch/,
    );
    ok("pin kunci device: TOFU pairing lama, kunci sama lolos, substitusi ditolak");
  } finally {
    fs.rmSync(pinTmp, { recursive: true, force: true });
  }

  // Anti-replay + ikatan kunci di relay asli (Room, storage/socket mock):
  // keputusan sig2 hanya berlaku untuk socket berkunci persis yang
  // disetujui dan nonce-nya sekali pakai; replay untuk kunci penyerang
  // di bawah agentId yang sama ditolak; revoke lama tidak mencabut
  // pairing ulang berkunci baru; frame lama tanpa sig2 tetap diterima
  // (migrasi app lama).
  {
    const store = new Map([
      ["device", { signPub: deviceSignKeys.pub, encPub: deviceEncKeys.pub, registeredAt: 1 }],
      ["agents", {}],
    ]);
    const sockets = [];
    const room = new relay.Room({
      storage: {
        get: async (k) => store.get(k),
        put: async (k, v) => { store.set(k, v); },
      },
      getWebSockets: () => sockets,
    }, {});
    const mockSocket = (state) => {
      const ws = {
        attachment: state, sent: [], closed: false,
        deserializeAttachment() { return this.attachment; },
        serializeAttachment(s) { this.attachment = s; },
        send(m) { this.sent.push(JSON.parse(m)); },
        close() { this.closed = true; },
      };
      sockets.push(ws);
      return ws;
    };
    const deviceWs = mockSocket({
      room: deviceId, role: "device", agentId: null,
      signPub: deviceSignKeys.pub, encPub: deviceEncKeys.pub,
      authed: true, pending: false,
    });
    const pendingWs = (signPub, encPub) => mockSocket({
      room: deviceId, role: "agent", agentId: keys.agentId, name: "Milo",
      signPub, encPub, authed: false, pending: true,
    });
    const decisionFrame = (signPub, encPub, nonce, ts) => ({
      t: "pair_decision", agentId: keys.agentId, approve: true, always: true,
      agentSignPub: signPub, agentEncPub: encPub,
      decisionNonce: nonce, decisionTs: ts,
      sig: deviceSign(deviceSignKeys.privObj,
        `pair_decision|${deviceId}|${keys.agentId}|true|true`),
      sig2: deviceSign(deviceSignKeys.privObj, pairDecisionMessage({
        deviceId, agentId: keys.agentId, approve: true, always: true,
        agentSignPub: signPub, agentEncPub: encPub, nonce, ts,
      })),
    });
    const revokeFrame = (signPub, encPub, nonce, ts) => ({
      t: "revoke_agent", agentId: keys.agentId,
      agentSignPub: signPub, agentEncPub: encPub,
      decisionNonce: nonce, decisionTs: ts,
      sig: deviceSign(deviceSignKeys.privObj, `revoke_agent|${deviceId}|${keys.agentId}`),
      sig2: deviceSign(deviceSignKeys.privObj, revokeMessage({
        deviceId, agentId: keys.agentId,
        agentSignPub: signPub, agentEncPub: encPub, nonce, ts,
      })),
    });
    const lastError = () =>
      [...deviceWs.sent].reverse().find((m) => m.t === "error")?.error;

    // Persetujuan sah untuk kunci agent asli.
    const legitPending = pendingWs(keys.sign.publicKey, keys.enc.publicKey);
    const approveFrame = decisionFrame(
      keys.sign.publicKey, keys.enc.publicKey,
      crypto.randomBytes(16).toString("base64url"), Date.now(),
    );
    await room.handlePairDecision(deviceWs, deviceWs.attachment, approveFrame);
    assert.equal(store.get("agents")[keys.agentId].signPub, keys.sign.publicKey);
    assert.equal(legitPending.attachment.authed, true);
    assert.equal(legitPending.sent.at(-1).t, "pair_result");

    // Replay frame persetujuan yang sama untuk socket penyerang yang
    // mengaku agentId sama dengan kunci berbeda -> ditolak, record utuh.
    legitPending.attachment = { ...legitPending.attachment, authed: false };
    const attackerPending = pendingWs(attackerSignKeys.pub, attackerEncKeys.pub);
    await room.handlePairDecision(deviceWs, deviceWs.attachment, approveFrame);
    assert.equal(lastError(), "replayed_decision");
    assert.equal(attackerPending.attachment.authed, false);
    assert.equal(store.get("agents")[keys.agentId].encPub, keys.enc.publicKey);

    // Nonce segar tapi keputusan terikat kunci asli sedangkan socket
    // pending berkunci penyerang -> agent_key_mismatch.
    await room.handlePairDecision(deviceWs, deviceWs.attachment, decisionFrame(
      keys.sign.publicKey, keys.enc.publicKey,
      crypto.randomBytes(16).toString("base64url"), Date.now(),
    ));
    assert.equal(lastError(), "agent_key_mismatch");
    assert.equal(attackerPending.attachment.authed, false);
    attackerPending.attachment = { ...attackerPending.attachment, pending: false };

    // Ts basi ditolak walau nonce belum pernah dipakai.
    const stalePending = pendingWs(keys.sign.publicKey, keys.enc.publicKey);
    await room.handlePairDecision(deviceWs, deviceWs.attachment, decisionFrame(
      keys.sign.publicKey, keys.enc.publicKey,
      crypto.randomBytes(16).toString("base64url"), Date.now() - 60 * 60 * 1000,
    ));
    assert.equal(lastError(), "replayed_decision");
    stalePending.attachment = { ...stalePending.attachment, pending: false };

    // Revoke sah terikat kunci asli -> record hilang.
    const revoke = revokeFrame(
      keys.sign.publicKey, keys.enc.publicKey,
      crypto.randomBytes(16).toString("base64url"), Date.now(),
    );
    await room.handleRevoke(deviceWs, deviceWs.attachment, revoke);
    assert.equal(store.get("agents")[keys.agentId], undefined);

    // Agent pairing ulang dengan kunci baru (record baru di bawah
    // agentId yang sama untuk keperluan uji), lalu revoke lama
    // di-replay -> ditolak nonce, record baru utuh.
    store.get("agents")[keys.agentId] = {
      name: "Milo", signPub: attackerSignKeys.pub,
      encPub: attackerEncKeys.pub, always: true, approvedAt: Date.now(),
    };
    await room.handleRevoke(deviceWs, deviceWs.attachment, revoke);
    assert.equal(lastError(), "replayed_decision");
    assert.equal(store.get("agents")[keys.agentId].signPub, attackerSignKeys.pub);
    // Revoke segar tapi terikat kunci lama -> mismatch, record utuh.
    await room.handleRevoke(deviceWs, deviceWs.attachment, revokeFrame(
      keys.sign.publicKey, keys.enc.publicKey,
      crypto.randomBytes(16).toString("base64url"), Date.now(),
    ));
    assert.equal(lastError(), "agent_key_mismatch");
    assert.equal(store.get("agents")[keys.agentId].signPub, attackerSignKeys.pub);

    // Migrasi: frame lama tanpa sig2 (app lama) tetap diterima relay.
    delete store.get("agents")[keys.agentId];
    const legacyPending = pendingWs(keys.sign.publicKey, keys.enc.publicKey);
    await room.handlePairDecision(deviceWs, deviceWs.attachment, {
      t: "pair_decision", agentId: keys.agentId, approve: true, always: false,
      sig: deviceSign(deviceSignKeys.privObj,
        `pair_decision|${deviceId}|${keys.agentId}|true|false`),
    });
    assert.equal(legacyPending.attachment.authed, true);
    assert.equal(store.get("agents")[keys.agentId].signPub, keys.sign.publicKey);
    ok("relay: sig2 terikat kunci, nonce anti-replay, frame lama tetap jalan");
  }

  // ECDH + HKDF: both sides derive the identical AES key.
  const agentKey = deriveSharedKey(keys.enc.privateKey, deviceEncKeys.pub, deviceId, keys.agentId);
  const deviceKey = deviceDeriveKey(deviceEncKeys.privObj, keys.enc.publicKey, deviceId, keys.agentId);
  assert.equal(agentKey.length, 32);
  assert.deepEqual(agentKey, deviceKey);
  ok("ECDH + HKDF-SHA256 menghasilkan kunci AES-256 yang sama di kedua sisi");

  // Agent -> device command encryption.
  const command = {
    seq: 1,
    ts: Date.now(),
    kind: "command",
    id: "abc123",
    cmd: "navigate",
    args: { url: "https://example.com" },
  };
  const encCmd = encryptMessage(agentKey, command, {
    deviceId,
    agentId: keys.agentId,
    from: keys.agentId,
  });
  assert.equal(Buffer.from(encCmd.iv, "base64url").length, 12);
  const decCmd = deviceDecrypt(deviceKey, encCmd.iv, encCmd.ct, deviceId, keys.agentId, keys.agentId);
  assert.deepEqual(decCmd, command);
  ok("enkripsi command agent->device (AES-256-GCM, AAD from=agentId)");

  // Device -> agent result encryption.
  const result = {
    seq: 1,
    ts: Date.now(),
    kind: "result",
    id: "abc123",
    ok: true,
    data: { url: "https://example.com", title: "Example" },
  };
  const encRes = deviceEncrypt(deviceKey, result, deviceId, keys.agentId, deviceId);
  const decRes = decryptMessage(agentKey, encRes.iv, encRes.ct, {
    deviceId,
    agentId: keys.agentId,
    from: deviceId,
  });
  assert.deepEqual(decRes, result);
  ok("dekripsi result device->agent (AES-256-GCM, AAD from=deviceId)");

  // AAD mismatch and tampering must fail.
  assert.throws(() =>
    decryptMessage(agentKey, encRes.iv, encRes.ct, {
      deviceId,
      agentId: keys.agentId,
      from: keys.agentId, // wrong direction
    }),
  );
  const tampered = Buffer.from(encRes.ct, "base64url");
  tampered[0] ^= 0xff;
  assert.throws(() =>
    decryptMessage(agentKey, encRes.iv, tampered.toString("base64url"), {
      deviceId,
      agentId: keys.agentId,
      from: deviceId,
    }),
  );
  ok("AAD salah arah & ciphertext diubah -> dekripsi gagal");

  // seq/ts verification.
  const now = Date.now();
  assert.equal(checkSeqTs(0, { seq: 1, ts: now }, now), null);
  assert.match(checkSeqTs(5, { seq: 5, ts: now }, now), /seq/);
  assert.match(checkSeqTs(5, { seq: 3, ts: now }, now), /seq/);
  assert.match(checkSeqTs(0, { seq: 1, ts: now - 10 * 60 * 1000 }, now), /ts/);
  ok("verifikasi seq naik & ts segar");

  // Relay URL normalization.
  assert.equal(
    relayWsUrl("https://musehub-relay.example.workers.dev", deviceId),
    `wss://musehub-relay.example.workers.dev/ws?room=${deviceId}`,
  );
  assert.equal(
    relayWsUrl("wss://relay.example.com/ws", deviceId),
    `wss://relay.example.com/ws?room=${deviceId}`,
  );
  assert.throws(() => relayWsUrl(null, deviceId), /Relay URL/);
  assert.throws(() => relayWsUrl("https://x.example", null), /Device ID/);
  ok("normalisasi URL relay https->wss + /ws?room=");

  // Command validation + not-connected errors (no relay involved).
  const agent = new MuseHubAgent({
    relayUrl: "https://relay.example.invalid",
    deviceId,
    name: "selftest",
    keyDir: tmp,
  });
  assert.equal(agent.agentId, keys.agentId);
  await assert.rejects(() => agent.command("eval", {}), /tidak didukung/);
  await assert.rejects(() => agent.command("rm_rf", {}), /tidak didukung/);
  await assert.rejects(() => agent.command("status"), /Belum connect/);
  // Background mode: release is a real command (fails only for not-connected,
  // not as unsupported), alongside switch_account for the work slot.
  assert.ok(COMMANDS.includes("release"), "COMMANDS harus memuat release");
  assert.ok(COMMANDS.includes("switch_account"));
  await assert.rejects(() => agent.command("release"), /Belum connect/);
  agent.close();
  ok("validasi nama perintah (termasuk release) & error belum-connect");

  // Device error codes: paused_by_user / no_work_account get a clear,
  // actionable message with the original device text preserved; anything
  // else passes through unchanged.
  assert.equal(deviceErrorCode("paused_by_user: user melihat slot ini"), "paused_by_user");
  assert.equal(deviceErrorCode("no_work_account"), "no_work_account");
  assert.equal(deviceErrorCode("Sesuatu gagal"), null);
  assert.equal(deviceErrorCode(undefined), null);
  const pausedMsg = describeDeviceError("paused_by_user: user melihat slot ini");
  assert.match(pausedMsg, /^paused_by_user: user melihat slot ini/);
  assert.match(pausedMsg, /di-pause/);
  assert.match(pausedMsg, /Balikin ke/);
  assert.match(pausedMsg, /status\/list_accounts\/release tetap boleh/);
  const noWorkMsg = describeDeviceError("no_work_account: pilih slot dulu");
  assert.match(noWorkMsg, /^no_work_account: pilih slot dulu/);
  assert.match(noWorkMsg, /switch_account/);
  assert.equal(describeDeviceError("error lain dari device"), "error lain dari device");
  assert.equal(describeDeviceError(undefined), "Perintah gagal di device.");
  ok("error paused_by_user/no_work_account diteruskan jelas ke pemakai");

  // Jembatan file: rencana chunk, batas ukuran, nama aman, mime, dan
  // perintah protokolnya terdaftar.
  for (const c of ["download_file", "download_status", "downloads",
      "upload_begin", "upload_chunk", "upload_commit", "upload_status",
      "upload_cancel"]) {
    assert.ok(COMMANDS.includes(c), `COMMANDS harus memuat ${c}`);
  }
  const plan = planUploadChunks(UPLOAD_CHUNK_BYTES * 2 + 123);
  assert.equal(plan.length, 3);
  assert.deepEqual(plan.map((c) => c.index), [0, 1, 2]);
  assert.equal(plan[2].offset, UPLOAD_CHUNK_BYTES * 2);
  assert.equal(plan[2].length, 123);
  assert.equal(plan.reduce((a, c) => a + c.length, 0), UPLOAD_CHUNK_BYTES * 2 + 123);
  // Chunk base64 harus muat jauh di bawah batas frame relay 2 MB.
  assert.ok(Math.ceil(UPLOAD_CHUNK_BYTES / 3) * 4 < 2 * 1024 * 1024);
  assert.throws(() => planUploadChunks(MAX_UPLOAD_BYTES + 1), /50 MB/);
  assert.throws(() => planUploadChunks(0), /size/);
  assert.equal(sanitizeUploadName("../../etc/passwd"), "passwd");
  assert.equal(sanitizeUploadName("video saya (final).mp4"), "video saya _final_.mp4");
  assert.equal(sanitizeUploadName(""), "upload");
  assert.equal(guessMime("klip.MP4"), "video/mp4");
  assert.equal(guessMime("foto.jpg"), "image/jpeg");
  assert.equal(guessMime("aneh.xyz"), "application/octet-stream");
  ok("jembatan file: chunking, batas 50 MB, nama aman, mime, perintah terdaftar");

  // Aksi semantik: normalisasi, sinonim ID/EN, lapisan sumber nama,
  // konteks pembeda, dan ambiguitas (tidak asal klik).
  for (const c of ["semantic_snapshot", "semantic_find", "semantic_act", "bulk_act"]) {
    assert.ok(COMMANDS.includes(c), `COMMANDS harus memuat ${c}`);
  }
  assert.equal(normalizeSemanticName("  Simpan   Perubahan! "), "simpan perubahan");
  assert.equal(normalizeSemanticName("Kata-Sandi"), "kata sandi");
  assert.ok(semanticNameVariants("simpan").has("save"));
  assert.ok(semanticNameVariants("save").has("simpan"));
  assert.ok(semanticNameVariants("simpan draft").has("save draft"));
  assert.ok(semanticNameVariants("bayar sekarang").has("pay now"));
  const page = [
    { ref: "e1", role: "button", name: "Save", nameSource: "visible", context: "Draft artikel" },
    { ref: "e2", role: "button", name: "Hapus", nameSource: "visible", context: "Produk A Rp10.000" },
    { ref: "e3", role: "button", name: "Hapus", nameSource: "visible", context: "Produk B Rp20.000" },
    { ref: "e4", role: "textbox", name: "Email", nameSource: "label", context: "" },
    { ref: "e5", role: "textbox", name: "Cari produk", nameSource: "placeholder", context: "" },
    { ref: "e6", role: "button", name: "", nameSource: "visible",
      names: [{ value: "pengaturan", source: "title" }], context: "" },
    { ref: "e7", role: "combobox", name: "Kota", nameSource: "label", context: "" },
    { ref: "e8", role: "button", name: "Bayar sekarang", nameSource: "visible", context: "" },
  ];
  // Sinonim lintas bahasa + peran.
  let ranked = rankSemanticCandidates(page, "simpan", { role: "button" });
  assert.equal(ranked[0].ref, "e1");
  assert.equal(ranked[0].synonym, true);
  // Peran salah tidak cocok.
  assert.equal(rankSemanticCandidates(page, "email", { role: "button" }).length, 0);
  assert.equal(rankSemanticCandidates(page, "email", { role: "textbox" })[0].ref, "e4");
  // Placeholder dan title adalah lapisan bawah tapi tetap ditemukan.
  assert.equal(rankSemanticCandidates(page, "cari", { role: "input" })[0].ref, "e5");
  const settings = rankSemanticCandidates(page, "settings", { role: "button" });
  assert.equal(settings[0].ref, "e6");
  assert.equal(settings[0].source, "title");
  // Nama terlihat mengalahkan title untuk query yang sama.
  const layered = rankSemanticCandidates([
    { ref: "a", role: "button", name: "Tutup", nameSource: "visible" },
    { ref: "b", role: "button", name: "", names: [{ value: "Tutup", source: "title" }] },
  ], "tutup", { role: "button" });
  assert.equal(layered[0].ref, "a");
  assert.ok(layered[0].score > layered[1].score);
  // Ambigu: dua tombol Hapus sama kuat -> terdeteksi, bukan asal pilih.
  ranked = rankSemanticCandidates(page, "hapus", { role: "button" });
  assert.equal(ranked.length, 2);
  assert.equal(semanticAmbiguity(ranked).length, 2);
  // Konteks membedakan baris yang sama namanya.
  ranked = rankSemanticCandidates(page, "hapus", { role: "button", context: "Produk B" });
  assert.equal(ranked.length, 1);
  assert.equal(ranked[0].ref, "e3");
  assert.equal(semanticAmbiguity(ranked), null);
  // Alias peran dropdown -> combobox; exact menolak substring.
  assert.equal(rankSemanticCandidates(page, "kota", { role: "dropdown" })[0].ref, "e7");
  assert.equal(scoreSemanticCandidate(page[7], "bayar", { exact: true }), null);
  assert.ok(scoreSemanticCandidate(page[7], "bayar sekarang", { exact: true }));
  assert.equal(rankSemanticCandidates(page, "tidak ada tombol ini").length, 0);
  ok("semantik: sinonim ID/EN, lapisan nama, konteks, ambiguitas, alias peran");

  // Snapshot bernomor + auto-wait: parsing ref dan batas waitMs.
  assert.deepEqual(parseSemanticRef("3.12"), { snapshotId: 3, n: 12 });
  assert.deepEqual(parseSemanticRef("12"), { snapshotId: null, n: 12 });
  assert.deepEqual(parseSemanticRef(12), { snapshotId: null, n: 12 });
  assert.deepEqual(parseSemanticRef("#7"), { snapshotId: null, n: 7 });
  assert.equal(parseSemanticRef("e12"), null);
  assert.equal(parseSemanticRef(""), null);
  assert.equal(parseSemanticRef(0), null);
  assert.equal(normalizeWaitMs(undefined), 10_000);
  assert.equal(normalizeWaitMs(0), 0);
  assert.equal(normalizeWaitMs(15_000), 15_000);
  assert.equal(normalizeWaitMs(999_999), 30_000);
  assert.throws(() => normalizeWaitMs(-1), /waitMs/);
  assert.match(describeDeviceError("stale_ref: ref 1.3 basi"), /semantic_snapshot/);
  assert.match(describeDeviceError("timeout_wait: belum siap"), /waitMs/);
  ok("snapshot bernomor: parsing ref + batas auto-wait waitMs");

  // Konteks kartu produk (regresi SauceDemo Build #63): tombol bernama
  // sama di kartu <div> harus terbedakan oleh nama produk dan harga.
  // JS semContext yang diuji diekstrak persis dari RemoteControl.kt.
  const kotlin = fs.readFileSync(
    new URL("../app/src/main/java/com/example/musehub/RemoteControl.kt", import.meta.url),
    "utf8",
  );
  function extractBetween(begin, end) {
    const a = kotlin.indexOf(begin);
    const b = kotlin.indexOf(end);
    assert.ok(a >= 0 && b > a, `marker ${begin} tidak ditemukan di RemoteControl.kt`);
    return kotlin.slice(a + begin.length, b);
  }
  const semContextJs = extractBetween("// SEM_CONTEXT_BEGIN", "// SEM_CONTEXT_END");
  const fakeClean = (t) => String(t ?? "").replace(/\s+/g, " ").trim();
  const fakeNorm = (v) =>
    String(v ?? "").toLowerCase().replace(/[^a-z0-9]+/g, " ").trim().replace(/\s+/g, " ");
  const semCtx = vm.runInNewContext(
    `${semContextJs}\n({ semContext, semContextMatches })`,
    {
      clean: fakeClean,
      semNorm: fakeNorm,
      classStr: (el) => String(el.className || ""),
      WeakMap,
    },
  );
  function fakeEl({ tag = "DIV", cls = "", text = "", parent = null, headings = [], links = [], interactive = [] }) {
    return {
      tagName: tag,
      id: "",
      className: cls,
      innerText: text,
      textContent: text,
      parentElement: parent,
      querySelectorAll(sel) {
        if (sel.includes("h1")) return headings;
        if (sel === "a[href]") return links;
        return interactive;
      },
    };
  }
  function sauceCard(name, price) {
    const list = fakeEl({ cls: "inventory_list", text: "x".repeat(500) });
    const card = fakeEl({
      cls: "inventory_item",
      text: `${name} carry.allTheThings() with the sleek, streamlined Sly Pack ` +
        `that melds uncompromising style with unequaled laptop and tablet protection. ${price} Add to cart`,
      parent: list,
      links: [fakeEl({ tag: "A", text: name })],
      interactive: [1, 2],
    });
    const desc = fakeEl({
      cls: "inventory_item_description",
      text: card.innerText,
      parent: card,
      links: [fakeEl({ tag: "A", text: name })],
      interactive: [1, 2],
    });
    const pricebar = fakeEl({
      cls: "pricebar",
      text: `${price} Add to cart`,
      parent: desc,
      interactive: [1],
    });
    return fakeEl({ tag: "BUTTON", text: "Add to cart", parent: pricebar });
  }
  const backpackBtn = sauceCard("Sauce Labs Backpack", "$29.99");
  const bikeBtn = sauceCard("Sauce Labs Bike Light", "$9.99");
  const backpackCtx = semCtx.semContext(backpackBtn, new WeakMap());
  const bikeCtx = semCtx.semContext(bikeBtn, new WeakMap());
  assert.ok(backpackCtx.includes("Sauce Labs Backpack"), `konteks backpack: ${backpackCtx}`);
  assert.ok(backpackCtx.includes("$29.99"), `konteks backpack tanpa harga: ${backpackCtx}`);
  assert.ok(bikeCtx.includes("Sauce Labs Bike Light"));
  assert.ok(backpackCtx.length <= 220 && bikeCtx.length <= 220);
  assert.equal(semCtx.semContextMatches(fakeNorm(backpackCtx), fakeNorm("Sauce Labs Backpack")), true);
  assert.equal(semCtx.semContextMatches(fakeNorm(backpackCtx), fakeNorm("$29.99")), true);
  assert.equal(semCtx.semContextMatches(fakeNorm(backpackCtx), fakeNorm("Backpack Sauce Labs")), true);
  assert.equal(semCtx.semContextMatches(fakeNorm(bikeCtx), fakeNorm("Sauce Labs Backpack")), false);
  // Mirror client: ambiguitas tanpa konteks, tepat satu dengan konteks.
  const saucePage = [
    { ref: "1.6", role: "button", name: "Add to cart", nameSource: "visible", context: backpackCtx },
    { ref: "1.7", role: "button", name: "Add to cart", nameSource: "visible", context: bikeCtx },
  ];
  assert.equal(semanticAmbiguity(rankSemanticCandidates(saucePage, "add to cart", { role: "button" })).length, 2);
  let sauceRanked = rankSemanticCandidates(saucePage, "add to cart",
    { role: "button", context: "Sauce Labs Backpack" });
  assert.equal(sauceRanked.length, 1);
  assert.equal(sauceRanked[0].ref, "1.6");
  sauceRanked = rankSemanticCandidates(saucePage, "add to cart",
    { role: "button", context: "$29.99" });
  assert.equal(sauceRanked.length, 1);
  assert.equal(sauceRanked[0].ref, "1.6");
  assert.equal(contextMatchesSemantic("sauce labs backpack 29 99", "backpack sauce labs"), true);
  ok("konteks kartu produk: nama+harga tertangkap, ambiguitas terbedakan");

  // Hook chooser (regresi upload Build #63): JS install/uninstall persis
  // dari RemoteControl.kt dijalankan di DOM palsu minimal.
  const hookInstallJs = extractBetween(
    "// CHOOSER_HOOK_INSTALL_BEGIN", "// CHOOSER_HOOK_INSTALL_END");
  const hookUninstallJs = extractBetween(
    "// CHOOSER_HOOK_UNINSTALL_BEGIN", "// CHOOSER_HOOK_UNINSTALL_END");
  class FakeInput {
    constructor(type) {
      this.tagName = "INPUT";
      this.type = type;
      this.name = "";
      this.id = "";
      this.multiple = false;
      this.disabled = false;
      this.clicked = 0;
    }
    getAttribute(name) { return name === "accept" ? ".txt" : ""; }
    click() { this.clicked++; }
  }
  const docListeners = new Map();
  const hookSandbox = {
    window: {},
    HTMLInputElement: FakeInput,
    document: {
      addEventListener(type, fn, capture) {
        docListeners.set(`${type}:${capture}`, fn);
      },
      removeEventListener(type, fn, capture) {
        if (docListeners.get(`${type}:${capture}`) === fn) {
          docListeners.delete(`${type}:${capture}`);
        }
      },
      contains: () => true,
    },
  };
  hookSandbox.window = hookSandbox; // window.__mhChooserHook di sandbox ini
  vm.createContext(hookSandbox);
  assert.equal(vm.runInContext(hookInstallJs, hookSandbox), "installed");
  assert.equal(vm.runInContext(hookInstallJs, hookSandbox), "already");
  const fileInput = new FakeInput("file");
  fileInput.click(); // handler tombol upload memanggil input.click()
  assert.equal(fileInput.clicked, 0, "klik file input harus ditangkap, bukan chooser");
  assert.equal(hookSandbox.__mhChooserHook.capture.el, fileInput);
  assert.equal(hookSandbox.__mhChooserHook.capture.accept, ".txt");
  // Klik label/input langsung: listener capture mencegah chooser.
  hookSandbox.__mhChooserHook.capture = null;
  let prevented = false;
  let stopped = false;
  docListeners.get("click:true")({
    target: fileInput,
    preventDefault: () => { prevented = true; },
    stopPropagation: () => { stopped = true; },
  });
  assert.equal(prevented, true);
  assert.equal(stopped, true);
  assert.equal(hookSandbox.__mhChooserHook.capture.el, fileInput);
  // Input non-file tidak diganggu.
  const textInput = new FakeInput("text");
  textInput.click();
  assert.equal(textInput.clicked, 1);
  // Uninstall memulihkan perilaku asli.
  assert.equal(vm.runInContext(hookUninstallJs, hookSandbox), "removed");
  assert.equal(hookSandbox.__mhChooserHook, null);
  assert.equal(docListeners.size, 0);
  fileInput.click();
  assert.equal(fileInput.clicked, 1);
  ok("hook chooser: klik input file tertangkap, label dicegah, uninstall pulih");

  // --- crop thumbnail + kalibrasi ikon globe (batch Build berikutnya) ---
  {
    const hubKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const mainKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    // Ikon globe: kalibrasi screenshot (turun 4dp, kiri 6dp, glyph kecil).
    assert.ok(mainKt.includes("topMargin = dp(12); marginEnd = dp(98)"), "posisi ikon globe terkalibrasi");
    assert.ok(mainKt.includes("setPadding(dp(10), dp(10), dp(10), dp(10))"), "glyph globe diperkecil");
    // Kontrol kanan atas rapat ke tepi kanan: titik hijau mepet switch
    // Kendali (2dp), label center persis terhadap switch (lebar label =
    // lebar switch, rata kanan), kolom sempit agar slot dapat ruang.
    assert.ok(mainKt.includes("LinearLayout.LayoutParams(dp(54), dp(40))"), "kolom Kendali rapat");
    assert.ok(mainKt.includes("LinearLayout.LayoutParams(dp(46), dp(40))"), "kolom switch kanan rapat");
    assert.ok(mainKt.includes("marginEnd = dp(2)"), "titik hijau mepet switch Kendali");
    assert.ok(mainKt.includes("FrameLayout.LayoutParams(dp(44), dp(12)"), "label selebar switch");
    assert.ok(mainKt.includes("Gravity.BOTTOM or Gravity.END"), "label center terhadap switch");
    // Crop hanya dari klik thumbnail, bukan dari file chooser.
    assert.ok(hubKt.includes("cropImage"), "aksi cropImage ada");
    const m = hubKt.match(/private val CROP_JS = """([\s\S]*?)"""\.trimIndent\(\)/);
    assert.ok(m, "CROP_JS ditemukan di Hub.kt");
    const listeners = {};
    // Struktur nyata muse.ai: composer div role="button" besar memuat
    // thumbnail + textarea + tombol "Remove attachment"; textContent-nya
    // ikut memuat kata "remove". Tap thumbnail mengenai composer ini.
    const removeBtnReal = { tagName: "BUTTON", parentElement: null, closest: () => null,
      getAttribute: (k) => (k === "aria-label" ? "Remove attachment" : null), textContent: "",
      querySelector: () => null,
      getBoundingClientRect: () => ({ top: 705, left: 116, right: 136, bottom: 725, width: 20, height: 20 }) };
    const composer = {
      tagName: "DIV", parentElement: null, closest: () => null,
      getAttribute: (k) => (k === "role" ? "button" : k === "aria-label" ? "Message" : null),
      textContent: "Remove attachment crop-test.jpg Message",
      getBoundingClientRect: () => ({ top: 686, left: 12, right: 399, bottom: 844, width: 387, height: 158 }),
      querySelector: (sel) => (sel.includes("textarea") ? {} : null),
      querySelectorAll: (sel) => (sel.includes("button") ? [removeBtnReal] : []),
    };
    removeBtnReal.parentElement = composer;
    function fakeImg(top, width, src, parent) {
      return {
        tagName: "IMG", src, currentSrc: src, parentElement: parent,
        getBoundingClientRect: () => ({ top, left: 20, right: 20 + width, bottom: top + width, width, height: width }),
        closest: () => null,
      };
    }
    const thumb = fakeImg(700, 64, "blob:https://muse.ai/x", composer);
    const avatar = fakeImg(40, 64, "blob:https://muse.ai/y", composer);
    const big = fakeImg(700, 300, "blob:https://muse.ai/z", composer);
    const sandbox = {
      location: { hostname: "muse.ai" },
      innerHeight: 800,
      document: {
        addEventListener: (type, fn, capture) => { listeners[type + ":" + capture] = fn; },
        querySelectorAll: (sel) => (sel === "img" ? [thumb]
          : sel.includes("button") ? [removeBtnReal] : []),
        elementFromPoint: () => composer,
      },
      fetch: () => Promise.reject(new Error("no")),
      MuseToolsNative: { postMessage: () => {} },
      console, setTimeout, Promise, Array, RegExp, Error, Date, Uint8Array, File: class {}, DataTransfer: class {}, Event: class {},
      atob: (s) => Buffer.from(s, "base64").toString("binary"),
      btoa: (s) => Buffer.from(s, "binary").toString("base64"),
    };
    sandbox.window = sandbox;
    vm.createContext(sandbox);
    vm.runInContext(m[1], sandbox);
    assert.equal(sandbox.__mhCropTest.isThumb(thumb), true, "thumbnail typing box dikenali");
    assert.equal(sandbox.__mhCropTest.isThumb(avatar), false, "avatar header tidak ikut crop");
    assert.equal(sandbox.__mhCropTest.isThumb(big), false, "gambar besar chat tidak ikut crop");
    // Tap nyata mengenai div composer role="button" (target = composer),
    // bukan img. Composer memuat teks "Remove attachment" tetapi bukan
    // tombol hapus: tap thumbnail tetap membuka crop. (Bug Build #69-72:
    // textContent composer membuat semua tap dianggap tap hapus.)
    assert.equal(sandbox.__mhCropTest.thumbAtPoint(50, 730, composer), thumb,
      "tap thumbnail mengenai composer membuka crop");
    assert.equal(sandbox.__mhCropTest.thumbAtPoint(300, 730, composer), null,
      "tap composer di luar thumbnail tidak membuka crop");
    assert.equal(sandbox.__mhCropTest.thumbAtPoint(126, 715, removeBtnReal), null,
      "tombol hapus lampiran tidak direbut crop");
    assert.equal(sandbox.__mhCropTest.thumbAtPoint(126, 715, composer), null,
      "tap titik tombol hapus tidak membuka crop walau target composer");
    // Jalur tap native (chat utama + browser kerja): hook terpanggil
    // langsung dari sentuhan WebView, tanpa listener halaman.
    assert.equal(sandbox.__mhCropTapAt(50, 730), "opened",
      "tap native thumbnail membuka crop");
    assert.equal(sandbox.__mhCropTapAt(126, 715), "no_thumb",
      "tap native titik hapus tidak membuka crop");
    assert.equal(sandbox.__mhCropTapAt(300, 730), "no_thumb",
      "tap native di luar thumbnail tidak membuka crop");
    assert.ok(hubKt.includes("handleCropTap"), "tap native WebView diteruskan ke pendeteksi");
    assert.ok(hubKt.includes("__mhCropTapAt"), "hook tap native ada");
    assert.ok((hubKt.match(/addDocumentStartJavaScript\(\s*w, CROP_JS/g) || []).length >= 2,
      "crop disuntik document-start di chat utama dan browser kerja");
    assert.ok(hubKt.includes("2048 / Math.max(nw, nh)"),
      "gambar diperkecil sebelum lewat bridge");
    // Gagal aman: tanpa tombol hapus/input, lampiran asli tidak disentuh.
    assert.equal(
      sandbox.__mhReplaceAttachment(0, Buffer.from("x").toString("base64"), "image/jpeg", "crop.jpg"),
      "no_input");
    ok("crop thumbnail: deteksi typing box, avatar/gambar chat aman, gagal tanpa merusak");
  }

  // --- crop chip native + ganti lampiran terverifikasi (deep research) ---
  {
    const hubKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const mainKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    // Jalur utama native: chooser tertangkap -> salinan cache -> chip.
    assert.ok(mainKt.includes("maybeStartCropChip"), "chip crop dari file chooser");
    assert.ok(mainKt.includes("crop-pending"), "salinan cache gambar pending");
    assert.ok(mainKt.includes("onCropChipClicked"), "tap chip membuka crop");
    assert.ok(mainKt.includes("pollPendingCrop"), "lifecycle chip dipoll");
    assert.ok(mainKt.includes("lampiran terkirim/dihapus"), "chip hilang saat terkirim/dihapus");
    assert.ok(mainKt.includes("uris.size != 1"), "multi-file tidak diganggu chip");
    // Foto kamera resolusi penuh dinormalkan sebelum ke WebView agar
    // upload tidak menggantung "sending" sampai error; galeri utuh.
    assert.ok(mainKt.includes("normalizeCameraPhoto"), "normalisasi foto kamera ada");
    assert.ok(mainKt.includes("maxSide <= 2048 && file.length() <= 1_500_000L"),
      "foto kamera kecil tidak disentuh");
    assert.ok(mainKt.includes("picked == listOf(camUri)"),
      "hanya hasil kamera yang dinormalkan, bukan galeri");
    assert.ok(mainKt.includes("CompressFormat.JPEG, 85"),
      "hasil normalisasi JPEG q85 sisi maks 2048");
    assert.ok(hubKt.includes("__mhAttachmentCount"), "hitung lampiran untuk chip");
    // Chip tidak boleh mengganggu ngetik: jauh dari typing box/keyboard,
    // tidak mencuri fokus, hierarki view tidak disentuh tiap poll.
    assert.ok(mainKt.includes("Gravity.CENTER_VERTICAL or Gravity.START"),
      "chip di tepi kiri tengah, bukan di atas typing box");
    assert.ok(!mainKt.includes("bottomMargin = dp(208)"),
      "posisi bawah lama yang menutupi typing box sudah hilang");
    assert.ok(mainKt.includes("isFocusable = false") &&
      mainKt.includes("isFocusableInTouchMode = false"),
      "chip tidak mencuri fokus textarea");
    assert.ok(mainKt.includes("cropChip.visibility != target"),
      "bringChildToFront hanya saat visibilitas berubah");
    assert.ok(hubKt.includes("__mhCropBegin") && hubKt.includes("__mhCropChunk"),
      "bytes hasil crop chunked");
    assert.ok(hubKt.includes("cropReplaceResult"), "hasil ganti lampiran via token");
    // Urutan terverifikasi di struktur composer nyata: 1 -> Remove -> 0
    // -> pasang hasil crop -> 1, hasil ok. Gagal pasang -> asli dipulihkan.
    const m = hubKt.match(/private val CROP_JS = """([\s\S]*?)"""\.trimIndent\(\)/);
    assert.ok(m, "CROP_JS ditemukan");
    async function runReplace(failFirstAdd) {
      const state = { count: 1, adds: 0 };
      const sent = [];
      const removeBtn = { tagName: "BUTTON", parentElement: null, closest: () => null,
        getAttribute: (k) => (k === "aria-label" ? "Remove attachment" : null), textContent: "",
        querySelector: () => null, querySelectorAll: () => [],
        getBoundingClientRect: () => ({ top: 705, left: 116, right: 136, bottom: 725, width: 20, height: 20 }),
        click: () => { state.count = 0; } };
      const composer = { tagName: "DIV", parentElement: null, closest: () => null,
        getAttribute: (k) => (k === "role" ? "button" : null),
        textContent: "Remove attachment Message",
        getBoundingClientRect: () => ({ top: 686, left: 12, right: 399, bottom: 844, width: 387, height: 158 }),
        querySelector: (sel) => (sel.includes("textarea") ? {} : null),
        querySelectorAll: (sel) => (sel.includes("button") ? [removeBtn] : []) };
      removeBtn.parentElement = composer;
      const thumb = { tagName: "IMG", src: "blob:https://muse.ai/x",
        currentSrc: "blob:https://muse.ai/x", parentElement: composer, closest: () => null,
        getBoundingClientRect: () => ({ top: 700, left: 20, right: 84, bottom: 764, width: 64, height: 64 }) };
      const input = { tagName: "INPUT", files: null,
        getAttribute: (k) => (k === "accept" ? "image/*" : null),
        dispatchEvent: (e) => { if (e && e.type === "change") { state.adds++;
          if (!(failFirstAdd && state.adds === 1)) state.count = 1; } return true; } };
      class FakeFile { constructor(parts, name, opts) { this.name = name; this.type = opts && opts.type; } }
      class FakeDT { constructor() { this.items = { add: (f) => { this._f = f; } }; }
        get files() { return [this._f]; } }
      const sandbox = {
        location: { hostname: "muse.ai" }, innerHeight: 800,
        document: {
          addEventListener: () => {},
          querySelectorAll: (sel) => sel === "img" ? Array(state.count).fill(thumb)
            : sel.includes("input") ? [input]
            : sel.includes("button") ? [removeBtn] : [],
          elementFromPoint: () => composer,
        },
        fetch: () => Promise.resolve({ blob: () => Promise.resolve(
          { type: "image/png", arrayBuffer: () => Promise.resolve(new ArrayBuffer(3)) }) }),
        MuseToolsNative: { postMessage: (j) => sent.push(JSON.parse(j)) },
        console, setTimeout, Promise, Array, RegExp, Error, Date, Uint8Array,
        File: FakeFile, DataTransfer: FakeDT, Event: class { constructor(t) { this.type = t; } },
        atob: (x) => Buffer.from(x, "base64").toString("binary"),
        btoa: (x) => Buffer.from(x, "binary").toString("base64"),
      };
      sandbox.window = sandbox;
      vm.createContext(sandbox);
      vm.runInContext(m[1], sandbox);
      assert.equal(sandbox.__mhAttachmentCount(), 1, "hitung lampiran pending = 1");
      assert.equal(sandbox.__mhCropBegin("tok1"), "ok");
      const b64 = Buffer.from("cropped-bytes").toString("base64");
      assert.equal(sandbox.__mhCropChunk(0, b64.slice(0, 8)), "ok");
      assert.equal(sandbox.__mhCropChunk(1, b64.slice(8)), "ok");
      assert.equal(sandbox.__mhCropRun("tok1", "image/jpeg", "crop.jpg"), "running");
      await new Promise((r) => setTimeout(r, failFirstAdd ? 8000 : 900));
      const result = sent.find((o) => o.t === "cropReplaceResult");
      assert.ok(result, "hasil ganti lampiran terkirim ke native");
      assert.equal(state.count, 1, "lampiran kembali 1 setelah ganti");
      return result.status;
    }
    assert.equal(await runReplace(false), "ok", "ganti terverifikasi 1->0->1 ok");
    assert.equal(await runReplace(true), "restored", "gagal pasang crop -> asli dipulihkan");
    ok("crop chip native: lifecycle, chunked, ganti terverifikasi + pulihkan asli");
  }

  // --- tema mengikuti chat ---
  {
    const hubKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const mainKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    assert.ok(hubKt.includes("chatTheme"), "deteksi tema chat ada");
    assert.ok(mainKt.includes("chatDarkOverride"), "override tema chat ada");
    assert.ok(mainKt.includes("applyChatTheme(Hub.chatThemes[id])"), "pindah slot terapkan tema slot itu");
    const m = hubKt.match(/private val THEME_JS = """([\s\S]*?)"""\.trimIndent\(\)/);
    assert.ok(m, "THEME_JS ditemukan");
    function runTheme(className, bg) {
      const sent = [];
      const sandbox = {
        location: { hostname: "muse.ai" },
        innerWidth: 400, innerHeight: 800,
        document: {
          documentElement: { className, getAttribute: () => null },
          body: { className: "", getAttribute: () => null },
          querySelector: () => null,
          elementFromPoint: () => ({ parentElement: null }),
        },
        getComputedStyle: () => ({ colorScheme: "", backgroundColor: bg }),
        MuseToolsNative: { postMessage: (d) => sent.push(JSON.parse(d)) },
        setInterval: () => {}, setTimeout: () => {}, MutationObserver: class { observe() {} },
        console,
      };
      sandbox.window = sandbox;
      vm.createContext(sandbox);
      vm.runInContext(m[1], sandbox);
      return sent;
    }
    assert.equal(runTheme("dark", "rgb(255,255,255)")[0].dark, true);
    assert.equal(runTheme("", "rgb(17,19,24)")[0].dark, true, "latar gelap terdeteksi");
    assert.equal(runTheme("", "rgb(255,255,255)")[0].dark, false, "latar terang terdeteksi");
    assert.equal(runTheme("", "rgba(0,0,0,0)").length, 0, "tidak andal = diam, fallback sistem");
    // Chat gelap nyata: body transparan, latar gelap di elemen halaman.
    assert.equal(runTheme("", "rgb(24,24,27)")[0].dark, true, "sampling titik chat gelap");
    assert.ok(mainKt.includes("window.navigationBarColor = bg"), "bar bawah ikut tema chat");
    assert.ok(mainKt.includes("setStroke(if (sel) dp(2) else 0, textMain)"),
      "ring slot aktif putih di dark, gelap di light");
    assert.ok(hubKt.includes("refreshChatHelpers"), "pindah slot cek ulang tema");
    ok("tema chat: kelas dark + luminansi latar, gagal deteksi fallback sistem");
  }

  // Tutup otomatis jendela kerja 20 menit + pin agent/user.
  {
    const remoteKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/RemoteControl.kt", import.meta.url), "utf8");
    const hubKt2 = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const mainKt2 = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    assert.ok(remoteKt.includes("WORK_AUTO_CLOSE_MS = 20 * 60_000L"), "timer 20 menit");
    for (const guard of [
      "isWorkPinned(accountId)", "workAccounts.values.contains(accountId)",
      "pausedAgents.values.contains(accountId)",
      "Hub.workBrowserVisibleAccountId == accountId",
      "pendingPaymentApproval?.accountId == accountId",
      "armedUploads.containsKey(accountId)",
      'it.status == "pending" || it.status == "running"',
    ]) assert.ok(remoteKt.includes(guard), `penghalang tutup: ${guard}`);
    assert.ok(remoteKt.includes('"pin_work" -> pinWork(agent, args, pin = true)'));
    assert.ok(remoteKt.includes("agent hanya bisa pin slot kerjanya sendiri"),
      "pin tidak bocor antar slot");
    assert.ok(remoteKt.includes('setOf("status", "list_accounts", "release", "pin_work", "unpin_work",'),
      "pin/unpin boleh selama pause");
    assert.ok(remoteKt.includes('"specialist_status", "specialist_report", "specialist_stop",'),
      "status/laporan/stop/wait spesialis boleh selama pause, langkah/rencana tidak");
    assert.ok(hubKt2.includes("fun closeWorkView(id: Int): Boolean"), "Hub bisa tutup jendela kerja saja");
    assert.ok(mainKt2.includes("toggleUserWorkPin"), "tekan lama globe pin manual");
    assert.ok(COMMANDS.includes("pin_work") && COMMANDS.includes("unpin_work"));
    ok("tutup otomatis 20 menit: timer, penghalang, pin agent/user");
  }

  // --- ketik-untuk-fokus: ketikan pertama masuk composer ---
  {
    const hubKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const mainKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    const m = hubKt.match(/private val TYPE_TO_FOCUS_JS = """([\s\S]*?)"""\.trimIndent\(\)/);
    assert.ok(m, "TYPE_TO_FOCUS_JS ditemukan");
    assert.ok(!m[1].includes("setInterval"), "tanpa polling: ringan");
    assert.ok(hubKt.includes("window.__mhAllowFocus"), "focus guard memberi izin fokus ketikan");
    assert.ok(mainKt.includes("override fun dispatchKeyEvent"), "keyboard fisik ditangkap native");
    assert.ok(mainKt.includes("viewingWorkId == -1"), "browser kerja tidak dicuri ketikannya");
    assert.ok(!mainKt.includes("showSoftInput"), "keyboard tidak dimunculkan sendiri");

    function runType({ activeTag = "BODY", modal = false, withComposer = true } = {}) {
      const listeners = {};
      const composer = {
        tagName: "TEXTAREA", value: "halo", selectionStart: 4, selectionEnd: 4,
        disabled: false, readOnly: false, nodeType: 1,
        getBoundingClientRect: () => ({ width: 320, height: 44, bottom: 760 }),
        getAttribute: () => null,
        focus() { sandbox.document.activeElement = composer; },
        setSelectionRange(a) { composer.selectionStart = a; },
        dispatchEvent() { return true; },
      };
      const active = { tagName: activeTag, nodeType: 1, type: "text",
        getAttribute: () => null, isContentEditable: false };
      const sandbox = {
        location: { hostname: "muse.ai" },
        document: {
          activeElement: active,
          querySelectorAll: (sel) => {
            if (sel.includes("dialog")) return modal
              ? [{ getBoundingClientRect: () => ({ width: 300, height: 200 }) }] : [];
            return withComposer ? [composer] : [];
          },
          execCommand: () => false,
        },
        InputEvent: class { constructor(type, opts) { this.type = type; Object.assign(this, opts); } },
        console,
      };
      sandbox.window = sandbox;
      sandbox.addEventListener = (type, fn) => { listeners[type] = fn; };
      vm.createContext(sandbox);
      vm.runInContext(m[1], sandbox);
      return { sandbox, composer, listeners };
    }

    // Ketikan pertama: composer belum fokus -> fokus + karakter masuk.
    const a = runType();
    assert.equal(a.sandbox.__mhTypeFirst("!"), "ok");
    assert.equal(a.composer.value, "halo!", "karakter pertama tidak hilang");
    assert.equal(a.sandbox.document.activeElement, a.composer, "composer jadi fokus");
    // Input lain sedang fokus: tidak dicuri.
    const b = runType({ activeTag: "INPUT" });
    assert.equal(b.sandbox.__mhTypeFirst("x"), "skip");
    assert.equal(b.composer.value, "halo");
    // Dialog modal terbuka: tidak dicuri.
    const c = runType({ modal: true });
    assert.equal(c.sandbox.__mhTypeFirst("x"), "skip");
    // Composer tidak ditemukan: gagal aman, tidak melempar.
    const d = runType({ withComposer: false });
    assert.equal(d.sandbox.__mhTypeFirst("x"), "no_composer");
    // shouldCapture: hanya karakter tercetak tanpa modifier.
    const e = runType();
    const sc = e.sandbox.__mhTypeTest.shouldCapture;
    assert.equal(sc({ key: "a" }), true);
    assert.equal(sc({ key: "a", ctrlKey: true }), false);
    assert.equal(sc({ key: "Enter" }), false);
    assert.equal(sc({ key: "a", isComposing: true }), false);
    // Skenario Jasa: ngetik di slot -> pindah slot (approval) -> balik,
    // keyboard masih terbuka tapi composer blur. Refocus memulihkan
    // kursor, lalu karakter pertama masuk. Dialog/input lain: skip.
    assert.ok(mainKt.includes("imeVisibleNow()") && mainKt.includes("Hub.refocusComposer(id)"),
      "balik slot + keyboard terbuka -> refocus composer");
    assert.ok(hubKt.includes("fun refocusComposer"), "Hub refocusComposer ada");
    const f = runType();
    f.sandbox.document.activeElement = f.composer;
    f.sandbox.document.activeElement = { tagName: "BODY", nodeType: 1, getAttribute: () => null };
    assert.equal(f.sandbox.__mhRefocusComposer(), "ok", "refocus setelah balik slot");
    assert.equal(f.sandbox.document.activeElement, f.composer, "kursor aktif lagi");
    assert.equal(runType({ modal: true }).sandbox.__mhRefocusComposer(), "skip",
      "dialog modal tidak dicuri fokusnya");
    assert.equal(runType({ activeTag: "INPUT" }).sandbox.__mhRefocusComposer(), "skip",
      "input lain fokus tidak dicuri");
    ok("ketik-untuk-fokus: karakter pertama masuk, dialog/input lain aman, tanpa polling");
  }


  // --- ACL slot + elText sensitif + guard pembayaran (Batch 1) ---
  {
    const remoteKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/RemoteControl.kt", import.meta.url), "utf8");
    const mainKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt", import.meta.url), "utf8");
    // ACL: penetapan persisten, migrasi nama dikenal, prompt pertama kali,
    // snapshot/status/popup hanya slot sendiri, slot user tidak bocor.
    for (const needle of [
      '"milo" to 1, "piw" to 2, "teddy" to 3, "abeng" to 4, "bodhi" to 5',
      "checkSlotAcl(agent, accountId, deadline)",
      "checkSlotAcl(agent, onlyAccount, deadline)",
      "Hub.accounts.filter { it.id == assigned }",
      '.put("assignedSlot", resolveAssignedSlot(agent) ?: JSONObject.NULL)',
      "slot_unassigned:", "fun setAgentSlot(agentId: String, slot: Int)",
      "remote_last_work_", 'payload.put("approvedToken", token)',
      "approval_stale:",
    ]) assert.ok(remoteKt.includes(needle), `ACL/guard native: ${needle}`);
    assert.ok(!remoteKt.includes('"visibleAccountId"'),
      "slot yang dilihat user tidak dikirim ke agent");
    assert.ok(!remoteKt.includes('"currentAccountId"'),
      "slot aktif user tidak dikirim ke agent");
    for (const needle of [
      "showSlotAssignDialog", "showAgentSlotPicker", "onSlotAssignRequest",
      "RemoteControl.setAgentSlot(agentId, slot)",
    ]) assert.ok(mainKt.includes(needle), `UI slot: ${needle}`);
    // Izin Shopee per agent: Milo ter-pin, Bodhi slot 5 lewat dialog
    // sekali di HP, izin terikat agentId dan persisten, lain diblokir.
    for (const needle of [
      "SHOPEE_GRANT_SLOT = 5", "fun setAgentShopee(agentId: String, allowed: Boolean)",
      "agent.shopeeAllowed && resolveAssignedSlot(agent) == accountId",
      'optBoolean("shopee", false)', 'put("shopee", true)',
      "requireShopee(agent, t.accountId, deadline)",
      "onShopeeGrantRequest", "agentFingerprint(agent.signPub, agent.encPub)",
    ]) assert.ok(remoteKt.includes(needle), `izin Shopee native: ${needle}`);
    for (const needle of [
      "showShopeeGrantDialog", "onShopeeGrantRequest",
      "RemoteControl.setAgentShopee(agent.agentId, now)",
      "RemoteControl.revokeAgent(agent.agentId)",
    ]) assert.ok(mainKt.includes(needle), `UI izin Shopee: ${needle}`);

    // Guard JS persis dari RemoteControl.kt di DOM palsu minimal.
    const guardJs = extractBetween(
      "// PAY_SENSITIVE_GUARD_BEGIN", "// PAY_SENSITIVE_GUARD_END");
    function fakeEl(o = {}) {
      const el = {
        tagName: o.tag || "BUTTON", type: o.type || "", value: o.value || "",
        name: o.name || "", id: o.id || "", className: o.cls || "",
        form: o.form || null, children: o.children || [], removed: false,
        href: (o.attrs && o.attrs.href) || "",
        _attrs: o.attrs || {}, _text: o.text || "",
        getAttribute(k) { return k in this._attrs ? this._attrs[k] : null; },
        closest(sel) {
          if (sel === "form") return this.form;
          if (sel.includes("a[href]")) return this._attrs.href ? this : null;
          return null;
        },
        contains(other) { return other === this || this.children.includes(other); },
        querySelector(sel) {
          return this.children.find((c) => sel.includes("img")
            ? c.tagName === "IMG"
            : ["INPUT", "TEXTAREA", "SELECT"].includes(c.tagName)) || null;
        },
        querySelectorAll(sel) {
          return this.children.filter((c) => sel === "input"
            ? c.tagName === "INPUT"
            : ["INPUT", "TEXTAREA", "SELECT"].includes(c.tagName));
        },
        cloneNode() {
          const kids = this.children.map((c) => fakeEl({
            tag: c.tagName, type: c.type, value: c.value, name: c.name,
            id: c.id, attrs: c._attrs, text: c._text,
          }));
          const copy = fakeEl({ tag: this.tagName, text: this._text, children: kids });
          kids.forEach((k) => { k.remove = () => { k.removed = true; }; });
          return copy;
        },
        remove() { this.removed = true; },
      };
      Object.defineProperty(el, "innerText", {
        get() {
          return [this._text, ...this.children.filter((c) => !c.removed)
            .map((c) => c.value || c._text)].filter(Boolean).join(" ");
        },
      });
      Object.defineProperty(el, "textContent", { get() { return this.innerText; } });
      return el;
    }
    const sandbox = {
      A: { cmd: "click", allowShopee: false },
      window: {}, location: { href: "https://contoh.test/checkout" },
      clean: fakeClean, URL, console, Date, Math,
    };
    sandbox.window = sandbox;
    vm.createContext(sandbox);
    const guard = vm.runInContext(
      `${guardJs}\n({ elText, safeText, isSensitiveField, payLabelReason,
        guardClickable, guardFill, consumePayApproval })`, sandbox);

    // elText tidak pernah mengembalikan value field isian.
    assert.equal(guard.elText(fakeEl({ tag: "INPUT", type: "password", value: "rahasia123" })), "");
    assert.equal(guard.elText(fakeEl({
      tag: "INPUT", type: "text", name: "otp", value: "123456",
      attrs: { placeholder: "Kode OTP" },
    })), "Kode OTP");
    assert.equal(guard.elText(fakeEl({ tag: "INPUT", type: "text", value: "isi bebas" })), "");
    assert.equal(guard.elText(fakeEl({ tag: "TEXTAREA", name: "pin", value: "9999" })), "");
    assert.equal(guard.elText(fakeEl({ tag: "SELECT", value: "terpilih" })), "");
    // Value tombol tetap label (perlu untuk guard + semantik).
    assert.equal(guard.elText(fakeEl({ tag: "INPUT", type: "submit", value: "Bayar" })), "Bayar");
    // Kontainer berisi field sensitif: value tidak ikut teks kontainer.
    const otpField = fakeEl({ tag: "INPUT", type: "text", name: "otp", value: "654321" });
    const wrap = fakeEl({ tag: "DIV", text: "Masukkan kode", children: [otpField] });
    assert.ok(!guard.elText(wrap).includes("654321"), "OTP tidak bocor lewat kontainer");
    assert.ok(guard.elText(wrap).includes("Masukkan kode"));
    assert.equal(guard.isSensitiveField(fakeEl({
      tag: "INPUT", attrs: { autocomplete: "one-time-code" } })), true);
    assert.equal(guard.isSensitiveField(fakeEl({
      tag: "INPUT", attrs: { autocomplete: "cc-number" } })), true);
    assert.equal(guard.isSensitiveField(fakeEl({ tag: "INPUT", name: "email" })), false);
    const otpBox = fakeEl({ tag: "DIV", text: "135790", attrs: { "aria-label": "Kode OTP" } });
    otpBox.isContentEditable = true;
    assert.equal(guard.elText(otpBox), "Kode OTP", "isi kotak OTP contenteditable tidak bocor");

    // Label pembayaran diperluas; halaman informasi tidak kena.
    for (const label of ["Bayar", "Bayar Rp50.000", "Beli Sekarang",
      "Lanjut Pembayaran", "Lanjut ke pembayaran", "Checkout", "Pay now"]) {
      assert.ok(guard.payLabelReason(label), `label wajib approval: ${label}`);
    }
    for (const label of ["Metode pembayaran", "Cara bayar", "Lanjut", "Kembali", ""]) {
      assert.equal(guard.payLabelReason(label), null, `label bebas: ${label}`);
    }
    const tokenOf = (err) => {
      const m = String(err).match(/\[mhpay:([A-Za-z0-9_-]+)\]/);
      assert.ok(m, `approval_required bertoken: ${err}`);
      return m[1];
    };
    // Tombol teks, tombol ikon, submit generik di form pembayaran.
    assert.ok(tokenOf(guard.guardClickable(fakeEl({ text: "Bayar" }))));
    assert.ok(tokenOf(guard.guardClickable(fakeEl({ cls: "btn-pay-now" }))));
    assert.ok(tokenOf(guard.guardClickable(fakeEl({ attrs: { "data-testid": "checkout-btn" } }))));
    const payForm = fakeEl({ tag: "FORM", text: "Pembayaran Total Rp50.000" });
    const genericSubmit = fakeEl({ text: "Lanjut", form: payForm });
    payForm.children = [genericSubmit];
    assert.ok(tokenOf(guard.guardClickable(genericSubmit)),
      "submit generik form pembayaran wajib approval");
    const loginForm = fakeEl({ tag: "FORM", text: "Masuk Email Kata sandi" });
    assert.equal(guard.guardClickable(fakeEl({ text: "Lanjut", form: loginForm })), null);
    assert.equal(guard.guardClickable(fakeEl({ text: "Lanjut" })), null);
    assert.match(guard.guardClickable(fakeEl({
      tag: "A", text: "Buka", attrs: { href: "https://shopee.co.id/x" },
    })), /forbidden: tautan ke domain Shopee/);

    // Anti-TOCTOU: token hanya untuk elemen+label+URL persis, sekali pakai.
    const payBtn = fakeEl({ text: "Bayar Rp50.000" });
    const token = tokenOf(guard.guardClickable(payBtn));
    sandbox.A.approvedToken = token;
    assert.equal(guard.guardClickable(payBtn), null, "elemen persis lolos");
    payBtn._text = "Bayar Rp60.000";
    assert.ok(tokenOf(guard.guardClickable(payBtn)),
      "label berubah setelah approval = approval batal");
    payBtn._text = "Bayar Rp50.000";
    const token2 = tokenOf(guard.guardClickable(payBtn));
    sandbox.A.approvedToken = token2;
    assert.ok(tokenOf(guard.guardClickable(fakeEl({ text: "Bayar Rp50.000" }))),
      "elemen lain label sama tidak ikut ter-approve");
    sandbox.A.approvedToken = tokenOf(guard.guardClickable(payBtn));
    guard.consumePayApproval();
    assert.ok(tokenOf(guard.guardClickable(payBtn)), "token sekali pakai");
    sandbox.A.approvedToken = tokenOf(guard.guardClickable(payBtn));
    sandbox.location.href = "https://contoh.test/lain";
    assert.ok(tokenOf(guard.guardClickable(payBtn)), "URL berubah = approval batal");
    sandbox.location.href = "https://contoh.test/checkout";
    delete sandbox.A.approvedToken;

    // Isi kartu / submit form pembayaran satu approval; password bebas.
    sandbox.A.cmd = "type";
    assert.ok(tokenOf(guard.guardFill(fakeEl({
      tag: "INPUT", attrs: { autocomplete: "cc-number" } }), false)));
    assert.ok(tokenOf(guard.guardFill(fakeEl({
      tag: "INPUT", name: "alamat", form: payForm }), true)),
      "submit generik form pembayaran via type wajib approval");
    assert.equal(guard.guardFill(fakeEl({
      tag: "INPUT", name: "alamat", form: payForm }), false), null);
    assert.equal(guard.guardFill(fakeEl({
      tag: "INPUT", type: "password", form: loginForm }), true), null,
      "password di form login tetap bebas diisi+submit");
    ok("ACL slot, elText sensitif, guard bayar ikon/submit, token anti-TOCTOU");
  }


  // Agen kecil 1.4: induk -> agen kecilnya, format tugas/aksi tanpa
  // batasan spesialis (semua diatur induk), isolasi antar induk.
  for (const c of ["specialist_start", "specialist_plan",
      "specialist_wait", "specialist_step",
      "specialist_status", "specialist_report", "specialist_resume",
      "specialist_stop"]) {
    assert.ok(COMMANDS.includes(c), `COMMANDS harus memuat ${c}`);
  }
  const task = validateSpecialistTask({
    goal: "masukkan ke keranjang dari toko haven.store: breadboard 830, " +
      "jumper dupont. Jangan checkout.",
    constraints: ["toko haven.store", "jangan checkout", ""],
    stopConditions: ["captcha"],
    snapshotLimit: 250,
    startUrl: "https://haven.store",
  });
  assert.equal("brain" in task, false,
    "tidak ada pilihan model/API key; otak mandiri = Muse slot itu");
  assert.equal("mode" in task, false,
    "tanpa mode: app memakai mandiri (otak lokal slot) sebagai bawaan");
  assert.equal("maxSteps" in task, false,
    "maxSteps hanya bila induk memasangnya sendiri");
  const autonomous = validateSpecialistTask({
    goal: "cek keranjang", maxSteps: 25,
    decisionTimeoutMs: 120_000, repeatLimit: 2, brainRotateSteps: 8,
    brainBusyWaitMs: 90_000,
    snapshotLimit: 50,
  });
  assert.equal(autonomous.maxSteps, 25);
  assert.equal(autonomous.decisionTimeoutMs, 120_000);
  assert.equal(autonomous.repeatLimit, 2);
  assert.equal(autonomous.brainRotateSteps, 8,
    "rotasi side-chat otak diatur induk");
  assert.equal(autonomous.brainBusyWaitMs, 90_000,
    "menunggu otak idle diatur induk, bukan fatal brain_busy");
  assert.equal(validateSpecialistTask(
    { goal: "x", brainRotateSteps: 0 }).brainRotateSteps, 0,
    "brainRotateSteps 0 = tidak pernah rotasi");
  assert.equal(validateSpecialistTask(
    { goal: "x", mode: "induk" }).mode, "parent",
    "mode lama induk tetap kompatibel");
  assert.throws(() => validateSpecialistTask(
    { goal: "x", maxSteps: 0 }), /maxSteps/);
  assert.throws(() => validateSpecialistTask(
    { goal: "x", decisionTimeoutMs: 5 }), /decisionTimeoutMs/);
  assert.throws(() => validateSpecialistTask(
    { goal: "x", repeatLimit: 99 }), /repeatLimit/);
  assert.throws(() => validateSpecialistTask(
    { goal: "x", brainRotateSteps: 101 }), /brainRotateSteps/);
  assert.throws(() => validateSpecialistTask(
    { goal: "x", brainBusyWaitMs: -1 }), /brainBusyWaitMs/);
  assert.throws(() => validateSpecialistTask(
    { goal: "x", mode: "gemini" }), /tidak dikenal/);
  assert.equal(task.snapshotLimit, 250, "ukuran snapshot diatur induk");
  assert.deepEqual(task.constraints, ["toko haven.store", "jangan checkout"]);
  assert.throws(() => validateSpecialistTask({}), /goal/);
  assert.ok(SPECIALIST_ACTIONS.includes("semantic_act"));
  assert.ok(SPECIALIST_ACTIONS.includes("bulk_act"));
  assert.equal(validateSpecialistAction(
    { type: "bulk_act", action: "check", role: "checkbox", maxItems: 999 }
  ).maxItems, 200, "bulk maxItems di-clamp 1..200");
  assert.throws(() => validateSpecialistAction(
    { type: "bulk_act", action: "click" }), /butuh name/,
    "bulk click tanpa name ditolak");
  assert.throws(() => validateSpecialistAction(
    { type: "bulk_act", action: "fill" }), /check\/uncheck\/click/);
  assert.equal(validateSpecialistAction({ type: "SCROLL", dy: 600 }).type, "scroll");
  assert.equal(validateSpecialistAction(
    { type: "semantic_act", target: "popup", action: "click", role: "button", name: "Tutup" }
  ).target, "popup", "popup tak terduga bisa ditangani di target popup");
  assert.throws(() => validateSpecialistAction({ type: "checkout" }), /tidak dikenal/);
  // Aksi menyentuh checkout/password/OTP/captcha tidak diblokir
  // modul spesialis; induk yang mengatur, kendali user (approval
  // pembayaran di HP) yang tetap menegakkan persetujuan.
  for (const name of ["Checkout", "Password", "OTP", "reCAPTCHA"]) {
    assert.equal(validateSpecialistAction(
      { type: "semantic_act", action: "click", name }).name, name);
  }
  assert.equal(validateSpecialistAction(
    { type: "scroll", dy: 5000 }).dy, 5000,
    "scroll persis keputusan induk, tanpa potongan paksa app");
  assert.equal(validateSpecialistAction(
    { type: "click", text: "Lanjut", delayMs: 250 }).delayMs, 250,
    "jeda hanya bila induk memintanya lewat delayMs");
  ok("agen kecil: tugas induk, tanpa batasan spesialis sendiri");

  // Penamaan + isolasi antar agen kecil dan alur induk->tugas->laporan:
  // Bodhi kecil hanya milik Bodhi, Milo kecil hanya milik Milo.
  assert.equal(childNameFor("Bodhi"), "Bodhi kecil");
  assert.equal(childNameFor("Milo"), "Milo kecil");
  const bodhiState = {
    taskId: "spec-b", childName: "Bodhi kecil",
    parentAgentId: "bodhi-id", parentAgentName: "Bodhi",
    accountId: 5, mode: "autonomous", brain: "otak_lokal_slot",
    status: "done",
    report: { summary: "keranjang terisi", evidence: { items: 2 } },
  };
  const miloState = {
    taskId: "spec-m", childName: "Milo kecil",
    parentAgentId: "milo-id", parentAgentName: "Milo",
    accountId: 1, mode: "autonomous", brain: "otak_lokal_slot",
    status: "running",
  };
  assert.equal(assertOwnSpecialistTask(bodhiState, "bodhi-id"), bodhiState);
  assert.equal(assertOwnSpecialistTask(miloState, "milo-id"), miloState);
  assert.throws(() => assertOwnSpecialistTask(bodhiState, "milo-id"),
    /milik induk lain/, "Milo tidak boleh membaca tugas Bodhi kecil");
  assert.throws(() => assertOwnSpecialistTask(miloState, "bodhi-id"),
    /milik induk lain/, "Bodhi tidak boleh membaca tugas Milo kecil");
  assert.equal(bodhiState.report.summary, "keranjang terisi");
  ok("isolasi agen kecil per induk + laporan kembali ke induk pemilik");

  // Rencana lokal multi-langkah: induk menyusun sekali, agen kecil
  // mengeksekusi lokal dari DOM; eskalasi hanya di luar rencana.
  {
    const plan = validateSpecialistPlan({
      steps: [
        { forEach: { items: ["breadboard 830", "jumper dupont"] },
          do: [
            { do: { type: "navigate",
                    url: "https://haven.store/search?q={{item}}" } },
            { waitFor: { element: { role: "button", name: "Add to cart" } },
              timeoutMs: 20000 },
            { if: { price: { element: { context: "{{item}}" }, lt: 50000 } },
              then: [{ do: { type: "semantic_act", action: "click",
                              role: "button", name: "Add to cart",
                              context: "{{item}}" } }],
              else: [{ escalate: { reason: "harga di atas batas induk" } }] },
          ] },
        { while: { dialog: true },
          do: [{ do: { type: "semantic_act", action: "click",
                        role: "button", name: "Tutup" } }] },
        { do: { type: "navigate", url: "https://haven.store/cart" } },
        { collect: { key: "total", from: "text",
                     pattern: "Total[^0-9]*([0-9.,]+)" } },
      ],
      evidence: [{ key: "urlAkhir", from: "url" }],
      onComplete: "done",
      summary: "keranjang terisi, jangan checkout",
    });
    assert.equal(plan.steps.length, 4);
    assert.equal(plan.onComplete, "done");
    assert.throws(() => validateSpecialistPlan({}), /steps/);
    assert.throws(() => validateSpecialistPlan({
      steps: [{ lompat: {} }] }), /tidak dikenal/);
    assert.throws(() => validateSpecialistPlan({
      steps: [{ if: { warna: "merah" }, then: [] }] }), /tidak dikenal/);
    assert.throws(() => validatePlanCondition({}), /tidak dikenal/);
    // Rencana bisa ikut specialist_start sekali kirim.
    const taskWithPlan = validateSpecialistTask({
      goal: "keranjang haven.store, jangan checkout", plan });
    assert.equal(taskWithPlan.plan.steps.length, 4);

    // Kondisi atas snapshot DOM lokal: elemen, harga, dialog, popup,
    // teks, url, count, all/any/not.
    const snapCart = {
      url: "https://haven.store/search?q=breadboard",
      title: "Search breadboard",
      dialogPresent: false,
      popups: [],
      elements: [
        { role: "button", name: "Add to cart", enabled: true,
          context: "breadboard 830 Rp25.000" },
        { role: "link", name: "Keranjang", context: "2 item" },
      ],
    };
    assert.equal(evaluatePlanCondition(
      { element: { role: "button", name: "Add to cart" } }, snapCart), true);
    assert.equal(evaluatePlanCondition(
      { element: { role: "button", name: "Checkout" } }, snapCart), false);
    assert.equal(evaluatePlanCondition(
      { price: { element: { context: "breadboard" }, lt: 50000 } },
      snapCart), true, "harga Rp25.000 di bawah batas induk");
    assert.equal(evaluatePlanCondition(
      { price: { element: { context: "breadboard" }, lt: 10000 } },
      snapCart), false, "cabang else/eskalasi bila harga lewat batas");
    assert.equal(planParseNumber("Rp1.250.000"), 1250000);
    assert.equal(evaluatePlanCondition(
      { all: [{ urlContains: "haven.store" },
              { not: { dialog: true } },
              { count: { element: { role: "button" }, atLeast: 1 } }] },
      snapCart), true);
    assert.equal(evaluatePlanCondition(
      { any: [{ textContains: "stok habis" }, { popup: true }] },
      snapCart), false);
    const snapDialog = { ...snapCart, dialogPresent: true,
      popups: [{ index: 0 }] };
    assert.equal(evaluatePlanCondition({ dialog: true }, snapDialog), true);
    assert.equal(evaluatePlanCondition({ popup: true }, snapDialog), true);

    // Simulasi alur rencana lokal: forEach dua item jalan tanpa
    // keputusan induk per langkah; item kedua harga lewat batas ->
    // cabang eskalasi (induk baru dipanggil di titik itu).
    const snapsByItem = {
      "breadboard 830": snapCart,
      "jumper dupont": {
        ...snapCart,
        elements: [{ role: "button", name: "Add to cart", enabled: true,
                     context: "jumper dupont Rp75.000" }],
      },
    };
    const localActions = [];
    let escalated = null;
    for (const item of plan.steps[0].forEach.items) {
      const snap = snapsByItem[item];
      const priceCond = JSON.parse(JSON.stringify(
        plan.steps[0].do[2].if).replaceAll("{{item}}", item));
      if (evaluatePlanCondition(priceCond, snap)) {
        localActions.push(`add:${item}`);
      } else {
        escalated = plan.steps[0].do[2].else[0].escalate.reason;
      }
    }
    assert.deepEqual(localActions, ["add:breadboard 830"],
      "item dalam rencana dieksekusi lokal tanpa round-trip induk");
    assert.equal(escalated, "harga di atas batas induk",
      "di luar rencana -> eskalasi ke induk");
    ok("rencana lokal: kondisi DOM, cabang harga, forEach, eskalasi");
  }

  // Otak lokal slot: format aksi kaku, validasi snapshot, timeout,
  // anti-loop, sanitasi (accountId/token persetujuan dibuang).
  {
    const snap = {
      url: "https://haven.store/cart", title: "Keranjang",
      elements: [
        { n: 1, ref: "s1.1", role: "button", name: "Checkout",
          context: "total Rp100.000", enabled: true },
        { n: 2, ref: "s1.2", role: "textbox", name: "Cari produk",
          enabled: true },
      ],
      popupSnapshot: { elements: [
        { n: 1, ref: "p1.1", role: "button", name: "Tutup",
          enabled: true }] },
    };
    const parsed = parseBrainAction(
      "Baik.\n<<<MH_ACTION>>>\n" +
      '{"type":"semantic_act","action":"click","ref":"s1.1",' +
      '"accountId":5,"approvedToken":"x"}\n<<<END_MH_ACTION>>>');
    const clean = validateBrainAction(parsed, snap);
    assert.equal(clean.ref, "s1.1");
    assert.equal("accountId" in clean, false,
      "otak tidak bisa pindah slot lewat accountId");
    assert.equal("approvedToken" in clean, false,
      "otak tidak bisa menyuntik token approval pembayaran");
    assert.equal(parseBrainAction("klik saja tombol Checkout"), null,
      "teks bebas tanpa penanda ditolak, tidak ditebak");
    assert.equal(parseBrainAction(
      "<<<MH_ACTION>>>{rusak<<<END_MH_ACTION>>>"), null);
    assert.throws(() => validateBrainAction(
      { type: "semantic_act", action: "click", ref: "s9.9" }, snap),
      /tidak ada di snapshot/, "elemen di luar snapshot ditolak");
    assert.throws(() => validateBrainAction(
      { type: "semantic_act", action: "click", name: "Bayar" }, snap),
      /tidak ada di snapshot/);
    assert.throws(() => validateBrainAction(
      { type: "navigate", url: "javascript:alert(1)" }, snap),
      /http\/https/);
    assert.throws(() => validateBrainAction(
      { type: "navigate", url: "https://u:p@haven.store" }, snap),
      /kredensial/);
    assert.throws(() => validateBrainAction(
      { type: "checkout" }, snap), /tidak dikenal/);
    assert.equal(validateBrainAction(
      { type: "semantic_act", target: "popup", action: "click",
        ref: "p1.1" }, snap).target, "popup",
      "popup tak terduga ditangani otak dari snapshot popup");
    // Anti-loop: aksi sama = tanda tangan sama; nilai isian tidak ikut.
    const a1 = brainActionSignature(
      { type: "semantic_act", action: "fill", ref: "s1.2",
        value: "rahasia-otp-123" });
    const a2 = brainActionSignature(
      { type: "semantic_act", action: "fill", ref: "s1.2",
        value: "lain" });
    assert.ok(!a1.includes("rahasia-otp-123"),
      "nilai isian sensitif tidak masuk tanda tangan/log");
    assert.equal(a1.replace(/<\d+ char>/, "<n>"),
      a2.replace(/<\d+ char>/, "<n>"));
    // bulk_act otak: target harus ada di snapshot, click butuh name,
    // maxItems di-clamp, field asing (accountId) dibuang.
    const bulkSnap = { elements: [
      { n: 1, ref: "s1.1", role: "checkbox", name: "Pilih Semua" },
      { n: 2, ref: "s1.2", role: "button", name: "Hapus" },
    ] };
    const bulkClean = validateBrainAction(
      { type: "bulk_act", action: "click", name: "Hapus",
        confirmName: "Ya", maxItems: 999, accountId: 5 }, bulkSnap);
    assert.equal(bulkClean.maxItems, 200);
    assert.equal(bulkClean.confirmName, "Ya");
    assert.equal("accountId" in bulkClean, false);
    assert.equal(validateBrainAction(
      { type: "bulk_act", action: "check", role: "checkbox" },
      bulkSnap).action, "check");
    assert.throws(() => validateBrainAction(
      { type: "bulk_act", action: "click" }, bulkSnap), /butuh name/);
    assert.throws(() => validateBrainAction(
      { type: "bulk_act", action: "click", name: "TidakAda" },
      bulkSnap), /tidak ada di snapshot/);
    ok("otak lokal: aksi JSON kaku, validasi, anti-loop, sanitasi");
  }

  // Harness disiplin (riset browser cloud): fixture snapshot v2,
  // parser streaming, verifier doneWhen, opsi induk baru.
  {
    // Halaman besar: 300 link header/viewport + kontrol penting di
    // akhir DOM (checkbox custom Pilih Semua di sticky bar, Hapus,
    // modal). Ranking+kuota harus menyelamatkannya dari potongan.
    const pool = [];
    for (let i = 0; i < 300; i++) {
      pool.push({ role: "link", name: `Menu ${i}`, bucket: "viewport",
        enabled: true });
    }
    pool.push({ role: "checkbox", name: "Pilih Semua",
      bucket: "bottom-bar", enabled: true, checked: false });
    pool.push({ role: "button", name: "Hapus",
      bucket: "bottom-bar", enabled: true });
    pool.push({ role: "button", name: "Tutup promo",
      bucket: "modal", enabled: true });
    pool.push({ role: "checkbox", name: "Item A",
      bucket: "offscreen", enabled: true });
    const picked = rankSnapshotCandidates(pool, 50, ["keranjang", "hapus"]);
    const names = picked.map((c) => c.name);
    assert.ok(names.includes("Pilih Semua"),
      "checkbox custom sticky bar tidak terpotong urutan DOM");
    assert.ok(names.includes("Hapus"), "Hapus sticky bar masuk snapshot");
    assert.ok(names.includes("Tutup promo"), "modal diprioritaskan");
    assert.equal(picked.length, 50);
    assert.ok(picked.filter((c) => c.bucket === "viewport").length <= 50,
      "kuota bucket membatasi dominasi viewport");

    // Parser streaming: JSON lengkap sebelum penanda akhir, kurung
    // di dalam string tidak mengacaukan kedalaman.
    assert.deepEqual(
      parseBrainAction('<<<MH_ACTION>>>{"s":7,"type":"done",' +
        '"summary":"keranjang } kosong"} teks lanjutan'),
      { s: 7, type: "done", summary: "keranjang } kosong" });
    assert.equal(parseBrainAction(
      '<<<MH_ACTION>>>{"s":7,"type":"done"'), null,
      "JSON belum lengkap belum dianggap aksi");
    // Opsi verifier + batas pilihan induk.
    const vt = validateSpecialistTask({
      goal: "bersihkan keranjang",
      doneWhen: { textContains: "keranjang kosong" },
      maxInvalidDecisions: 0, maxConsecutiveFailures: 4,
    });
    assert.equal(vt.maxInvalidDecisions, 0);
    assert.equal(vt.doneWhen.textContains, "keranjang kosong");
    assert.throws(() => validateSpecialistTask(
      { goal: "x", doneWhen: { warna: 1 } }), /tidak dikenal/);
    ok("harness: fixture ranking, streaming step_id, verifier doneWhen");
  }

  // Seri versi 1.4 selaras + penanda agen kecil di app: ACL tugas milik
  // induk sendiri, nama agen kecil, popup/dialog tak terduga, dan
  // TIDAK ada model AI/API key di app.
  {
    const gradle = fs.readFileSync(
      new URL("../app/build.gradle.kts", import.meta.url), "utf8");
    const workflow = fs.readFileSync(
      new URL("../.github/workflows/bluild.yml", import.meta.url), "utf8");
    assert.match(gradle, /versionName = "1\.4\./);
    assert.match(workflow, /tag_name: v1\.4\./);
    assert.match(gradle, /applicationId = "com\.example\.musehub"/);
    const kotlinAll = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/RemoteControl.kt",
        import.meta.url), "utf8");
    for (const marker of [
      "specialist_start", "specialist_step", "ownSpecialistTask",
      "tugas agen kecil itu milik induk lain",
      "childName", "parentAgentId", "parentAgentName",
      '"brain"', "otak_lokal_slot", "otak lokal slot",
      "launchAutonomousChild", "runAutonomousChild",
      "parseBrainAction", "validateBrainAction",
      "<<<MH_ACTION>>>", "brain_timeout", "brain_action_invalid",
      "brain_approval_required", "anti_loop", "max_steps",
      "snapshotMs", "decisionMs", "executeMs",
      // Perbaikan kecepatan/timeout agen kecil mandiri:
      "brainRotateSteps", "brain_rotated", "brainPrimed",
      "brainBusyWaitMs", "stopBrainGeneration",
      "semAssociatedCheck", "semSnapshotSelect", "pilih semua",
      "snapshotAfter = false", "snapshot_retry",
      "JS $jsCmd tidak menjawab", "semCollect(!A.name, typeof A.deadlineMs",
      "popupSnapshot", "dialogPresent",
      "specialistParentDelay", '"controls"', '"parent"', '"user"',
      "pill_pause", "slot_acl", "shopee_permission", "payment_approval",
      "actionError",
      // Rencana lokal multi-langkah + eskalasi ke induk:
      "specialist_plan", "specialist_wait", "launchSpecialistPlan",
      "executePlanNodes", "evalPlanCondition", "PlanEscalate",
      '"planState"', '"escalation"', '"planStats"',
      "localActions", "localSnapshots", "plan_completed",
      "wait_timeout", "forEach", "collectPlanEvidence",
      // Harness disiplin riset browser cloud:
      "IDLE_CONFIRMED", "GENERATING", "ACTION_READY", "STOPPING",
      "brainPhase", "brainStepSeq", "step_id", "doneWhen",
      "done_rejected", "maxInvalidDecisions",
      "maxConsecutiveFailures", "settleAfterAction", "settle_probe",
      "semActionability", "obscured", "bottom-bar", "rankScore",
      "semLastCollect", "partial", "taskTerms", "onJsDialog",
      "jsDialogs", "p50StepMs", "p95StepMs", "firstTokenMs",
      "actionCompleteMs", "idleWaitMs", "snapshotChars",
      "autowaitMs", "resultCode", "checkVisibility",
      "semClickHierarchy", "semCheckedNow", "no_effect",
      // Aksi massal generik + checkpoint:
      "bulk_act", "bulkProgress", "pendingConfirm", "no_more_targets",
    ]) {
      assert.ok(kotlinAll.includes(marker),
        `RemoteControl.kt harus memuat ${marker}`);
    }
    for (const banned of [
      "generativelanguage", "x-goog-api-key", "waitingForKey",
      "lastModelUsed", "setSpecialistGeminiConfig",
      // Batasan spesialis lama yang dicabut tidak boleh kembali
      // (maxSteps sekarang opsional dari induk, bukan batas app):
      "specialistActionBlock", "specialistSnapshotBlock",
      "specialistHumanDelay", "SPECIALIST_BLOCKED",
    ]) {
      assert.ok(!kotlinAll.includes(banned),
        `RemoteControl.kt tidak boleh memuat ${banned}`);
    }
    assert.ok(!/AIza[0-9A-Za-z_-]{20,}/.test(kotlinAll),
      "tidak boleh ada API key hardcode di app");
    const mainActivity = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/MainActivity.kt",
        import.meta.url), "utf8");
    // Dialog Kendali ringkas: tanpa teks status/langkah agen kecil,
    // daftar agent tetap ada dengan nama penuh dan aksi kecil.
    assert.ok(!mainActivity.includes('sectionTitle("Agen kecil browser")'));
    assert.ok(!mainActivity.includes("specialistStatusText()"));
    for (const needle of ["URL relay", "Kode pairing (deviceId)",
      "Sidik jari device", "Kursor agent", "Agent yang diizinkan",
      "Ubah slot", "Cabut agent"])
      assert.ok(mainActivity.includes(needle), `dialog Kendali: ${needle}`);
    const hub = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt",
        import.meta.url), "utf8");
    for (const needle of ["onJsAlert", "onJsConfirm", "onJsPrompt",
      "onJsBeforeUnload", "handleJsDialog", "RemoteControl.onJsDialog"])
      assert.ok(hub.includes(needle), `dialog JS native: ${needle}`);
    assert.ok(!/gemini/i.test(mainActivity),
      "pengaturan Kendali tidak boleh memuat model/API key");
    const client = fs.readFileSync(
      new URL("./musehub-agent.mjs", import.meta.url), "utf8");
    assert.ok(!/gemini/i.test(client), "client tidak boleh memuat model AI");
    ok("versi 1.4 selaras, agen kecil per induk, tanpa model/API key");
  }

  // --- scroll chat WebView lama tanpa dvh (Oppo lawas) ---
  {
    const hubKt = fs.readFileSync(
      new URL("../app/src/main/java/com/example/musehub/Hub.kt", import.meta.url), "utf8");
    const m = hubKt.match(/private val LAYOUT_FIX_JS = """([\s\S]*?)"""\.trimIndent\(\)/);
    assert.ok(m, "LAYOUT_FIX_JS ditemukan di Hub.kt");
    function fakeEl(clientHeight, scrollHeight) {
      const props = {};
      return {
        parentElement: null, clientHeight, scrollHeight, props,
        style: { setProperty: (k, v) => { props[k] = v; } },
      };
    }
    function runLayout(supports) {
      const feed = fakeEl(600, 4000);
      const main = fakeEl(700, 700);
      const root = fakeEl(700, 700);
      const body = fakeEl(700, 700);
      const msg = fakeEl(80, 80);
      msg.parentElement = feed;
      feed.parentElement = main;
      main.parentElement = root;
      root.parentElement = body;
      let cssText = null;
      const sandbox = {
        CSS: { supports },
        innerHeight: 700,
        getComputedStyle: (el) => el === main
          ? { display: "flex", flexDirection: "column", overflowY: "visible" }
          : { display: "block", overflowY: "visible" },
        MutationObserver: class { observe() {} },
        setTimeout,
        document: {
          body,
          documentElement: fakeEl(700, 700),
          head: { appendChild: (s) => { cssText = s.textContent; } },
          getElementById: () => null,
          createElement: () => ({}),
          querySelector: (sel) => sel.includes("chat-feed") ? feed
            : sel.includes("data-message-item") ? msg : null,
          addEventListener: () => {},
        },
        addEventListener: () => {},
      };
      sandbox.window = sandbox;
      vm.createContext(sandbox);
      vm.runInContext(m[1], sandbox);
      return { sandbox, feed, main, root, body, css: () => cssText };
    }
    // WebView lama: dvh/cqw tidak dikenal -> CSS compat + repair runtime
    // memaksa kontainer chat menyusut dan bisa di-scroll ke atas.
    const old = runLayout(() => false);
    assert.ok(old.css() && old.css().includes('[class*="chat-feed"]'),
      "CSS compat chat-feed terpasang di WebView lama");
    assert.ok(old.css().includes("[data-message-item] { touch-action: pan-y"),
      "sentuhan di pesan tidak menelan scroll vertikal");
    assert.equal(old.feed.props["overflow-y"], "auto", "feed overflow-y auto");
    assert.equal(old.feed.props["touch-action"], "pan-y", "feed touch-action pan-y");
    assert.equal(old.feed.props["min-height"], "0", "feed boleh menyusut");
    assert.equal(old.feed.props["max-height"], "100%", "feed tidak tumbuh setinggi isi");
    assert.equal(old.feed.props["flex-shrink"], "1", "feed menyusut di flex column");
    assert.equal(old.main.props["min-height"], "0", "ancestor main min-height 0");
    assert.equal(old.root.props["max-height"], "100%", "ancestor root max-height 100%");
    assert.equal(old.sandbox.__mhScrollRepair(), "ok", "repair bisa diulang setelah SPA ganti kontainer");
    // WebView modern: dvh/cqw dikenal -> tidak disentuh sama sekali.
    const modern = runLayout(() => true);
    assert.equal(modern.css(), null, "WebView modern tanpa CSS compat");
    assert.equal(modern.sandbox.__mhScrollFix, undefined, "WebView modern tanpa repair scroll");
    assert.deepEqual(modern.feed.props, {}, "kontainer chat modern tidak diubah");
    ok("scroll chat WebView lama: feed dipaksa scrollable, modern tidak disentuh");
  }

  // --- switch semua akun aktif OFF benar-benar menghentikan slot lain ---
  {
    const read = (name) => fs.readFileSync(
      new URL(`../app/src/main/java/com/example/musehub/${name}`, import.meta.url), "utf8");
    const main = read("MainActivity.kt");
    const hubKt = read("Hub.kt");
    const remote = read("RemoteControl.kt");
    const keepAlive = read("KeepAliveService.kt");
    // OFF memaksa cleanup saat itu juga, bukan menunggu fade/busy.
    assert.ok(main.includes("if (!on) cleanupOthers(force = true)"),
      "setAllActive OFF harus cleanupOthers(force = true)");
    assert.ok(main.includes("private fun cleanupOthers(force: Boolean = false)"));
    // Force mengabaikan busy + browser kerja/otak nganggur, tapi
    // slot yang benar-benar dipakai dilindungi dan diantrekan.
    assert.ok(main.includes("(!force && Hub.isAccountBusy(other))"),
      "busy 15 menit hanya menahan cleanup non-force");
    assert.ok(main.includes("(!force && (Hub.hasWorkView(other) || Hub.hasBrainView(other)))"),
      "browser kerja/otak nganggur hanya menahan cleanup non-force");
    assert.ok(main.includes("RemoteControl.isSlotInUse(other)"));
    assert.ok(main.includes("pendingOffCleanup.addAll(survivors)"));
    assert.ok(main.includes("offCleanupHandler.postDelayed(offCleanupRetry, 30_000L)"),
      "slot terlindungi dicek ulang berkala sampai tidak dipakai");
    // Memasang semua slot tidak mencatat semuanya sebagai aktivitas.
    assert.ok(main.includes("attachView(it.id, touch = it.id == id)"),
      "hanya slot dibuka user yang touchActivity");
    assert.ok(main.includes("if (touch) Hub.touchActivity(id) else Hub.wakeAccount(id)"));
    assert.ok(hubKt.includes("fun wakeAccount(id: Int)"));
    // Perlindungan slot dipakai: sesi/pin/approval/upload/download
    // lewat workAutoCloseBlocked + tugas agen kecil running/paused.
    assert.ok(remote.includes("fun isSlotInUse(accountId: Int): Boolean"));
    assert.ok(remote.includes("if (workAutoCloseBlocked(accountId)) return true"));
    assert.ok(remote.includes('(it.status == "running" || it.status == "paused")'),
      "agen kecil running/paused tidak dibunuh switch OFF");
    assert.ok(remote.includes('(it.state == "attached" || it.state == "consumed")'),
      "upload baru terpasang tidak dibunuh switch OFF");
    // Latar belakang: switch OFF hanya tick slot terpilih dan chat
    // slot lain langsung tidur, tidak jalan diam-diam.
    assert.ok(keepAlive.includes("Hub.tickAll(if (all) null else active)"));
    assert.ok(hubKt.includes("fun tickAll(onlyId: Int? = null)"));
    assert.ok(hubKt.includes("val due = !keepAllActive || now - last >= 15 * 60 * 1000L"),
      "switch OFF: chat slot lain langsung auto-sleep");
    ok("switch semua akun OFF: slot lain berhenti, yang dipakai dilindungi");
  }

  console.log(`\nSELFTEST LULUS (${passed} grup pemeriksaan)`);
} finally {
  fs.rmSync(tmp, { recursive: true, force: true });
}
