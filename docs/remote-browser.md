# Remote-Control Browser MuseHub via Relay Online

Dokumen ini menjelaskan arsitektur, cara deploy, cara pakai, dan batas keamanan
fitur **Kendali Browser**: agent dari luar (mis. agent di komputer/server lain)
mengendalikan browser yang tetap berjalan **di dalam MuseHub di HP**, lewat
relay online. Relay hanya jalur perintah — browser, sesi login, dan WebView
tidak pernah pindah dari HP.

> **Status: relay sudah terdeploy dan Kendali Browser sudah terverifikasi
> end-to-end di HP user pada 2026-12-19** (status/navigate/read/screenshot/
> back + pembuatan repo lewat slot agent). **Mode background dengan pill/
> pause/`release` yang dijelaskan di dokumen ini adalah versi baru dan
> belum terbukti di HP** sampai user update app dan mengetesnya. Lihat
> bagian 6 untuk status jujur dan checklist verifikasinya.

Prinsip yang disetujui user:

- Browser tetap di dalam MuseHub; relay online (Cloudflare Workers + Durable
  Objects) hanya meneruskan perintah dan hasil.
- UI hanya **satu switch on/off "Kendali Browser"**. Off = agent tidak bisa
  masuk sama sekali. Switch yang sama juga berfungsi sebagai tombol stop.
- User **tidak mengurus token**. Agent yang minta akses memicu popup izin di
  HP (sekali / selalu); izin bisa dicabut per agent.
- Multi-agent didukung, tapi **satu WebView dikunci satu agent per sesi**.
- **Agent bekerja di background di slot kerjanya sendiri**, di browser
  KERJA WebView terpisah dari WebView chat slot itu (profil/cookies sama,
  jadi sesi login slot berlaku). Perintah agent tidak memindah slot yang
  sedang dilihat user dan tidak menavigasi chat pergi; user tetap bisa
  memakai MuseHub seperti biasa sementara agent bekerja.
- Saat agent aktif, pill melayang **"● \<nama\> pakai browser — tap lihat"** muncul di MuseHub (hilang sendiri setelah ~60 detik
  tanpa perintah browser). User tap pill = **melihat browser kerja agent
  dengan halaman terakhirnya utuh, mode nonton, agent tetap jalan**;
  agent baru **pause** saat user benar-benar klik/ketik/scroll di halaman
  browser kerja itu. Di browser kerja, pill pause berubah jadi tombol
  balikin yang melepas pause. Tombol melayang **"← Chat"** kembali ke
  chat (popup browser kerja punya tombol "← Chat" di bar atasnya) tanpa
  membunuh halaman agent; tap pill lagi kembali melihat browser.
  Bolak-balik chat <-> browser berkali-kali tanpa kehilangan halaman dan
  tanpa auto-pause; pause yang sudah aktif tidak dilepas diam-diam oleh
  tombol Chat.
- Kemampuan agent: buka URL, baca teks/DOM, screenshot, klik, ketik teks
  biasa, **aksi semantik berdasarkan peran + nama aksesibilitas**
  (`semantic_snapshot`/`semantic_find`/`semantic_act`: snapshot ringkas
  **bernomor** elemen interaktif — agent beraksi menyebut nomor/ref
  `"<snapshotId>.<n>"`, ref hanya berlaku di URL yang sama maks 10 menit
  dan ditolak `stale_ref` setelah navigasi/perubahan besar, tidak klik
  elemen lain; pencarian berlapis dengan sinonim ID/EN,
  klik/isi/pilih dropdown/centang; ambigu atau tidak ditemukan gagal
  jelas berisi daftar kandidat, tidak asal klik; **auto-wait** menunggu
  elemen siap+halaman stabil dengan `waitMs` yang dapat diatur, timeout
  melaporkan keadaan terakhir elemen; **kursor agent terlihat** meluncur
  ke target dan menyorotnya sebelum aksi semantik/klik/isi dieksekusi
  saat user menonton browser kerja — animasi lokal di HP, tanpa perintah
  tambahan/biaya token, jeda singkat, pause di tengah animasi membatalkan
  aksi, kursor hilang setelah aksi/release/idle dan bisa dimatikan di
  pengaturan Kendali Browser), **aksi massal generik** (`bulk_act`:
  ulangi aksi yang sama ke banyak elemen sejenis dalam satu perintah —
  `{action:"check"|"uncheck"|"click", role?, name?, context?,
  maxItems? 1..200 bawaan 50, confirmName?, minDelayMs?, maxDelayMs?}`;
  loop di app dengan jeda acak 120–450 ms antar item, verifikasi efek
  tiap item, elemen gagal dilewati, hasil angka jujur
  `{attempted, succeeded, failed, remaining, stoppedReason}`; guard
  pembayaran/Shopee tetap per elemen, dialog tak terduga menghentikan
  batch, pause/deadline mengembalikan hasil parsial. Contoh kosongkan
  keranjang: `bulk_act check role checkbox maxItems 50` lalu
  `bulk_act click name "Hapus" confirmName "Ya"` sampai
  `remaining 0`. Di tugas agen kecil, kemajuan tersimpan sebagai
  checkpoint `evidence.bulkProgress` dan bulk yang maju tidak
  dihukum anti-loop. Jalur klik/ketik selector lama (`click`/`type`)
  adalah jalur kompatibilitas; utamakan semantik/bulk), scroll,
  back/forward/reload, menangani popup, memilih slot kerja
  background-nya sendiri (`switch_account`), melepas sesi (`release`),
  dan **jembatan file dua arah**: mengunduh file dari halaman ke folder
  Downloads HP (`download_file`/`download_status`/`downloads`, unduhan
  hasil klik di halaman juga tercatat) serta meng-upload file dari mesin
  agent ke input file halaman (`upload_begin`/`upload_chunk`/
  `upload_commit`, chunk 512 KB, maks 50 MB, verifikasi SHA-256; mode
  chooser menangkap klik agent menuju input file dan memasang file armed
  otomatis tanpa picker manual — klik JS tidak membuka chooser WebView
  background — mode input memasang langsung ke `input[type=file]` maks
  25 MB). Perintah file tunduk pada
  pause, lock slot, dan batas keras yang sama.
- Kebijakan ditegakkan di app (lihat 4.5): agent boleh mengisi
  password/OTP dan menyelesaikan CAPTCHA langsung; checkout/pembayaran
  wajib persetujuan user lewat dialog di HP dulu. Domain Shopee hanya
  boleh dioperasikan agent berizin di slot kerjanya sendiri (Milo
  slot 1; Bodhi slot 5 setelah izin user di HP); agent/slot lain tetap
  ditolak.
  Keamanan tidak berubah oleh mode
  background: izin per agent+fingerprint, switch on/off total, dan
  enkripsi end-to-end lewat relay tetap sama; relay tidak diubah.

---

## 1. Arsitektur

### 1.1 Komponen

| Komponen | Berada di | Peran |
|---|---|---|
| **Agent client** | Mesin agent (di luar HP) | Mengirim perintah (buka URL, klik, baca teks, dst.) dan menerima hasil. Memegang pasangan kunci P-256 miliknya sendiri. |
| **Relay** | Cloudflare Workers + Durable Objects (folder `relay/`) | Menerima koneksi WebSocket dari device dan agent, mengelompokkannya per `room`, meneruskan pesan. **Tidak bisa membaca isi perintah/hasil** (terenkripsi end-to-end) dan tidak bisa memalsukannya. |
| **MuseHub (device)** | HP user (folder `app/`) | Memegang kunci device, menampilkan popup izin dan pill aktivitas/pause, menegakkan batas keras, mengeksekusi perintah di WebView slot kerja agent (background, tanpa memindah slot yang dilihat user), mengunci WebView per sesi agent. |
| **WebView** | Di dalam MuseHub | Browser per slot akun. Slot kerja agent berjalan di background; slot yang dilihat user tidak diganggu. Sesi login tetap di HP. |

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
                                                             │  (slot kerja   │
                                                             │   background,  │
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
   ECDH. Agent memilih slot kerja background-nya dengan
   `switch_account {"accountId":N}` (ini **tidak** memindah slot yang
   dilihat user), lalu perintah browser berikutnya berjalan di slot itu.
   Perintah agent → relay → MuseHub terenkripsi; MuseHub mendekripsi,
   memeriksa batas keras dan status pause, mengeksekusi di WebView slot
   kerja yang terkunci untuk agent itu. Selama agent aktif, pill
   "● \<nama\> lagi pakai browser" tampil di MuseHub.
5. Hasil (teks/DOM/screenshot/status) kembali lewat jalur yang sama,
   terenkripsi dengan kunci sesi yang sama.
6. Selesai bekerja, agent mengirim `release` → lock, slot kerja, dan pill
   dilepas. Atau switch dimatikan → koneksi device diputus, semua sesi
   agent berakhir, kunci WebView dilepas. Agent tidak bisa masuk lagi
   sampai switch dinyalakan kembali.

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

### 1.5 Semantik background: slot kerja, pill, pause, release

Mode background tidak mengubah protokol/relay (1.3) maupun keamanan
(bagian 4); yang berubah hanya semantik perintah di sisi device:

- **Slot kerja per agent (ACL).** Tiap agent approved hanya boleh
  mengoperasikan slot yang **ditetapkan user** untuknya (Milo slot 1,
  agent lain slot masing-masing; Shopee hanya agent berizin di slotnya).
  `switch_account {"accountId":N}` memilih slot kerja background agent
  itu sendiri — **bukan** memindah slot yang dilihat user — dan ditolak
  `forbidden` bila N bukan slot penetapannya; `accountId` eksplisit pada
  perintah browser kena ACL yang sama. `status`/`list_accounts` memuat
  `assignedSlot` dan hanya slot itu (slot lain tidak muncul sama sekali:
  status/URL/judul/popup/download-nya tidak terbaca agent lain).
  Pairing lama tanpa penetapan dimigrasi dari nama dikenal/slot kerja
  tercatat; agent tak dikenal diminta user menetapkan slot lewat dialog
  di HP saat pertama kali mencoba beroperasi (default aman selama belum
  ditetapkan: tidak bisa beroperasi di slot mana pun, error
  `slot_unassigned`). User mengubah penetapan kapan pun lewat tekan lama
  switch Kendali → Agent yang diizinkan → **Ubah slot**. Dialog Kendali
  tidak menampilkan teks status/langkah agen kecil agar ringkas. Bila slot
  kerja belum dipilih, device menolak perintah browser dengan error
  **`no_work_account`** (agent harus `switch_account` dulu).
- **Value sensitif tidak dibaca balik.** `dom`/`read_text`/semantik
  tidak pernah mengembalikan value password/OTP/PIN/kartu/token (agent
  tetap boleh mengisinya); value hanya dipakai sebagai label tombol
  button/submit/reset.
- **Guard pembayaran.** Label "Bayar"/"Beli Sekarang"/"Lanjut
  Pembayaran" dan sejenisnya, tombol ikon pembayaran (testid/class/
  aria), submit generik di form pembayaran, dan isi field kartu wajib
  persetujuan user di HP. Persetujuan terikat elemen persis (token
  sekali pakai): elemen/label/URL berubah saat dialog tampil = aksi
  batal (`approval_stale`), ulangi dari awal.
- **Pill aktivitas.** Saat agent aktif, pill melayang
  "● \<nama\> pakai browser — tap lihat" muncul di MuseHub dan hilang sendiri
  setelah ~60 detik tanpa perintah browser. Pill adalah penanda
  transparansi: user tahu ada agent bekerja walau layarnya tidak diganggu.
- **Browser kerja terpisah.** Perintah agent (`navigate`/`read_text`/
  `dom`/`click`/`type`/`scroll`/`screenshot`/`back`/`forward`/`reload`,
  target `main`) menarget browser kerja WebView slot itu, bukan WebView
  chat; target `popup` adalah popup yang lahir dari browser kerja.
  Profil WebView sama ("akun<id>") sehingga cookies/sesi login slot
  berlaku di browser kerja. Halaman agent tetap hidup saat user di chat.
- **Nonton vs pause.** Tap pill selalu berarti **melihat browser kerja
  agent** (halaman terakhir utuh) dalam mode nonton, agent **tetap
  jalan** (pill: "● \<nama\> jalan — klik = pause"). Agent
  baru **pause** saat user benar-benar berinteraksi di halaman browser
  kerja: klik elemen, ketik, atau scroll manual (termasuk popup browser
  kerja). Sentuhan di chat, tap pill, dan tombol UI MuseHub (termasuk
  "← Chat") tidak mem-pause. Setelah pause: di chat pill berbunyi
  "⏸ \<nama\> pause — tap lihat" (tap → lihat browser,
  pause belum lepas); di browser kerja pill berbunyi "⏸ \<nama\> pause
  — tap balikin" (tap → pause lepas, agent lanjut).
- **Tombol "← Chat".** Muncul melayang di kiri bawah saat browser kerja
  agent terbuka (atau chat di luar muse.ai / popup terbuka) dan hilang
  sendiri di chat. Tap → browser kerja disembunyikan, kembali ke chat di
  bawahnya; halaman agent tetap tersimpan. Popup browser kerja juga
  punya tombol "← Chat" di bar atas: popup ditutup dan user pulang ke
  chat tanpa membunuh halaman agent. Tombol Chat tidak melepas pause
  diam-diam: pill pause tetap tampil di chat. Tap pill lagi membawa user
  kembali melihat browser; bolak-balik chat <-> browser bisa berkali-kali
  tanpa kehilangan halaman. Pill hanya hilang saat idle 60 detik tanpa
  perintah/interaksi, `release`, atau Kendali off.
- **Ikon Browser di header chat.** Selama halaman kerja slot yang sedang
  dibuka masih hidup (pernah dibuat dan belum ditutup), chat slot itu
  menampilkan ikon globe kecil sebagai overlay persis di kiri ikon call
  header chat, seukuran dan setema ikon call (lingkaran latar sama,
  terang/gelap mengikuti aplikasi), tanpa menggeser deretan slot/header
  MuseHub — tidak
  tergantung sesi agent aktif, jadi tetap ada setelah `release` dan
  pill hilang. Tap → membuka browser kerja slot itu dalam mode nonton
  yang sama seperti tap pill; tombol "← Chat" untuk kembali. Ikon
  Browser hilang saat browser kerja sedang dibuka atau halaman
  kerjanya sudah tidak ada/ditutup. Aturan pill tidak berubah: pill
  hanya tampil selama browser dioperasikan agent.
- **Crop gambar lewat chip native.** Pilih satu gambar seperti biasa di
  chat utama (bisa langsung kirim tanpa crop). Aplikasi menangkap gambar
  itu di `onShowFileChooser`, menyimpan salinan cache, mengirim aslinya
  ke halaman seperti biasa, lalu menampilkan chip "✂ Crop" native kecil
  di dekat typing box selama lampiran itu pending. Tap chip membuka
  layar crop native ringan: geser kotak/sudut, pinch, mode Bebas atau
  1:1, Batal/Selesai. Batal = lampiran utuh. Selesai = lampiran diganti
  hasil crop (JPEG maks sisi 2048) lewat urutan terverifikasi di halaman:
  hitung thumbnail -> ambil blob asli -> klik "Remove attachment" ->
  tunggu berkurang -> pasang hasil crop (bytes chunked kecil via
  DataTransfer + event input/change) -> tunggu kembali; bila pemasangan
  gagal, gambar asli dipasang ulang agar lampiran tidak hilang/duplikat.
  Chip hilang saat lampiran terkirim/dihapus (tap ×), diganti pilihan
  lain, pindah slot, atau kedaluwarsa 10 menit. Multi-file dan
  non-gambar tidak diganggu. Jalur lama klik thumbnail tetap ada sebagai
  bonus, tetapi chip native adalah jalur utama (tap di dalam halaman
  terbukti tidak andal: listener SPA/overlay composer/payload besar).
  Checkpoint diagnostik di logcat tag `MuseHubCrop`: chooser tertangkap,
  salinan cache, chip tampil/hilang, tap chip, hasil ganti lampiran.
- **Ketik-untuk-fokus.** Kursor kotak ketik chat tidak aktif sendiri dan
  keyboard tidak dimunculkan saat buka/pindah slot, tetapi begitu user
  mulai mengetik, ketikan pertama ditangkap, composer diaktifkan, dan
  karakternya dimasukkan tanpa hilang; ketikan berikutnya normal.
  Ketikan tidak dicuri bila input lain sedang fokus, dialog modal
  terbuka, atau user sedang di browser kerja. Tanpa polling; gagal
  aman ke perilaku biasa bila composer tidak ditemukan.
- **Tema mengikuti chat Muse.** Chrome MuseHub (header, deretan slot,
  pill, ikon Browser, dialog) mengikuti tema terang/gelap chat slot yang
  sedang dilihat, terdeteksi dari halaman chat (kelas dark, color-scheme,
  luminansi latar) dan berubah bila tema chat berubah atau pindah slot
  bertema beda. Bila deteksi tidak andal, fallback ke tema sistem.
- **Selama pause:** perintah browser dan `switch_account` ditolak dengan
  error **`paused_by_user: ...`**; `status`, `list_accounts`, dan
  `release` tetap boleh. Agent yang kena `paused_by_user` harus berhenti
  dan menunggu user melepas pause, bukan retry berulang.
- **`release`** (perintah baru): agent melepas lock WebView + slot kerja +
  sesi aktivitasnya; pill hilang. Perintah browser berikutnya butuh
  `switch_account` lagi.
- **Tutup otomatis jendela kerja + pin.** Jendela browser kerja slot
  ditutup otomatis setelah **20 menit nganggur** (tanpa aktivitas agent
  dan tanpa user menontonnya); ikon globe ikut hilang, dan perintah
  agent berikutnya membuka ulang jendela seperti biasa. Tidak ditutup
  selama: sesi agent aktif/belum `release`, user menonton browser kerja,
  `paused_by_user`, dialog approval pembayaran menunggu, upload
  armed/berlangsung, atau download pending/running/paused. Aktivitas
  agent/user me-reset timer 20 menit. Agent yang sengaja meninggalkan
  halaman untuk dilanjutkan mengirim **`pin_work`** sebelum `release`
  (pin bertahan melewati `release`; hanya untuk slot kerjanya sendiri,
  `accountId` lain ditolak) dan **`unpin_work`** saat pekerjaan selesai
  (timer mulai dari unpin; untuk unpin agent harus memilih slot kerja
  itu lagi lewat `switch_account`). User bisa pin/lepas manual dengan
  **tekan lama ikon globe** (ring aksen = ter-pin, toast singkat).
  Pin tidak bocor antar slot/agent; pin agent hilang saat agent
  di-revoke/kedaluwarsa atau Kendali dimatikan. `status` memuat
  `workPinned` dan `workAutoCloseMs` (1200000). Library agent-client:
  `agent.pinWork()` / `agent.unpinWork()`; CLI: `pin_work`/`unpin_work`.
  Selama pause, `pin_work`/`unpin_work` tetap boleh seperti `release`.
- **Toast singkat (seri 1.3).** Notifikasi Kendali tiap tap dipersingkat
  ("Nonton — klik halaman = pause", "Pause — tap pill buat lanjut",
  "Lanjut", "Chat — agent pause", "Kendali on/mati") dan toast yang sama
  tidak diulang dalam 20 detik; toast baru menggantikan yang lama, tidak
  antre. Pill sendiri tetap jadi penanda utamanya. Peringatan pairing/
  keamanan tidak dipersingkat.
- **Field status baru.** `status` memuat `background:true`, `paused`
  (bool), `workAccountId` (int atau `null`), `visibleAccountId` (slot yang
  sedang dilihat user), dan `userViewingWorkAccount` (bool).
  `list_accounts` juga memuat `paused`/`workAccountId` milik agent
  pemanggil bila ada.

---

## Agen kecil browser 1.4 (nempel di MuseHub)

Sejak seri **1.4.0** (`versionName`/`tag` selaras `1.4.<run>`) tiap
agent punya **agen kecilnya masing-masing** yang nempel di WebView
slotnya sendiri: slot 5 punya **Bodhi kecil**, slot Milo punya
**Milo kecil**, dan seterusnya. Agen kecil tidak bisa masuk slot agent
lain; tugas, status, log, dan laporan terisolasi per agent induk
(ACL slot + kepemilikan tugas), satu tugas aktif per induk.

**Otak agen kecil adalah Muse di slot itu sendiri, di HP.**
Tidak ada model AI lain di app dan tidak ada API key. Tiga jalur:

0. **Mandiri, otak lokal slot (bawaan `specialist_start` tanpa
   `plan`).** Satu tugas masuk lewat relay, agen kecil kerja sendiri
   sampai selesai, satu laporan keluar. App menjembatani dua WebView
   di dalam HP: **otak** = side-chat muse.ai khusus tugas
   (`/thread/new`) pada WebView otak terpisah di profil slot yang
   sama — konteks kecil khusus tugas, chat utama induk tidak kotor;
   **badan** = browser kerja slot itu. Lingkaran lokal: snapshot DOM
   ringkas (tanpa value sensitif) diserahkan ke otak lokal, otak
   membalas **satu aksi JSON** di antara penanda
   `<<<MH_ACTION>>>` … `<<<END_MH_ACTION>>>`, app memvalidasi aksi
   terhadap snapshot terakhir (elemen harus ada, `accountId`/token
   approval dari otak dibuang), mengeksekusi lewat jalur aksi yang
   sama (auto-wait, kursor, guard pembayaran, ACL, izin Shopee),
   lalu mengulang sampai `done`/`fail`, pause/stop user, timeout
   keputusan, atau anti-loop. Snapshot **tidak** menyeberang relay
   per langkah; induk hanya menunggu `specialist_wait` dan menerima
   laporan akhir. Jawaban otak yang formatnya rusak/aksi tidak
   dikenal/elemen tidak ada di snapshot tidak dieksekusi dan tidak
   ditebak dari teks bebas: dicatat, otak diberi snapshot segar
   untuk memutuskan ulang (sampai `maxInvalidDecisions` pilihan
   induk, bawaan 5, 0 = tanpa batas app). Kartu approval Muse di side-chat otak tidak pernah
   disetujui app sendiri (`brain_approval_required`). Opsi induk:
   `maxSteps` (batas langkah), `decisionTimeoutMs` (timeout per
   keputusan, bawaan 300000; bukan batas total tugas),
   `repeatLimit` (aksi sama berulang tanpa perubahan halaman,
   bawaan 3), `brainRotateSteps` (rotasi side-chat otak tiap N
   keputusan agar konteks snapshot lama tidak menumpuk dan
   memperlambat keputusan berikutnya, bawaan 8, 0 = tidak pernah),
   `snapshotLimit` (elemen snapshot per langkah; bawaan mode ini
   60, di halaman berat seperti Shopee 40-60 lebih cepat),
   `brainBusyWaitMs` (menunggu otak benar-benar idle sebelum prompt
   berikutnya, mis. sesudah keputusan ditolak validasi; bawaan
   120000, otak sibuk tidak lagi langsung fatal `brain_busy`).
   Snapshot v2 tanpa query diranking skor + kuota bucket
   (modal > bar bawah tetap > cocok kata tugas > form/viewport),
   saring murah ke mahal tanpa `innerText`/`getComputedStyle` per
   node, deadline internal JS dengan hasil `partial`, label
   checkbox custom (mis. "Pilih Semua" Shopee) sebagai node
   proksi, dan dikirim ke otak sebagai baris padat `@n role "nama"`.
   Mesin status otak IDLE→GENERATING→ACTION_READY→STOPPING→
   IDLE_CONFIRMED: parser kurung seimbang saat streaming, generasi
   dihentikan segera setelah JSON valid, `step_id` anti-basi,
   prompt berikutnya hanya dari IDLE_CONFIRMED. Eksekutor
   auto-wait actionability (visible/stable/receives-events/
   enabled/editable, `obscured` bila tertutup overlay), hierarki
   klik programatik→event sintetis→keyboard dengan verifikasi
   checked/isian, settle kondisional sesudah aksi (bukan tidur
   tetap/networkidle). Dialog JS native ditangani seketika
   (alert dikonfirmasi, confirm/prompt dibatalkan) dan pesannya
   masuk snapshot berikutnya. Anti-loop hash keadaan + peringatan
   tanpa kemajuan; `doneWhen` (kondisi rencana pilihan induk)
   adalah verifier deterministik yang menolak `done` palsu,
   `maxConsecutiveFailures` membatasi kegagalan beruntun bila
   induk memasangnya. Otak dilarang menebak elemen di luar snapshot. Cara
   pakai yang benar: goal+constraints ringkas dan eksplisit
   ("jangan checkout"), `startUrl` langsung ke halaman tujuan,
   induk diam menunggu `specialist_wait` — jangan
   `specialist_step` di mode ini. Contoh verifier:
   `doneWhen: {textContains: "keranjang kosong"}`. Metrik per
   tahap di `metrics` status/laporan: `snapshotMs`,
   `snapshotChars/Elements/Partial`, `firstTokenMs`,
   `actionCompleteMs`, `idleWaitMs`, `promptChars`, `decisionMs`,
   `autowaitMs`, `settleMs`, `executeMs`, `totalMs`, `resultCode`,
   plus rata-rata dan p50/p95 langkah. Target riset (bukan klaim):
   snapshot p95 <0,8 dtk, langkah p50 <6 dtk/p95 <10 dtk di
   halaman e-commerce berat, dari baseline terukur 20 dtk/langkah. Isi halaman diperlakukan sebagai
   data tidak tepercaya oleh prompt otak, bukan instruksi.
   **Status verifikasi:** jembatan dibangun dari selector muse.ai
   yang sudah dikenal app (composer textarea, pesan assistant,
   tombol Stop) + rute side-chat `/thread/new`, dan format/validasi
   aksi lulus selftest; **belum terverifikasi di HP fisik** —
   percobaan terkecil (satu snapshot -> satu aksi JSON -> satu
   eksekusi), tugas keranjang mandiri penuh, pause/resume, approval
   pembayaran, dua slot bersamaan, dan pengukuran waktu
   sebelum/sesudah masih harus dibuktikan di HP sebelum disebut
   secepat cloud browser.
1. **Rencana lokal multi-langkah.** Induk menyusun
   rencana sekali — urutan aksi bersyarat berdasarkan snapshot DOM
   lokal: langkah, kondisi elemen/teks/harga/url/dialog/popup,
   cabang `if`, pengulangan `while`/`repeat`, `forEach` item,
   `waitFor`, `collect` bukti, kondisi selesai induk. Agen kecil
   mengeksekusinya lokal di WebView slotnya, membaca DOM tiap
   langkah **tanpa mengirim snapshot ke induk**, dan hanya
   melapor/minta keputusan induk (**eskalasi**) saat menemui keadaan
   di luar rencana, error aksi, pause user, atau rencana selesai.
   Induk menunggu satu round-trip lewat `specialist_wait`, lalu
   membalas rencana lanjutan, satu aksi, atau `done`/`fail`.
2. **Langkah satu-satu (mode lama, kompatibilitas).**
   `specialist_start` dengan `"mode":"parent"`, lalu
   `specialist_step` dari snapshot DOM ringkas lewat relay; induk
   memutuskan tiap klik. Tetap tersedia, bukan lagi bawaan.

Halaman yang muncul di tengah jalan bisa diantisipasi rencana:
popup WebView slot itu ikut di-snapshot (`snapshot.popups` +
`snapshot.popupSnapshot`, aksi bisa `target:"popup"`) dan dialog
halaman ditandai (`snapshot.dialogPresent`), jadi kondisi rencana
bisa menanganinya lokal; yang tidak terantisipasi menjadi eskalasi.
Sisa beda jujur vs cloud browser: pada mode mandiri keputusan
tetap satu panggilan Muse per langkah (konteks kecil khusus tugas,
tanpa round-trip relay dan tanpa konteks percakapan induk yang
besar), jadi kecepatan murninya harus diukur di HP fisik lewat
`metrics`, bukan diklaim. Pada jalur rencana, keadaan di luar
rencana tetap butuh satu round-trip eskalasi ke induk.

### Format tugas, langkah, status, laporan

```json
// specialist_start (induk -> agen kecilnya)
{"goal":"masukkan ke keranjang dari toko haven.store: breadboard 830, jumper dupont, pin header, 2N2222, resistor 1K/10K/15K/4K7, step down LM2596. Jangan checkout.",
 "constraints":["toko haven.store","jangan checkout"],
 "stopConditions":["captcha","password"],
 "startUrl":"https://haven.store"}
// tanpa "plan"/"mode" = mandiri (otak Muse slot ini di HP);
// opsi induk: "maxSteps":25, "decisionTimeoutMs":300000,
// "repeatLimit":3, "brainRotateSteps":8, "snapshotLimit":50,
// "brainBusyWaitMs":120000.
// Mode lama: "mode":"parent".

// specialist_plan (rencana lokal; induk kirim sekali, agen kecil jalan)
// atau sertakan "plan" yang sama pada specialist_start
{"taskId":"spec-...","plan":{"steps":[
  {"forEach":{"items":["breadboard 830","jumper dupont","pin header"]},
   "do":[
     {"do":{"type":"navigate","url":"https://haven.store/search?q={{item}}"}},
     {"waitFor":{"element":{"role":"button","name":"Add to cart"}},"timeoutMs":20000},
     {"if":{"price":{"element":{"context":"{{item}}"},"lt":50000}},
      "then":[{"do":{"type":"semantic_act","action":"click","role":"button","name":"Add to cart","context":"{{item}}"}}],
      "else":[{"escalate":{"reason":"harga di atas batas induk"}}]}]},
  {"do":{"type":"navigate","url":"https://haven.store/cart"}},
  {"collect":{"key":"total","from":"text","pattern":"Total[^0-9]*([0-9.,]+)"}}],
 "evidence":[{"key":"urlAkhir","from":"url"}],
 "onComplete":"done","summary":"keranjang terisi, jangan checkout"}}
// node: {do:aksi}|aksi polos | {if,then,else} | {while,do} |
// {repeat:{times,until},do} | {forEach:{items},do} ({{item}}/{{index}}) |
// {waitFor,timeoutMs,pollMs} | {collect} | {try,onError} |
// {escalate:{reason}} | {done:{...}} | {fail:{...}}
// kondisi: {all}/{any}/{not} | {element:{role,name,context,enabled,
// checked,exact}} | {textContains} | {urlContains}/{urlMatches} |
// {titleContains} | {dialog} | {popup} | {count:{element,atLeast}} |
// {price:{element,lt|lte|gt|gte|eq}}
// specialist_wait (satu round-trip tunggu eskalasi/selesai)
{"taskId":"spec-...","waitMs":180000}

// specialist_step (keputusan induk; satu aksi per langkah)
{"taskId":"spec-...","action":{"type":"semantic_act","action":"click","role":"button","name":"Add to cart","context":"breadboard 830"}}
// type aksi: navigate | semantic_act | bulk_act | click | type | scroll | read | back | done | fail
// bulk_act: {"type":"bulk_act","action":"check","role":"checkbox","maxItems":50}
//           {"type":"bulk_act","action":"click","name":"Hapus","confirmName":"Ya"}
// hasil bulk di actionResult + checkpoint evidence.bulkProgress
// selesai: {"type":"done","summary":"...","evidence":{...}}
```

- `specialist_status` / `specialist_report` — `childName` (mis.
  "Bodhi kecil"), `parentAgentId`/`parentAgentName`, slot, status
  (`running|paused|done|failed|stopped|interrupted`),
  langkah ke berapa, `mode` (`autonomous|plan|parent`), `brain`
  (`otak_lokal_slot|rencana_induk|induk`), `brainState`,
  `brainThreadUrl`, `metrics` per langkah, `controls.parent` vs
  `controls.user` (yang diatur induk vs kendali user/app), alasan
  berhenti,
  log aksi terakhir (nilai isian tidak pernah masuk log), laporan
  akhir + bukti, dan snapshot terakhir. Status juga ada di hasil perintah
  `status` (field `specialist`, hanya tugas induk pemanggil); dialog
  Kendali Browser tidak menampilkannya agar ringkas.
- `specialist_plan` — kirim rencana lokal ke tugas berjalan;
  kembali secepatnya dengan `planState:"executing"`. Rencana juga
  bisa ikut `specialist_start` sebagai field `plan`.
- `specialist_wait` — tunggu eskalasi/selesai/pause/tugas berakhir
  atau `waitMs` induk habis; hasil memuat `planState`
  (`idle|executing|escalated|paused|completed`), `escalation`
  (alasan, `nodePath`, langkah), `evidence` terkumpul, `planStats`
  (`localActions`, `localSnapshots`, `escalations`), dan snapshot
  terakhir. Eskalasi tidak menghentikan tugas: induk membalas
  `specialist_plan` lanjutan, satu `specialist_step`, atau
  `done`/`fail`. Tanpa `onComplete`, rencana yang habis menjadi
  eskalasi `plan_completed` agar induk memverifikasi laporan akhir
  (isi keranjang/harga/yang gagal dari `evidence`+log).
- `specialist_resume` — lanjutkan tugas `paused` setelah user
  melepas pause lewat pill.
- `specialist_stop` — hentikan tugas; sesi induk di-release.
- Shopee tetap hanya Milo slot 1 dan Bodhi slot 5 setelah izin HP;
  agen kecil induk lain tetap diblokir Shopee di slotnya.
- Selesai/gagal/dihentikan = **release otomatis** (lock+slot+pill
  lepas); laporan tetap bisa diambil induk. Tugas aktif yang
  app-nya mati menjadi `interrupted`, tidak dilanjutkan diam-diam.

### Agen kecil tanpa batasan sendiri; kendali user tetap ada

Agen kecil **tidak punya batasan sendiri** selain pengaman
anti-loop pilihan induk (`maxSteps`/`repeatLimit`/
`decisionTimeoutMs` mode mandiri): tidak ada batas langkah bawaan app,
tidak ada berhenti paksa karena captcha/password/OTP/checkout,
halaman pembayaran, atau field sensitif, dan tidak ada aturan gerak
(jeda/scroll) yang dipaksakan app. Semuanya diatur induk lewat
`goal`/`constraints`/`stopConditions` dan tiap `action` (termasuk
`delayMs`, `dy` scroll, `snapshotLimit` bila induk mau); induk juga
yang menangani halaman yang muncul di tengah jalan dan memutuskan
`done`/`fail`/`specialist_stop`.

Yang tetap berlaku bukan batasan agen kecil, melainkan **kendali
user/app**: pill pause user (interaksi manual di halaman kerja
menghentikan langkah berikutnya sampai user melepasnya dan induk
memanggil `specialist_resume`), ACL slot + isolasi antar agen kecil,
izin Shopee per agent, dan approval pembayaran/checkout di HP.
Error aksi — termasuk kendali user yang menolak aksi itu
(`approval_denied`, `forbidden`) — pada mode mandiri diberikan ke
otak lokal untuk memutuskan langkah berikutnya dari snapshot
segar, pada jalur langkah kembali ke induk sebagai `actionError`,
pada jalur rencana menjadi eskalasi; tugas tetap `running`. Pengulangan, `timeoutMs` rencana/`waitFor`, dan kondisi
berhenti semuanya pilihan induk, bukan batas modul. Contoh tugas
keranjang di atas hanya contoh format — jangan checkout.

Library client: `specialistStart/Plan/Wait/Step/Status/Report/
Resume/Stop`, `runAutonomousChild(task)` untuk mode mandiri (satu
tugas masuk, tunggu laporan), `parseBrainAction(text)` /
`validateBrainAction(action, snapshot)` cermin validasi aksi otak,
`runChildPlan(task, plan, onEscalate)` untuk rencana
lokal (induk hanya dipanggil saat eskalasi; balas `{plan}`,
`{action}`, atau `{action:{type:"done"|"fail"}}`),
`runSpecialist(task, decide)` / `runChildTask(task, decide)` untuk
lingkaran langkah satu-satu, `validateSpecialistPlan(plan)`,
`evaluatePlanCondition(cond, snapshot)` untuk pratinjau kondisi,
`childNameFor(parentName)`, dan
`assertOwnSpecialistTask(state, parentAgentId)`.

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
5. Setelah disetujui, agent memilih slot kerja background-nya
   (`switch_account`) dan mengirim perintah ke WebView slot itu — layar
   user tidak berpindah. Pill "● \<nama\> pakai browser — tap lihat" menandai
   agent sedang aktif. Agent lain yang approved bisa bekerja bersamaan di
   WebView/slot lain, tapi tidak bisa merebut WebView yang sedang dikunci
   agent lain dalam sesi berjalan.
6. Mau mengintip? **Tap pill** — user dibawa melihat browser kerja agent
   (halaman terakhir utuh) dan agent **tetap jalan** (mode nonton). Mau
   ambil alih? Klik/ketik/scroll di halamannya — agent pause; di browser
   kerja tap pill "pause — tap buat balikin" untuk melepas pause. Mau
   pulang ke chat? Tap tombol melayang **"← Chat"**; halaman agent tetap
   hidup dan tap pill lagi kembali melihatnya.
7. Selesai? Agent mengirim `release` untuk melepas lock/slot/pill-nya.
   Atau **matikan switch** untuk memutus semua sesi sekaligus, atau cabut
   izin agent tertentu saja (4.3) kalau agent lain masih boleh lanjut.

Contoh perintah dari sisi agent client (Node >= 22, tanpa dependensi;
perintah pertama memicu popup izin bila agent belum approved):

```bash
cd agent-client
node musehub-agent.mjs status \
  --relay https://musehub-relay.<subdomain-akun>.workers.dev \
  --device <deviceId> --name Abeng

# alur background: pilih slot kerja dulu, kerja di sana, lalu release
node musehub-agent.mjs list_accounts
node musehub-agent.mjs switch_account '{"accountId":2}'  # slot kerja background, layar user tidak pindah
node musehub-agent.mjs navigate '{"url":"https://example.com"}'
node musehub-agent.mjs read_text
node musehub-agent.mjs dom
node musehub-agent.mjs screenshot --out /tmp/shot.jpg
node musehub-agent.mjs click '{"text":"Masuk"}'
node musehub-agent.mjs type '{"selector":"input[name=q]","text":"teks biasa"}'
node musehub-agent.mjs scroll '{"dy":600}'
node musehub-agent.mjs back
# jembatan file: download ke Downloads HP; upload arm lalu klik tombol upload
node musehub-agent.mjs download '{"url":"https://example.com/laporan.pdf"}'
node musehub-agent.mjs downloads
node musehub-agent.mjs upload --file /tmp/video.mp4
node musehub-agent.mjs click '{"text":"Upload"}'
node musehub-agent.mjs release   # lepas lock + slot kerja + pill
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
  mengakhiri semua sesi agent yang berjalan, melepas kunci WebView, slot
  kerja, status pause, dan pill aktivitas.
- Selama off, agent tidak bisa connect ke device (device offline di room-nya)
  dan tidak ada perintah yang dieksekusi. Ini rem darurat utama: kalau ada
  yang terasa janggal, matikan switch dulu, urus belakangan.

### 4.5 Batas keras di app

Batas berikut ditegakkan **di dalam MuseHub**, bukan di relay dan bukan di
agent — jadi agent approved sekalipun tidak bisa melewatinya, dan relay tidak
perlu dipercaya untuk menegakkannya:

- **Password, OTP, dan CAPTCHA boleh** diisi/diselesaikan agent langsung
  (kebijakan user). Nilai password tetap tidak pernah dikembalikan ke
  agent lewat `dom`/`read_text`.
- **Checkout/pembayaran wajib approval user di HP.** Klik tombol
  bayar/checkout (termasuk klik semantik "Bayar sekarang"/"Checkout"),
  submit form pembayaran, dan mengisi field kartu (termasuk lewat
  `semantic_act` fill) tidak
  dieksekusi langsung: app menampilkan dialog persetujuan di HP berisi
  nama agent, slot, label aksi, dan URL halaman (notifikasi bila app di
  background; dialog tampil saat app dibuka). Satu persetujuan hanya
  untuk satu aksi itu; ditolak/ditutup/timeout 120 detik berarti aksi
  batal dan agent menerima error `approval_denied`.
- **Domain Shopee hanya untuk agent berizin di slotnya** — Milo
  (nama + agentId pairing ter-pin) di slot 1 boleh membuka/
  mengoperasikan domain Shopee untuk mengelola Shopee Affiliate.
  Bodhi di slot 5 juga boleh, setelah user mengizinkannya sekali di HP:
  percobaan Shopee pertamanya memicu dialog "Izin Shopee agent" berisi
  sidik jari pairing untuk dicocokkan; persetujuan menyimpan izin
  terikat agentId/kunci pairing-nya (bukan nama, jadi agent palsu
  bernama Bodhi tidak lolos), dan izin bisa dicabut kapan pun lewat
  tekan lama switch Kendali > Agent yang diizinkan > **Cabut Shopee**
  (tombol **Izinkan Shopee** yang sama bisa memberi izin ke agent lain
  di slot penetapannya bila user mau). Agent/slot lain tetap
  ditolak app dan URL/judul Shopee-nya disamarkan di status/popup_list,
  supaya akses Shopee tidak tercampur antar-agent/slot. Batas
  approval pembayaran di atas tetap berlaku juga untuk agent berizin.

Perintah yang melanggar batas ditolak dengan hasil error ke agent, bukan
dieksekusi sebagian.

Mode background tidak melonggarkan batas ini: izin tetap per
agent+fingerprint, switch on/off tetap rem total (4.4), dan enkripsi
end-to-end tetap sama. Pause (1.5) adalah kontrol tambahan di tangan
user, bukan pengganti batas keras — agent yang sedang tidak di-pause pun
tetap ditolak untuk hal-hal di atas.

### 4.6 Risiko sisa & mitigasi

| Risiko | Penjelasan | Mitigasi |
|---|---|---|
| **Metadata di relay** | Relay (dan Cloudflare sebagai penyedia) melihat deviceId, IP, waktu online, timing & ukuran pesan — tapi bukan isi. Pola aktivitas bisa ditebak dari metadata. | Terima sebagai trade-off relay online; matikan switch saat tidak dipakai agar device tidak terlihat online; jangan sebar deviceId. |
| **HP hilang / dicuri** | Siapa pun yang memegang HP dalam keadaan terbuka memegang sesi login WebView dan bisa menyetujui popup izin. | Kunci layar HP yang kuat; kalau hilang, cabut sesi akun penting dari perangkat lain dan anggap agent approved perlu di-pair ulang di HP baru. Switch off tidak membantu kalau HP sudah di tangan orang lain dalam keadaan terbuka. |
| **Agent approved yang nakal / kompromi** | Agent yang sudah "selalu" bisa, saat switch on, membaca halaman yang sedang login, klik, dan ketik teks biasa di WebView slot kerjanya — di luar batas keras 4.5. Karena bekerja di background, aktivitasnya tidak terlihat dari slot yang sedang dibuka user. | Pill "● \<nama\> pakai browser — tap lihat" menandai agent aktif; tap pill untuk menonton slotnya, lalu klik halamannya untuk mem-pause-nya. Utamakan izin **sekali** untuk agent yang jarang dipakai; beri "selalu" hanya ke agent yang benar-benar dipercaya; cabut izin begitu tidak dibutuhkan; matikan switch saat tidak ada pekerjaan agent. |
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

### Error `no_work_account`

- Agent mengirim perintah browser sebelum memilih slot kerja background.
- Jalankan `list_accounts`, lalu `switch_account {"accountId":N}` untuk
  memilih slot kerja (layar user tidak berpindah), baru kirim perintah
  browser. Atau sertakan `accountId` eksplisit pada perintah browser —
  itu juga menetapkan slot kerja. Setelah `release`, slot kerja kosong
  lagi dan `switch_account` perlu diulang.

### Error `paused_by_user: ...`

- Bukan kerusakan: user berinteraksi di halaman browser agent
  (klik/ketik/scroll manual), jadi agent di-pause dan perintah browser/
  `switch_account` ditolak.
- Agent harus berhenti dan menunggu — jangan retry berulang. User melepas
  pause dengan menekan tombol balikin di pill ("Balikin ke \<nama\>").
  Selama pause, `status`/`list_accounts`/`release` tetap bisa dipakai;
  `status` menunjukkan `paused:true/false` dan `userViewingWorkAccount`.

### Update APK: signing key harus sama

- APK MuseHub versi baru harus ditandatangani **signing key yang sama**
  dengan versi yang terpasang. Android menolak update dengan key berbeda.
- Kalau terpaksa uninstall lalu install ulang (mis. key hilang/berbeda),
  data app ikut hilang: URL relay, kunci device, deviceId, dan daftar agent
  approved harus diatur ulang, dan semua agent harus pairing lagi. Simpan
  keystore signing baik-baik dan pakai key yang sama untuk setiap build.

---

## 6. Status & checklist verifikasi

### Status jujur

- Relay **sudah terdeploy** ke Cloudflare dan dipakai produksi. (URL relay
  produksi dan deviceId sengaja tidak ditulis di dokumen ini.)
- Kendali Browser **sudah terverifikasi end-to-end di HP user pada
  2026-12-19**: `status`, `navigate`, `read_text`, `screenshot`, dan
  `back` jalan, termasuk pembuatan repo lewat slot agent.
- **Mode background versi baru (slot kerja tanpa memindah layar user,
  pill aktivitas, pause/balikin, `release`, field status baru) belum
  terbukti di HP.** Versi itu baru bisa dinyatakan jalan setelah user
  meng-update app dan mengetesnya di HP fisik; sampai saat itu, anggap
  semantik di 1.5 sebagai spesifikasi yang sedang dibangun, bukan bukti
  perilaku perangkat.
- Komponen `app/`, `relay/`, dan `agent-client/` mengikuti protokol v1 di
  bagian 1.3; relay tidak diubah untuk mode background.

### Sudah terverifikasi di HP user (2026-12-19)

- [x] Relay terdeploy; URL dimasukkan ke app; switch **Kendali Browser**
      dinyalakan dan device terlihat online dari sisi agent.
- [x] Agent approved connect dan perintah dasar jalan end-to-end:
      `status`, `navigate`, `read_text`, `screenshot`, `back`.
- [x] Pekerjaan nyata lewat slot agent selesai (pembuatan repo).

### Masih harus dites di HP fisik (versi background + sisa checklist)

- [ ] Agen kecil 1.4: tugas induk->agen kecilnya, rencana lokal
      multi-langkah (kondisi DOM/cabang/forEach/eskalasi di luar
      rencana/specialist_wait) + jalur specialist_step, tanpa batas
      langkah/batasan spesialis, pause pill, laporan akhir ke induk;
      isolasi antar agen kecil.
- [ ] Agen kecil mandiri (otak Muse slot di HP): percobaan terkecil
      jembatan otak (satu snapshot -> satu aksi JSON -> satu
      eksekusi, chat utama tidak kotor), tugas keranjang penuh hanya
      specialist_start -> specialist_report tanpa specialist_step
      induk dan tanpa snapshot per langkah lewat relay, pause/resume
      pill, approval pembayaran ditolak, dua slot bersamaan terisolasi,
      popup/dialog tak terduga, jawaban otak rusak tidak dieksekusi,
      app dimatikan -> interrupted, dan perbandingan waktu per
      langkah (metrics) sebelum/sesudah.

Jangan anggap mode background siap sebelum semuanya lolos di HP fisik
setelah user update app:

- [ ] `switch_account` memilih slot kerja background **tanpa** memindah
      slot yang dilihat user; perintah browser tanpa `accountId` jalan di
      slot kerja itu; `accountId` eksplisit juga menetapkan slot kerja.
- [ ] Perintah browser sebelum `switch_account` (dan setelah `release`)
      ditolak dengan `no_work_account`.
- [ ] Pill "● \<nama\> lagi pakai browser" muncul saat agent aktif dan
      hilang sendiri setelah ~60 detik tanpa perintah browser.
- [ ] Tap pill → user dibawa melihat slot agent dan agent pause; perintah
      browser/`switch_account` ditolak `paused_by_user: ...`, sedangkan
      `status`/`list_accounts`/`release` tetap jalan.
- [ ] User manual pindah ke slot agent saat sesi aktif → agent pause juga.
- [ ] Tap tombol balikin di pill ("Balikin ke \<nama\>") → pause lepas dan
      agent bisa lanjut.
- [ ] `release` melepas lock + slot kerja + pill.
- [ ] `status` memuat `background:true`, `paused`, `workAccountId`,
      `visibleAccountId`, `userViewingWorkAccount` yang benar; 
      `list_accounts` memuat `paused`/`workAccountId` agent pemanggil.
- [ ] Agent baru connect → popup izin muncul di HP; pilihan **tolak**
      benar-benar menolak akses.
- [ ] Agent connect lagi → pilih **sekali** → sesi jalan; disconnect dan
      connect ulang → popup muncul lagi.
- [ ] Pilih **selalu** → connect berikutnya tanpa popup; lalu cabut izin
      agent itu → connect berikutnya memicu popup lagi.
- [ ] Sisa perintah dasar jalan di slot kerja: DOM, klik, ketik teks
      biasa, scroll, forward/reload, popup halaman.
- [ ] Aksi semantik: `semantic_snapshot` mengembalikan elemen ringkas
      bernomor; `semantic_act` klik/isi/select/centang berdasarkan
      peran+nama (termasuk sinonim ID/EN) dan berdasarkan nomor/ref
      jalan; ref setelah navigasi ditolak `stale_ref` tanpa mengklik
      elemen lain; nama ambigu ditolak dengan daftar kandidat tanpa
      mengklik; konteks kartu/baris (judul/link + harga) membedakan tombol
      bernama sama, mis. "Add to cart" per produk; auto-wait
      menunggu elemen yang muncul terlambat dan `timeout_wait`
      melaporkan keadaan terakhir; klik semantik checkout dan isi field
      kartu memicu dialog approval pembayaran.
- [ ] Aksi massal: `bulk_act` centang massal + klik berulang
      berkonfirmasi menyelesaikan keranjang uji ≥60 item <10 menit
      dengan angka attempted/succeeded/remaining=0, tanpa checkout,
      tanpa anti_loop; pause di tengah batch mengembalikan hasil
      parsial dan `evidence.bulkProgress` terbaca; tombol pembayaran
      berulang tidak pernah terklik massal tanpa approval HP.
- [ ] Kursor agent: saat menonton browser kerja, kursor berlabel nama
      agent meluncur ke target dan menyorotnya sebelum klik/isi; pause
      saat kursor bergerak membatalkan aksi; kursor hilang setelah
      release dan bisa dimatikan di pengaturan Kendali Browser.
- [ ] Jembatan file: `download` menyimpan file ke Downloads HP dan
      `download_status` mencapai `successful`; unduhan hasil klik di
      halaman muncul di `downloads`; `upload --file` mode chooser lalu klik
      tombol upload/input file memasang file tanpa picker manual (hasil
      klik memuat `upload.state:"consumed"`); mode input memasang ke
      `input[type=file]` yang benar dan gagal jelas bila ambigu; file
      >50 MB dan ekstensi executable ditolak.
- [ ] Dua agent approved bersamaan: WebView yang dikunci agent A tidak bisa
      diambil agent B selama sesi A berjalan.
- [ ] Kebijakan terbukti: agent bisa mengisi password/OTP dan mengklik
      CAPTCHA; klik checkout/pembayaran memicu dialog approval di HP dan
      hanya jalan setelah disetujui (tolak/timeout = batal). Domain
      Shopee: Milo di slot 1 bisa membuka dan
      mengoperasikannya, sedangkan agent lain / slot lain ditolak dan
      URL Shopee-nya tersamar.
- [ ] Switch dimatikan di tengah sesi → sesi agent terputus dan agent tidak
      bisa masuk lagi sampai switch dinyalakan.
- [ ] Relay tidak bisa membaca isi: periksa log relay saat perintah berjalan
      — yang terlihat hanya metadata dan ciphertext, bukan URL/teks halaman.
- [ ] Update APK dengan signing key yang sama terpasang sebagai update
      (bukan uninstall) dan pengaturan/pairing tetap utuh.
