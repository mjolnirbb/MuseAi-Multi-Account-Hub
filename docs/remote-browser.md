# Remote-Control Browser MuseHub via Relay Online

Dokumen ini menjelaskan arsitektur, cara deploy, cara pakai, dan batas keamanan
fitur **Kendali Browser**: agent dari luar (mis. agent di komputer/server lain)
mengendalikan browser yang tetap berjalan **di dalam MuseHub di HP**, lewat
relay online. Relay hanya jalur perintah — browser, sesi login, dan WebView
tidak pernah pindah dari HP.

> **Status saat dokumen ini ditulis: belum terdeploy dan belum dites di HP
> fisik.** Lihat bagian 6 untuk status jujur dan checklist verifikasinya.

Prinsip yang disetujui user:

- Browser tetap di dalam MuseHub; relay online (Cloudflare Workers + Durable
  Objects) hanya meneruskan perintah dan hasil.
- UI hanya **satu switch on/off "Kendali Browser"**. Off = agent tidak bisa
  masuk sama sekali. Switch yang sama juga berfungsi sebagai tombol stop.
- User **tidak mengurus token**. Agent yang minta akses memicu popup izin di
  HP (sekali / selalu); izin bisa dicabut per agent.
- Multi-agent didukung, tapi **satu WebView dikunci satu agent per sesi**.
- Kemampuan agent: buka URL, baca teks/DOM, screenshot, klik, ketik teks
  biasa, scroll, back/forward/reload, menangani popup, pindah slot akun.
- Batas keras ditegakkan di app (lihat 4.5): tolak isi password/OTP, CAPTCHA,
  pembayaran, dan domain Shopee.

---

## 1. Arsitektur

### 1.1 Komponen

| Komponen | Berada di | Peran |
|---|---|---|
| **Agent client** | Mesin agent (di luar HP) | Mengirim perintah (buka URL, klik, baca teks, dst.) dan menerima hasil. Memegang pasangan kunci P-256 miliknya sendiri. |
| **Relay** | Cloudflare Workers + Durable Objects (folder `relay/`) | Menerima koneksi WebSocket dari device dan agent, mengelompokkannya per `room`, meneruskan pesan. **Tidak bisa membaca isi perintah/hasil** (terenkripsi end-to-end) dan tidak bisa memalsukannya. |
| **MuseHub (device)** | HP user (folder `app/`) | Memegang kunci device, menampilkan popup izin, menegakkan batas keras, mengeksekusi perintah di WebView, mengunci WebView per sesi agent. |
| **WebView** | Di dalam MuseHub | Browser per slot akun yang dikendalikan. Sesi login tetap di HP. |

### 1.2 Diagram alur

```
  AGENT CLIENT                RELAY (Cloudflare)              MUSEHUB (HP)
 ┌────────────┐   WSS        ┌──────────────────┐   WSS      ┌────────────────┐
 │            │ ───────────► │  Worker          │ ◄───────── │  Switch        │
 │  kunci     │  /ws?room=   │    │             │  /ws?room= │  "Kendali      │
 │  P-256     │  <deviceId>  │    ▼             │  <deviceId>│   Browser"     │
 │  agent     │              │  Durable Object  │            │       │        │
 │            │ ◄─────────── │  (1 room =       │ ─────────► │       ▼        │
 └────────────┘   pesan      │   1 device)      │   pesan    │  Popup izin /  │
        ▲         terenkripsi└──────────────────┘ terenkripsi│  daftar agent  │
        │            AES-GCM        ▲   │          AES-GCM   │       │        │
        │                           │   │                    │       ▼        │
        │                    hanya routing:                  │  Eksekutor     │
        │                    tidak bisa baca,                │  perintah +    │
        │                    tidak bisa palsukan             │  batas keras   │
        │                                                    │       │        │
        └────────────── hasil (teks/DOM/screenshot) ─────────┤       ▼        │
                     juga terenkripsi end-to-end             │  WebView       │
                                                             │  (slot akun,   │
                                                             │   dikunci 1    │
                                                             │   agent/sesi)  │
                                                             └────────────────┘
```

Alur satu perintah:

1. Switch **Kendali Browser** di MuseHub dinyalakan → app membuka koneksi
   WebSocket ke relay: `wss://<host-relay>/ws?room=<deviceId>`, lalu
   membuktikan kepemilikan kunci device lewat challenge-response (1.3).
2. Agent client connect ke room yang sama (`/ws?room=<deviceId>`) dan
   membuktikan kepemilikan kunci agent-nya lewat challenge-response.
3. Kalau agent belum pernah disetujui, relay meneruskan `pair_request` ke
   device → **popup izin muncul di HP** → user memilih *sekali* / *selalu* /
   tolak. Keputusan dikirim sebagai `pair_decision` yang **ditandatangani
   kunci device**, jadi relay tidak bisa menyetujui agent atas nama user.
4. Setelah disetujui, agent dan device menurunkan kunci sesi bersama dari
   ECDH. Perintah agent → relay → MuseHub terenkripsi; MuseHub
   mendekripsi, memeriksa batas keras, mengeksekusi di WebView yang
   terkunci untuk agent itu.
5. Hasil (teks/DOM/screenshot/status) kembali lewat jalur yang sama,
   terenkripsi dengan kunci sesi yang sama.
6. Switch dimatikan → koneksi device diputus, semua sesi agent berakhir,
   kunci WebView dilepas. Agent tidak bisa masuk lagi sampai switch
   dinyalakan kembali.

### 1.3 Protokol v1 (ringkas)

- **Transport:** WebSocket ke `/ws?room=<deviceId>`. Satu Durable Object
  menangani satu room (satu device beserta agent-agentnya).
- **Kunci:** tiap pihak (device dan tiap agent) punya kunci **P-256 untuk
  tanda tangan** dan kunci **P-256 untuk enkripsi (ECDH)**. Public key
  dikirim sebagai SPKI DER, encoding base64url. Tanda tangan ECDSA format
  raw `r||s`.
- **Autentikasi:** challenge-response. Relay mengirim challenge acak; pihak
  yang connect menandatanganinya dengan kunci sign-nya. Relay memverifikasi
  terhadap public key yang terdaftar untuk identitas itu. Ini membuktikan
  kepemilikan kunci privat tanpa mengirimkannya.
- **Pairing agent baru:** agent yang belum approved mengirim `pair_request`;
  relay meneruskannya ke device; popup izin tampil di HP; hasil pilihan user
  dikirim sebagai `pair_decision` bertanda tangan device. Tanpa tanda tangan
  device yang valid, agent tidak pernah dianggap approved — relay tidak bisa
  mengarang persetujuan.
- **Enkripsi end-to-end:** kunci sesi diturunkan dengan **HKDF-SHA256 dari
  hasil ECDH** kunci enkripsi agent dan device, dengan salt
  `musehub-remote-v1`. Pesan perintah dan hasil dienkripsi **AES-256-GCM**.
- **Pencabutan izin:** `revoke` bertanda tangan device; relay dan app
  menghapus agent itu dari daftar approved.
- **Switch off:** device memutus koneksi WebSocket-nya; tanpa device online,
  tidak ada yang bisa dieksekusi.

### 1.4 Kenapa relay tidak bisa membaca perintah

- Kunci sesi hanya bisa diturunkan oleh pemegang kunci privat ECDH agent dan
  device. Relay hanya pernah melihat **public key** dan **ciphertext**.
- AES-256-GCM sekaligus memberi integritas: kalau relay (atau siapa pun di
  tengah) mengubah ciphertext, dekripsi di ujung penerima gagal. Jadi relay
  tidak bisa memalsukan perintah maupun hasil.
- Persetujuan agent (`pair_decision`) dan pencabutan (`revoke`) ditandatangani
  kunci device; relay tidak punya kunci privat device, jadi tidak bisa
  menyetujui agent nakal atas nama user.
- Yang **tetap terlihat** oleh relay hanyalah metadata: `deviceId` (nama
  room), alamat IP koneksi, waktu connect/disconnect, dan ukuran/timing
  pesan. Isi perintah, URL yang dibuka, teks halaman, dan screenshot tidak
  terbaca. Lihat risiko sisa di 4.6.

---

## 2. Deploy relay

Relay adalah Cloudflare Worker + Durable Object di folder `relay/`. Deploy
cukup sekali; setelah itu relay jalan terus di Cloudflare dan tidak perlu
diurus, kecuali saat ada update kode relay.

### 2.1 Prasyarat

1. **Akun Cloudflare** (gratis cukup untuk pemakaian pribadi; Workers dan
   Durable Objects tersedia di plan free dengan kuota harian).
2. **Node.js** terpasang di komputer yang dipakai deploy (untuk menjalankan
   `wrangler`, CLI resmi Cloudflare).
3. Kode repo ini, termasuk folder `relay/`.

Tidak perlu domain sendiri: Cloudflare memberi subdomain `*.workers.dev`
gratis, dan itu cukup.

### 2.2 Langkah deploy

Jalankan dari folder `relay/`:

```bash
cd relay
npm install            # pasang dependensi (termasuk wrangler), bila ada package.json
npx wrangler login     # buka browser, login & izinkan akses ke akun Cloudflare
npx wrangler deploy    # deploy Worker + Durable Object
```

Catatan:

- `wrangler login` hanya perlu sekali per komputer; kredensialnya disimpan
  wrangler di komputer itu, bukan di repo.
- `wrangler deploy` membaca konfigurasi di folder `relay/` (nama Worker,
  binding Durable Object, dsb.) dan mengunggahnya. Jalankan perintah yang
  sama lagi setiap kali kode relay diperbarui.
- Output deploy menampilkan URL Worker, bentuknya kira-kira:

  ```
  https://<nama-worker>.<subdomain-akun>.workers.dev
  ```

  URL inilah yang dimasukkan ke app (2.4). Simpan URL ini; agent client juga
  membutuhkannya untuk connect.

### 2.3 Tidak ada secret wajib — dan kenapa

Deploy ini **tidak membutuhkan secret apa pun** (tidak ada
`wrangler secret put ...` yang wajib). Alasannya:

- Relay tidak memegang kredensial bersama (token/password) yang harus
  disembunyikan. Keamanan tidak bergantung pada kerahasiaan konfigurasi
  relay, melainkan pada kunci P-256 di device dan di tiap agent.
- Autentikasi memakai challenge-response tanda tangan; persetujuan agent
  memakai tanda tangan device; isi pesan terenkripsi end-to-end. Relay yang
  "terbuka" pun tetap tidak bisa membaca perintah atau menyetujui agent.
- Yang disimpan relay hanyalah data routing dan public key terdaftar
  (termasuk pinning TOFU device, lihat 4.1) di storage Durable Object —
  semuanya bukan rahasia.

Konsekuensinya: jangan menambahkan token bersama sebagai "pengaman"
tambahan tanpa desain ulang — token seperti itu justru jadi satu rahasia
yang harus diurus user, padahal model izin popup memang dirancang supaya
user tidak mengurus token.

### 2.4 Memasukkan URL relay ke app

1. Di MuseHub, **tekan lama (long-press) switch "Kendali Browser"**.
2. Masukkan **URL hasil deploy** persis seperti output `wrangler deploy`,
   contoh: `https://<nama-worker>.<subdomain-akun>.workers.dev`
   (tanpa path tambahan; app sendiri yang menambahkan `/ws?room=<deviceId>`
   dan memakai skema `wss://` untuk koneksi WebSocket-nya).
3. Simpan, lalu nyalakan switch untuk connect.

URL relay hanya perlu dimasukkan sekali; app menyimpannya. Ganti URL hanya
kalau relay di-deploy ulang ke nama/subdomain yang berbeda.

### 2.5 Kode pairing (deviceId) untuk agent

- App memiliki **`deviceId`** — identitas room device ini di relay. Ini yang
  disebut kode pairing untuk agent.
- Berikan ke agent (lewat jalur yang user percaya, mis. chat langsung ke
  agent itu sendiri) dua hal: **URL relay** dan **deviceId**.
- Agent memakai keduanya untuk connect ke `/ws?room=<deviceId>`. Mengetahui
  deviceId saja **tidak** memberi akses: agent tetap harus lolos
  challenge-response dengan kuncinya dan disetujui lewat popup izin di HP.
- Meski begitu, perlakukan deviceId seperti alamat rumah: jangan disebar
  publik. Orang yang tahu deviceId bisa *meminta* pairing (popup akan muncul
  di HP) dan bisa melihat apakah device sedang online — mengganggu, walau
  tidak bisa masuk tanpa persetujuan. Lihat juga catatan TOFU di 4.1.

---

## 3. Cara pakai pertama kali

1. **Deploy relay** (bagian 2) dan masukkan URL-nya ke app lewat tekan lama
   switch **Kendali Browser**.
2. **Nyalakan switch Kendali Browser.** App connect ke relay dan siap
   menerima permintaan agent. Selama switch off, tidak ada agent yang bisa
   masuk — ini juga tombol stop-nya.
3. **Agent connect** memakai URL relay + deviceId yang diberikan user.
4. **Popup izin muncul di HP** untuk agent yang belum pernah disetujui.
   Periksa identitas agent yang meminta, lalu pilih:
   - **Sekali** — izin hanya untuk sesi ini; connect berikutnya popup muncul
     lagi.
   - **Selalu** — agent ini diingat sebagai approved; connect berikutnya
     langsung masuk tanpa popup (tetap hanya saat switch on).
   - **Tolak** — agent tidak diberi akses.
5. Setelah disetujui, agent bisa mengirim perintah ke WebView yang terkunci
   untuknya. Agent lain yang approved bisa bekerja bersamaan di WebView/slot
   lain, tapi tidak bisa merebut WebView yang sedang dikunci agent lain
   dalam sesi berjalan.
6. Selesai? **Matikan switch** untuk memutus semua sesi sekaligus, atau cabut
   izin agent tertentu saja (4.3) kalau agent lain masih boleh lanjut.

Contoh perintah dari sisi agent client (Node >= 22, tanpa dependensi;
perintah pertama memicu popup izin bila agent belum approved):

```bash
cd agent-client
node musehub-agent.mjs status \
  --relay https://musehub-relay.<subdomain-akun>.workers.dev \
  --device <deviceId> --name Abeng

node musehub-agent.mjs navigate '{"url":"https://example.com"}'
node musehub-agent.mjs read_text
node musehub-agent.mjs dom
node musehub-agent.mjs screenshot --out /tmp/shot.jpg
node musehub-agent.mjs click '{"text":"Masuk"}'
node musehub-agent.mjs type '{"selector":"input[name=q]","text":"teks biasa"}'
node musehub-agent.mjs scroll '{"dy":600}'
node musehub-agent.mjs back
node musehub-agent.mjs list_accounts
node musehub-agent.mjs switch_account '{"accountId":2}'
```

---

## 4. Keamanan & batas

### 4.1 Registrasi device: TOFU (trust on first use)

- Pertama kali sebuah `deviceId` dipakai, relay **mem-pin public key device**
  yang mendaftar untuk room itu (TOFU). Connect berikutnya untuk deviceId
  yang sama wajib membuktikan kepemilikan kunci privat yang cocok lewat
  challenge-response; kunci lain ditolak.
- Artinya: keamanan awal bergantung pada siapa yang mendaftar pertama.
  Karena itu: nyalakan switch dan daftarkan device **segera setelah deploy**,
  sebelum menyebar deviceId ke siapa pun, dan jangan publikasikan deviceId.
- Kalau deviceId terlanjur "ditempati" pihak lain sebelum device asli sempat
  mendaftar (device asli tidak bisa connect karena kuncinya tidak cocok
  dengan pin), jalan keluarnya adalah memakai deviceId baru (reset identitas
  device di app) lalu mendaftar ulang — dan kali ini daftarkan dulu sebelum
  membagikan kodenya.

### 4.2 Anti-replay

- Challenge autentikasi bersifat acak dan sekali pakai, jadi tanda tangan
  lama tidak bisa diputar ulang untuk connect lagi.
- Pesan perintah/hasil membawa nomor urut (`seq`) yang naik monoton per sesi
  dan cap waktu (`ts`); penerima menolak `seq` yang sudah pernah dipakai /
  tidak berurutan dan `ts` yang terlalu jauh dari waktu sekarang. Rekaman
  ciphertext lama yang dikirim ulang ke relay akan ditolak di ujung penerima.
- Tag autentikasi AES-GCM memastikan ciphertext hasil rekaman tidak bisa
  diubah isinya tanpa ketahuan.

### 4.3 Pencabutan izin per agent

- Izin "selalu" bisa dicabut kapan saja per agent dari daftar agent approved
  di app. Pencabutan dikirim sebagai `revoke` **bertanda tangan device**;
  relay menghapus agent itu dari daftar approved dan app menolak sesi
  berikutnya dari kunci agent tersebut.
- Agent yang dicabut harus minta pairing lagi (popup baru) kalau mau masuk
  lagi — dan user bebas menolaknya.
- Mencabut satu agent tidak mengganggu agent approved lain.

### 4.4 Switch off = stop total

- Mematikan switch **Kendali Browser** memutus koneksi device ke relay,
  mengakhiri semua sesi agent yang berjalan, dan melepas kunci WebView.
- Selama off, agent tidak bisa connect ke device (device offline di room-nya)
  dan tidak ada perintah yang dieksekusi. Ini rem darurat utama: kalau ada
  yang terasa janggal, matikan switch dulu, urus belakangan.

### 4.5 Batas keras di app

Batas berikut ditegakkan **di dalam MuseHub**, bukan di relay dan bukan di
agent — jadi agent approved sekalipun tidak bisa melewatinya, dan relay tidak
perlu dipercaya untuk menegakkannya:

- **Tolak mengisi password dan OTP** (field password / kode verifikasi tidak
  bisa diisi lewat perintah agent; user mengisinya sendiri di HP).
- **Tolak menyelesaikan CAPTCHA** untuk agent.
- **Tolak pembayaran** (aksi/halaman pembayaran tidak dieksekusi agent).
- **Domain Shopee ditolak** — perintah membuka/mengoperasikan domain Shopee
  ditolak app. (Konsisten dengan aturan yang sudah ada: akun Shopee tidak
  diakses lewat bot/otomasi.)

Perintah yang melanggar batas ditolak dengan hasil error ke agent, bukan
dieksekusi sebagian.

### 4.6 Risiko sisa & mitigasi

| Risiko | Penjelasan | Mitigasi |
|---|---|---|
| **Metadata di relay** | Relay (dan Cloudflare sebagai penyedia) melihat deviceId, IP, waktu online, timing & ukuran pesan — tapi bukan isi. Pola aktivitas bisa ditebak dari metadata. | Terima sebagai trade-off relay online; matikan switch saat tidak dipakai agar device tidak terlihat online; jangan sebar deviceId. |
| **HP hilang / dicuri** | Siapa pun yang memegang HP dalam keadaan terbuka memegang sesi login WebView dan bisa menyetujui popup izin. | Kunci layar HP yang kuat; kalau hilang, cabut sesi akun penting dari perangkat lain dan anggap agent approved perlu di-pair ulang di HP baru. Switch off tidak membantu kalau HP sudah di tangan orang lain dalam keadaan terbuka. |
| **Agent approved yang nakal / kompromi** | Agent yang sudah "selalu" bisa, saat switch on, membaca halaman yang sedang login, klik, dan ketik teks biasa di WebView yang dikuncinya — di luar batas keras 4.5. | Utamakan izin **sekali** untuk agent yang jarang dipakai; beri "selalu" hanya ke agent yang benar-benar dipercaya; cabut izin begitu tidak dibutuhkan; matikan switch saat tidak ada pekerjaan agent. |
| **Popup izin disetujui tanpa dibaca** | Agent asing yang tahu deviceId bisa memicu popup; menyetujui tanpa memeriksa = memberi akses. | Periksa identitas agent di popup sebelum menyetujui; tolak permintaan yang tidak dikenal/tidak diharapkan; jangan sebar deviceId. |
| **Squatting deviceId (TOFU)** | Pihak lain mendaftar duluan untuk deviceId yang belum terdaftar (4.1). | Daftarkan device segera setelah deploy, sebelum membagikan deviceId; bila terjadi, reset ke deviceId baru. |

---

## 5. Troubleshooting

### Device offline (agent tidak bisa connect)

- Pastikan switch **Kendali Browser** dalam keadaan **on** di MuseHub.
- Pastikan HP punya koneksi internet dan MuseHub tidak dibunuh sistem
  (hemat baterai agresif bisa memutus koneksi latar; buka app-nya dan lihat
  status switch).
- Pastikan agent memakai URL relay dan deviceId yang benar (2.4–2.5).
- Coba matikan lalu nyalakan lagi switch untuk memaksa connect ulang.

### URL relay salah

- Gejala: switch dinyalakan tapi device tidak pernah online / agent selalu
  gagal connect.
- Tekan lama switch **Kendali Browser**, periksa URL: harus persis URL hasil
  `wrangler deploy` (bentuk `https://<nama-worker>.<subdomain>.workers.dev`),
  tanpa path tambahan seperti `/ws`, tanpa spasi, dan skema `https://`
  (bukan `http://`).
- Kalau ragu, jalankan `npx wrangler deploy` lagi dari folder `relay/` dan
  salin URL dari output-nya.

### Popup izin tidak muncul

- Pastikan switch **on** dan device online (lihat di atas) *sebelum* agent
  connect; `pair_request` hanya diteruskan ke device yang sedang connect.
- Pastikan agent connect ke deviceId yang benar — salah room berarti popup
  (kalau ada) pergi ke device lain / tidak ke mana-mana.
- Kalau agent ini sebelumnya sudah diberi izin **selalu**, popup memang tidak
  muncul lagi; itu perilaku yang benar. Cabut izinnya dulu (4.3) kalau ingin
  menguji popup.
- Buka MuseHub ke depan (foreground) lalu minta agent connect ulang;
  permintaan yang datang saat app tertidur mungkin perlu diulang.

### Update APK: signing key harus sama

- APK MuseHub versi baru harus ditandatangani **signing key yang sama**
  dengan versi yang terpasang. Android menolak update dengan key berbeda.
- Kalau terpaksa uninstall lalu install ulang (mis. key hilang/berbeda),
  data app ikut hilang: URL relay, kunci device, deviceId, dan daftar agent
  approved harus diatur ulang, dan semua agent harus pairing lagi. Simpan
  keystore signing baik-baik dan pakai key yang sama untuk setiap build.

---

## 6. Status & checklist verifikasi

### Status jujur saat dokumen ini ditulis

- Relay **belum terdeploy** ke Cloudflare; belum ada URL relay produksi.
- Fitur **belum dites di HP fisik** (popup izin, eksekusi perintah di
  WebView, screenshot, kunci antar-agent, batas keras — semuanya belum
  terverifikasi di perangkat nyata).
- Komponen `app/`, `relay/`, dan `agent-client/` dikembangkan paralel
  mengikuti protokol v1 di bagian 1.3; dokumen ini adalah acuan arsitektur
  dan deploy-nya, bukan bukti bahwa implementasinya sudah jalan.

### Checklist setelah deploy

Jalankan berurutan; jangan anggap fitur siap sebelum semuanya lolos di HP
fisik:

- [ ] `npx wrangler deploy` dari `relay/` sukses dan URL `*.workers.dev`
      tercatat.
- [ ] URL dimasukkan lewat tekan lama switch **Kendali Browser**; switch
      dinyalakan dan device terlihat online dari sisi agent.
- [ ] Agent baru connect → popup izin muncul di HP; pilihan **tolak**
      benar-benar menolak akses.
- [ ] Agent connect lagi → pilih **sekali** → sesi jalan; disconnect dan
      connect ulang → popup muncul lagi.
- [ ] Pilih **selalu** → connect berikutnya tanpa popup; lalu cabut izin
      agent itu → connect berikutnya memicu popup lagi.
- [ ] Perintah dasar jalan di WebView: buka URL, baca teks/DOM, screenshot,
      klik, ketik teks biasa, scroll, back/forward/reload, popup halaman,
      pindah slot akun.
- [ ] Dua agent approved bersamaan: WebView yang dikunci agent A tidak bisa
      diambil agent B selama sesi A berjalan.
- [ ] Batas keras terbukti menolak: isi field password, isi OTP, CAPTCHA,
      aksi pembayaran, dan membuka domain Shopee.
- [ ] Switch dimatikan di tengah sesi → sesi agent terputus dan agent tidak
      bisa masuk lagi sampai switch dinyalakan.
- [ ] Relay tidak bisa membaca isi: periksa log relay saat perintah berjalan
      — yang terlihat hanya metadata dan ciphertext, bukan URL/teks halaman.
- [ ] Update APK dengan signing key yang sama terpasang sebagai update
      (bukan uninstall) dan pengaturan/pairing tetap utuh.
