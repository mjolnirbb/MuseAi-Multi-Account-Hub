# MuseHub Agent Client

Client untuk agent (AI/program lain) mengendalikan browser MuseHub di HP
lewat relay, protokol v1. Node ≥ 22, **tanpa dependensi eksternal**
(WebSocket global + `node:crypto`).

Kunci agent dibuat otomatis saat pertama jalan dan disimpan di
`~/.musehub-agent/keys.json` (mode `0600`). Tidak ada token manual yang
perlu diurus. Config terakhir (relay/device/nama) disimpan di
`~/.musehub-agent/config.json`, jadi run berikutnya cukup perintahnya saja.

## Pairing (sekali, memicu popup di HP)

Saat agent ini belum disetujui device, `connect()`/CLI akan menunggu dan
**app MuseHub di HP menampilkan popup izin** berisi nama agent. User
menyetujui di HP — pilih "selalu" agar tidak ditanya lagi, atau sekali
pakai (berlaku 1 jam). Kalau ditolak/timeout (default 120 detik), client
gagal dengan pesan jelas. Device harus online (app terbuka/terhubung)
saat pairing pertama; sesudah disetujui, agent bisa connect kapan saja
dan perintah akan gagal jelas bila HP offline.

## CLI

```sh
# pertama kali: sebutkan relay + deviceId (dari app MuseHub), lalu setujui popup di HP
node musehub-agent.mjs status \
  --relay https://musehub-relay.<akun>.workers.dev \
  --device <deviceId> --name "Agent Saya"

# berikutnya config tersimpan, cukup:
node musehub-agent.mjs status
node musehub-agent.mjs navigate '{"url":"https://example.com"}'
node musehub-agent.mjs read_text
node musehub-agent.mjs click '{"selector":"#tombol"}'
node musehub-agent.mjs type '{"selector":"#cari","text":"halo"}'
node musehub-agent.mjs scroll '{"dy":600}'
node musehub-agent.mjs screenshot --out /tmp/shot.png
node musehub-agent.mjs popup_list
```

Hasil JSON dicetak ke stdout (progres/pairing ke stderr), exit code 0 bila
`ok:true`, 1 bila perintah gagal, 2 bila pemakaian salah.

Alternatif config lewat env: `MUSEHUB_RELAY_URL`, `MUSEHUB_DEVICE_ID`,
`MUSEHUB_AGENT_NAME`. Flag mengalahkan env, env mengalahkan config tersimpan.

Perintah yang didukung: `status`, `list_accounts`, `switch_account`,
`navigate`, `back`, `forward`, `reload`, `read_text`, `dom`, `click`,
`type`, `scroll`, `screenshot`, `popup_list`, `popup_close`.
Nama di luar daftar ditolak client sebelum dikirim.

Untuk `screenshot --out FILE`: gambar disimpan ke file dan JSON hasil
mengganti base64 dengan `{format, savedTo, bytes}`. Format hasil yang
diharapkan dari device: `data = {format:"png", base64:"..."}` (client juga
menerima `imageBase64`/`pngBase64`/`jpegBase64`/`dataUrl`). Frame relay
dibatasi 2 MB, jadi device sebaiknya mengompres screenshot (mis. JPEG /
downscale) agar muat.

## Library

```js
import { MuseHubAgent } from "./musehub-agent.mjs";

const agent = new MuseHubAgent({
  relayUrl: "https://musehub-relay.<akun>.workers.dev", // atau env/config
  deviceId: "<deviceId>",
  name: "Agent Saya",
  onLog: (m) => console.error(m), // pesan pairing dsb.
});
await agent.connect(); // auth; pairing -> popup izin di HP, ditunggu di sini

const res = await agent.command("navigate", { url: "https://example.com" });
console.log(res.ok, res.data);

agent.on("event", (ev) => console.log("event dari HP:", ev));
agent.on("device_status", ({ online }) => console.log("device online:", online));
agent.close();
```

- `command(cmd, args)` resolve dengan plaintext hasil utuh
  `{seq, ts, kind:"result", id, ok:true, data}`. Bila device membalas
  `ok:false`, promise reject dengan `Error` yang punya properti `.result`.
- Timeout perintah default 30 detik (`commandTimeoutMs` / per-call
  `{timeoutMs}`), timeout pairing default 120 detik (`pairTimeoutMs`).
- Balasan diverifikasi: `seq` harus naik, `ts` harus segar (±5 menit).

## Batas keras (ditegakkan app di HP)

Client ini hanya meneruskan perintah; app MuseHub menolak hal-hal berikut
dan agent tidak bisa mem-bypass-nya:

- mengisi/membaca **password**, **OTP**, atau jawaban **CAPTCHA**;
- **pembayaran**/checkout;
- akses **Shopee** (dan situs sensitif lain yang diblokir app).

Untuk hal-hal itu user harus melakukannya sendiri di HP. Agent sebaiknya
berhenti dan meminta user, bukan mencoba mengakali.

## Protokol v1 (ringkas, untuk implementasi sisi lain)

- WebSocket `GET /ws?room=<deviceId>` ke relay; relay kirim
  `{t:"challenge", nonce}`.
- Tiap pihak: P-256 sign keypair + P-256 enc keypair. Public key SPKI DER
  base64url. Signature ECDSA P-256 SHA-256 raw `r||s` (64 byte) base64url.
- `agentId` = 16 char pertama `base64url(sha256(signPubBytes))`.
- Auth agent: sig atas `"auth|agent|<deviceId>|<agentId>|<nonce>"`.
  Device: `"auth|device|<deviceId>||<nonce>"`.
  Pair decision: `"pair_decision|<deviceId>|<agentId>|<approve>|<always>"`
  dengan `<approve>`/`<always>` string `"true"`/`"false"`.
  Revoke: `"revoke_agent|<deviceId>|<agentId>"`.
- Pesan: `{t:"msg", to:"device"|<agentId>, iv, ct}`; relay menambahkan
  `from` (`"device"` atau agentId) saat meneruskan.
  Kunci AES-256-GCM = HKDF-SHA256(ikm = ECDH shared secret 32 byte,
  salt = `"musehub-remote-v1"` UTF-8, info = `"<deviceId>|<agentId>"` UTF-8).
  AAD = `"musehub-remote-v1|<deviceId>|<agentId>|<from>"` UTF-8.
  `iv` 12 byte acak base64url; `ct` = ciphertext || tag GCM 16 byte,
  base64url.
- Plaintext JSON `{seq, ts, kind:"command"|"result"|"event", id, cmd?,
  args?, ok?, data?, error?}`. `seq` per pengirim mulai 1 dan selalu naik;
  `ts` epoch milidetik.

## Self-test

```sh
node selftest.mjs   # atau: npm test
```

Mensimulasikan sisi device di Node (keypair, sign/verify, ECDH+HKDF,
AES-GCM dua arah) tanpa relay, dan memastikan format kripto cocok.
