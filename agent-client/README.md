# MuseHub Agent Client

Client untuk agent (AI/program lain) mengendalikan browser MuseHub di HP
lewat relay, protokol v1. Node ≥ 22, **tanpa dependensi eksternal**
(WebSocket global + `node:crypto`).

Agent bekerja **di background, di slot akun kerjanya sendiri**: perintah
agent tidak memindah slot yang sedang dilihat user di HP. User tetap bisa
memakai MuseHub seperti biasa sementara agent bekerja di slotnya.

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

# berikutnya config tersimpan, cukup. Alur background yang benar:
node musehub-agent.mjs status
node musehub-agent.mjs list_accounts
node musehub-agent.mjs switch_account '{"accountId":2}'  # pilih slot kerja background agent ini
node musehub-agent.mjs navigate '{"url":"https://example.com"}'
node musehub-agent.mjs read_text
node musehub-agent.mjs click '{"selector":"#tombol"}'
node musehub-agent.mjs type '{"selector":"#cari","text":"halo"}'
node musehub-agent.mjs scroll '{"dy":600}'
node musehub-agent.mjs screenshot --out /tmp/shot.png
node musehub-agent.mjs popup_list
# jembatan file dua arah (slot kerja harus sudah dipilih):
node musehub-agent.mjs download '{"url":"https://example.com/laporan.pdf"}'  # ke Downloads HP
node musehub-agent.mjs downloads                       # daftar + status unduhan slot ini
node musehub-agent.mjs download_status '{"downloadId":123}'
node musehub-agent.mjs upload --file /tmp/video.mp4    # arm file di HP…
node musehub-agent.mjs click '{"text":"Upload"}'       # …klik tombol upload: chooser terisi otomatis
# aksi semantik (peran + nama, hemat token, tidak asal klik bila ambigu):
node musehub-agent.mjs semantic_snapshot
node musehub-agent.mjs semantic_find '{"role":"button","name":"Simpan"}'
node musehub-agent.mjs semantic_act '{"action":"click","role":"button","name":"Simpan"}'
node musehub-agent.mjs semantic_act '{"action":"fill","role":"textbox","name":"Email","value":"a@b.id"}'
node musehub-agent.mjs semantic_act '{"action":"click","role":"button","name":"Hapus","context":"Produk B"}'
node musehub-agent.mjs semantic_act '{"action":"click","ref":"1.3"}'   # nomor 3 dari snapshot 1
node musehub-agent.mjs semantic_act '{"action":"click","n":3}'         # nomor snapshot terakhir 
node musehub-agent.mjs upload --file /tmp/foto.jpg --mode input --selector 'input[type=file]'
node musehub-agent.mjs pin_work  # tahan jendela kerja agar tidak ditutup otomatis (20 mnt nganggur)
node musehub-agent.mjs unpin_work # lepas pin; timer tutup otomatis mulai
node musehub-agent.mjs release   # selesai: lepas lock + slot kerja + pill di HP
```

Hasil JSON dicetak ke stdout (progres/pairing ke stderr), exit code 0 bila
`ok:true`, 1 bila perintah gagal, 2 bila pemakaian salah.

Alternatif config lewat env: `MUSEHUB_RELAY_URL`, `MUSEHUB_DEVICE_ID`,
`MUSEHUB_AGENT_NAME`. Flag mengalahkan env, env mengalahkan config tersimpan.

Perintah yang didukung: `status`, `list_accounts`, `switch_account`,
`release`, `pin_work`, `unpin_work`, `navigate`, `back`, `forward`, `reload`, `read_text`, `dom`,
`click`, `type`, `semantic_snapshot`, `semantic_find`, `semantic_act`,
`scroll`, `screenshot`, `popup_list`, `popup_close`,
dan jembatan file `download_file`, `download_status`, `downloads`,
`upload_begin`, `upload_chunk`, `upload_commit`, `upload_status`,
`upload_cancel` (CLI `upload`/`download` membungkusnya). Nama di luar
daftar ditolak client sebelum dikirim.

## Aksi semantik (peran + nama)

Cara utama yang disarankan untuk berinteraksi dengan halaman, mengikuti
praktik Playwright (`getByRole`/`getByLabel`): agent menyebut **peran +
nama aksesibilitas**, app yang mencari elemennya. Lebih hemat token
daripada membaca DOM mentah dan lebih tahan perubahan tampilan situs
daripada selector/koordinat (yang tetap tersedia sebagai fallback).

- `semantic_snapshot {role?, name?, context?, limit?}` — daftar ringkas
  **bernomor** elemen interaktif halaman browser kerja: tiap elemen punya
  `n` (1..N) dan `ref` `"<snapshotId>.<n>"` (mis. `3.12`), plus
  `{role, name, nameSource, context, enabled, checked, selected,
  expanded, options, ...}`. Beraksi cukup menyebut nomornya:
  `semantic_act {"action":"click","ref":"3.12"}` atau `{"n":12}` (nomor
  snapshot terakhir; library `actByNumber(12)` / `actByNumber("3.12")`).
  **Masa berlaku ref:** hanya di URL yang sama, maks 10 menit, elemen
  masih terhubung dan peran+namanya tidak berubah. Setelah navigasi atau
  perubahan besar ref ditolak dengan `stale_ref` — tidak pernah klik
  elemen lain diam-diam; ambil snapshot baru. Default maks 120 elemen
  (maks 200); hasil memuat `snapshotId`, `total`/`returned`/`truncated`
  agar pemotongan jelas.
- `semantic_find {name, role?, context?, exact?, limit?}` — kandidat
  terurut skor tanpa mengklik apa pun, lengkap dengan `score`,
  `matchedName`, `matchSource`, dan flag `ambiguous`.
- `semantic_act {action, role?, name?, context?, ref?, n?, selector?, x?,
  y?, value?, submit?, exact?, waitMs?}` — `action`: `click`, `fill`,
  `select` (dropdown), `check`, `uncheck`. Library: `semanticSnapshot()`,
  `semanticFind(name, opts)`, `semanticAct(args)`, `actByNumber()`,
  `clickByRole()`, `fillByRole()`, `selectByRole()`, `checkByRole()`.
- **Auto-wait:** `semantic_act` (default maks 10 detik) serta `click`/
  `type` lama (default 5 detik) menunggu target benar-benar siap — ada,
  terlihat, enabled, editable bila relevan — dan halaman cukup stabil
  (signature probe sama pada dua polling berurutan), bukan sleep tetap.
  Atur dengan `waitMs` (0..30.000; 0 = tanpa menunggu). Hasil memuat
  `waitedMs`. Bila timeout, error `timeout_wait` melaporkan keadaan
  terakhir elemen (`not_found`/`hidden`/`disabled`/`ambiguous`/…).
  Ref basi langsung gagal tanpa menunggu.

Pencocokan berlapis dan longgar (huruf besar-kecil, spasi, tanda baca,
substring, sinonim umum ID/EN seperti simpan/save, hapus/delete,
masuk/login, bayar/pay): teks terlihat → `aria-label`/label form →
placeholder → `title`/`alt` → `data-testid`/`name`/`id` → teks konteks
sekitar. Konteks diambil dari ancestor bermakna terdekat (kartu produk,
baris, item daftar, grup form — termasuk kartu `<div>` biasa), berisi
judul/link + harga + awal teks kartu, maks ~220 char. Bila beberapa
kandidat sama kuat, perintah gagal dengan error `ambiguous: ...` berisi
daftar kandidat dan **tidak ada yang diklik** — persempit dengan
`context` (mis. nama produk atau harga di kartu yang sama; urutan kata
bebas), `role`, atau pakai `ref` dari snapshot. Tidak
ditemukan juga gagal jelas (`not_found`). Hasil aksi memuat elemen yang
kena, skor/sumber cocoknya, dan `verification` (URL/judul sebelum-sesudah,
dialog terlihat) — perubahan teramati, bukan klaim tujuan pasti tercapai.

Saat user menonton browser kerja, app menggambar **kursor agent**
berlabel nama agent yang meluncur ke target dan menyorotnya sebelum aksi
jalan (juga untuk `click`/`type` lama) — animasi lokal di HP, agent tidak
mengirim perintah tambahan dan tidak ada biaya token; hasil aksi memuat
`cursorShown`. Kursor bisa dimatikan user di pengaturan Kendali Browser.

Semua kebijakan tetap berlaku di jalur semantik: klik semantik
"Bayar sekarang"/"Checkout" dan mengisi field kartu memicu dialog
persetujuan pembayaran di HP yang sama, aturan Shopee dan pause sama,
dan timeout client untuk `semantic_act` otomatis menunggu dialog itu.

## Jembatan file (upload & download)

- **Download** — `download {"url":...}` / library `downloadFile(url)`
  mengunduh ke folder **Downloads** HP memakai cookies + user-agent
  browser kerja slot agent (sesi login slot berlaku), dengan notifikasi
  Android seperti unduhan biasa. Hasil awal berisi `downloadId`,
  `fileName`, `status:"pending"`; pantau dengan `download_status` /
  `downloads` sampai `status:"successful"` (ada `bytesDownloaded`/
  `totalBytes`). Unduhan yang dipicu **klik di halaman** browser kerja
  juga tercatat dan muncul di `downloads` (field `source:"click"`).
  Agent hanya melihat unduhan slot kerjanya sendiri.
- **Upload** — `upload --file PATH` / library `uploadFile(path, opts)`
  mengirim file dari mesin agent ke HP per chunk **512 KB** (frame relay
  maks 2 MB; client mengatur tempo di bawah rate-limit relay
  120 pesan/menit), terverifikasi **SHA-256**, maks **50 MB**. Nama file
  dibersihkan (basename aman); ekstensi executable (apk/exe/sh/…)
  ditolak app. Dua mode pasang:
  - `chooser` (default): file di-arm di HP selama 5 menit; klik tombol
    upload / label / input file halaman berikutnya (`click` atau
    `semantic_act`) **langsung memasang file agent** — user tidak memilih
    file manual. Klik JS pada input file tidak membuka chooser WebView
    background, jadi app menangkap klik menuju input file itu dan
    memasang file armed secara otomatis (hasil klik memuat field
    `upload`); `upload --file X --mode chooser --selector '...'` memicu
    klik selector itu sekalian. Bila `accept` halaman tidak cocok,
    `upload_status` menunjukkan `state:"error"` + alasannya.
  - `input`: file dipasang langsung ke `input[type=file]` (maks
    **25 MB**) — sebutkan `--selector`, atau halaman harus punya tepat
    satu input file; bila ambigu/tidak ada, perintah gagal dengan daftar
    kandidat, tidak asal klik.
- Semua perintah file adalah perintah browser biasa: butuh slot kerja
  (`switch_account` dulu), kena **pause** user, lock slot, dan batas
  Shopee dan approval pembayaran yang sama. File sementara di HP
  dibersihkan setelah terpasang (jeda 10 menit agar WebView selesai
  membaca), saat `release`, cancel, atau kedaluwarsa.

## Background, slot kerja, pill & pause

- `switch_account {"accountId":N}` memilih **slot kerja background agent
  ini sendiri** — bukan memindah layar user. Perintah browser tanpa
  `accountId` menarget slot kerja itu; `accountId` eksplisit pada perintah
  browser juga menetapkan slot kerja. Bila slot kerja belum dipilih, device
  menolak perintah browser dengan error **`no_work_account`** — panggil
  `switch_account` dulu (lihat `list_accounts` untuk daftar slot).
- Saat agent aktif, pill melayang **"● \<nama\> lagi pakai browser"**
  muncul di MuseHub dan hilang sendiri setelah ~60 detik tanpa perintah
  browser. Jadi user selalu tahu ada agent yang sedang bekerja, tanpa
  layarnya diganggu.
- User tap pill → user dibawa melihat slot agent dan agent **PAUSE**.
  User manual pindah ke slot agent saat sesi aktif juga mem-pause agent.
  Pill berubah jadi tombol balikin (mis. **"Balikin ke \<nama\>"**); user
  tap itu → pause lepas dan agent lanjut.
- Selama pause, perintah browser dan `switch_account` ditolak device
  dengan error **`paused_by_user: ...`**. Client meneruskannya jelas:
  JSON hasil error ke stdout, pesan penjelasan ke stderr (library:
  `err.code === "paused_by_user"`, teks asli device di `err.result.error`).
  Agent yang kena pause harus **berhenti** — jangan retry berulang —
  dan menunggu user melepas pause. `status`, `list_accounts`, dan
  `release` tetap boleh selama pause; cek `status` berkala
  (`paused:false` = sudah dilepas) bila perlu.
- `release` mengakhiri sesi aktivitas agent: lock WebView, slot kerja,
  dan pill dilepas. Panggil saat pekerjaan selesai. Setelah `release`,
  perintah browser berikutnya butuh `switch_account` lagi.
- Jendela browser kerja ditutup otomatis setelah 20 menit nganggur
  (ikon globe hilang; perintah berikutnya membuka ulang). Bila halaman
  sengaja ditinggal untuk dilanjutkan, `pin_work` dulu sebelum
  `release` (library: `agent.pinWork()`), lalu `unpin_work`
  (`agent.unpinWork()`) saat selesai. Pin hanya slot kerja sendiri dan
  bertahan melewati `release`; user juga bisa pin/lepas dengan tekan
  lama ikon globe. Tidak ditutup selama sesi aktif, user menonton,
  pause, approval pembayaran menunggu, atau upload/download berjalan.
  `status` memuat `workPinned`/`workAutoCloseMs`.
- `status` memuat field background: `background:true`, `paused` (bool),
  `workAccountId` (int atau `null`), `visibleAccountId` (slot yang sedang
  dilihat user), `userViewingWorkAccount` (bool). `list_accounts` juga
  memuat `paused`/`workAccountId` milik agent pemanggil bila ada.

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

await agent.command("switch_account", { accountId: 2 }); // slot kerja background
const res = await agent.command("navigate", { url: "https://example.com" });
console.log(res.ok, res.data);
const snap = await agent.semanticSnapshot();          // elemen ringkas + ref
await agent.clickByRole("button", "Simpan");           // sinonim: Save pun kena
await agent.fillByRole("textbox", "Email", "a@b.id");
await agent.downloadFile("https://example.com/laporan.pdf"); // -> Downloads HP
await agent.uploadFile("/tmp/video.mp4"); // arm; lalu click tombol upload halaman
// atau langsung ke input: await agent.uploadFile("/tmp/foto.jpg", {mode:"input", selector:'input[type=file]'});
await agent.command("release"); // selesai: lepas lock + slot kerja + pill

agent.on("event", (ev) => console.log("event dari HP:", ev));
agent.on("device_status", ({ online }) => console.log("device online:", online));
agent.close();
```

- `command(cmd, args)` resolve dengan plaintext hasil utuh
  `{seq, ts, kind:"result", id, ok:true, data}`. Bila device membalas
  `ok:false`, promise reject dengan `Error` yang punya properti `.result`
  (plaintext utuh) dan `.code` (kode error device, mis.
  `"paused_by_user"` / `"no_work_account"`); pesan error-nya sudah
  dilengkapi penjelasan tindakan berikutnya untuk kedua kode itu.
- Timeout perintah default 30 detik (`commandTimeoutMs` / per-call
  `{timeoutMs}`), timeout pairing default 120 detik (`pairTimeoutMs`).
- Balasan diverifikasi: `seq` harus naik, `ts` harus segar (±5 menit).

## Batas keras (ditegakkan app di HP)

Client ini hanya meneruskan perintah; app MuseHub menolak hal-hal berikut
dan agent tidak bisa mem-bypass-nya:

- **checkout/pembayaran tidak langsung**: klik tombol bayar/checkout,
  submit form pembayaran, dan mengisi field kartu memicu **dialog
  persetujuan di HP**; aksi hanya jalan bila user menyetujui (satu
  persetujuan = satu aksi, timeout 120 detik = batal, error
  `approval_denied`). Timeout client untuk `click`/`type` otomatis
  diperpanjang agar menunggu dialog itu;
- **password, OTP, dan CAPTCHA boleh** diisi/diselesaikan agent langsung
  (kebijakan user); nilai password tetap tidak pernah dikembalikan lewat
  `dom`/`read_text`;
- akses **Shopee** untuk agent/slot yang tidak berizin. Yang berizin di
  slot kerjanya sendiri: Milo slot 1, dan Bodhi slot 5 setelah user
  mengizinkannya sekali lewat dialog "Izin Shopee agent" di HP (izin
  terikat agentId/kunci pairing, bukan nama; bisa dicabut di pengaturan
  Kendali). Batas approval pembayaran tetap berlaku untuk agent berizin.

Untuk hal-hal itu user harus melakukannya sendiri di HP. Agent sebaiknya
berhenti dan meminta user, bukan mencoba mengakali.

Mode background tidak mengubah keamanan: izin tetap per agent+fingerprint
(popup sekali/selalu, bisa dicabut), switch **Kendali Browser** on/off
tetap rem total, batas keras di atas tetap ditegakkan app, dan perintah/
hasil tetap terenkripsi end-to-end lewat relay (relay tidak diubah).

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
  Keduanya juga membawa `sig2` yang mengikat kunci agent + nonce sekali
  pakai + ts anti-replay:
  `"pair_decision2|<deviceId>|<agentId>|<approve>|<always>|<agentSignPub>|<agentEncPub>|<nonce>|<ts>"`
  dan `"revoke_agent2|<deviceId>|<agentId>|<agentSignPub>|<agentEncPub>|<nonce>|<ts>"`
  (field frame: `agentSignPub`, `agentEncPub`, `decisionNonce`,
  `decisionTs`, `sig2`). Relay baru memverifikasi `sig2` bila ada dan
  menolak nonce ulangan/ts basi/kunci tidak cocok; tanda tangan lama
  tetap dikirim agar relay lama tetap jalan selama rollout.
- Device menolak `pair_request` yang `agentId`-nya bukan sidik jari
  kunci sign-nya. Agent mem-pin kunci sign+enc device per `deviceId`
  di `keys.json` (`devicePins`) saat pairing — pairing lama tanpa pin
  mem-pin pada koneksi pertama setelah upgrade (TOFU, sidik jari device
  dicatat di log) — dan menolak koneksi bila relay mengirim kunci
  device berbeda. Sidik jari pairing (popup HP = yang ditampilkan
  agent saat menunggu): 8 byte pertama
  `sha256("musehub-pairing-fingerprint-v1|" || signPubBytes || encPubBytes)`,
  hex huruf besar berkelompok 4.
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
