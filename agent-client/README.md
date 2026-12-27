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
// type aksi: navigate | semantic_act | click | type | scroll | read | back | done | fail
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
