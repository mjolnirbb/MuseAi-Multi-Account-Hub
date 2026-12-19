# MuseHub Relay

Relay Cloudflare Worker + Durable Object untuk fitur remote-control browser
MuseHub (protokol v1). Satu Durable Object per room (`room = deviceId`).

Relay hanya mengurus: challenge/auth (signature ECDSA P-256), pinning kunci
device (TOFU), persetujuan pairing agent, presence, dan routing frame
`msg` yang terenkripsi end-to-end (AES-256-GCM, kunci ECDH+HKDF antara HP
dan agent). **Relay tidak bisa membaca isi pesan.**

Tidak ada secret wajib. State tersimpan di storage Durable Object:
kunci device terdaftar dan daftar agent yang disetujui (approval
non-`always` kedaluwarsa setelah 1 jam).

## Deploy

```sh
cd relay
npm install        # memasang wrangler (devDependency)
npx wrangler login # sekali saja
npm run deploy
```

Hasil deploy memberi URL seperti `https://musehub-relay.<akun>.workers.dev`.
Itu yang dipakai sebagai relay URL di app MuseHub dan agent client.

Cek hidup: `curl https://musehub-relay.<akun>.workers.dev/health`
→ `{"ok":true}`.

## Development lokal

```sh
npm run dev        # wrangler dev, default http://localhost:8787
```

## Endpoint

| Endpoint | Keterangan |
|---|---|
| `GET /health` | `{"ok":true}` |
| `GET /ws?room=<deviceId>` | WebSocket protokol v1 |
| selain itu | `404` |

Ringkasan protokol ada di komentar atas `src/index.js`; detail format
kunci/enkripsi ada di `../agent-client/README.md`.

## Catatan keamanan

- Frame dibatasi 2 MB; `msg` dibatasi 120/menit per koneksi.
- Agent yang belum disetujui tidak bisa mengirim `msg`; device bisa
  mencabut agent kapan saja (`revoke_agent`).
- Device pertama yang auth di sebuah room mem-pin kuncinya (TOFU); device
  lain dengan kunci berbeda ditolak (`device_key_mismatch`). `deviceId`
  adalah string acak dari app (mis. 32 hex) — jangan dibagikan sembarangan,
  karena siapa pun yang tahu `deviceId` bisa *meminta* pairing (tetap butuh
  persetujuan popup di HP).
