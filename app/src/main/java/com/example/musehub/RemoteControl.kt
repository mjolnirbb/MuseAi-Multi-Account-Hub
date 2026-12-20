package com.example.musehub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import android.view.View
import android.webkit.WebView
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Remote-control browser MuseHub via relay online (protokol v1).
 *
 * Keamanan ringkas:
 * - Relay hanya perantara: isi perintah/hasil terenkripsi ujung-ke-ujung
 *   AES-256-GCM dengan kunci HKDF-SHA256 dari ECDH P-256 device<->agent.
 * - Device punya 2 keypair P-256 (sign + enc) yang dibuat otomatis.
 *   Private key disimpan di prefs terenkripsi AES-GCM; kunci pembungkusnya
 *   ada di AndroidKeyStore. User tidak mengurus token apa pun.
 * - Agent hanya dilayani setelah user menyetujui popup pairing
 *   ("sekali" = sesi memori 1 jam, "selalu" = tersimpan di prefs).
 * - Anti-replay per agent: seq harus naik terus (tersimpan di prefs supaya
 *   replay lintas restart juga ditolak) dan ts tidak boleh meleset >5 menit.
 *   ts adalah epoch milidetik. seq keluar device juga persisten per agent.
 * - Lock: satu WebView (instance akun utama / popup tertentu) dikunci satu
 *   agent per sesi. Agent lain yang memerintah WebView yang sama langsung
 *   ditolak dengan error "busy" (tanpa antre). Lock lepas saat switch OFF,
 *   agent dicabut/kedaluwarsa, atau idle >5 menit.
 * - Background: tiap agent punya slot kerja sendiri (dipilih lewat
 *   switch_account) dengan browser KERJA WebView terpisah dari WebView
 *   chat slot itu (profil/cookies sama). Perintah agent TIDAK memindah
 *   slot yang sedang dilihat user dan tidak menavigasi chat pergi.
 *   Saat agent aktif, UI menampilkan pill melayang; pill hilang sendiri
 *   setelah 60 detik tanpa perintah browser. User tap pill = MELIHAT
 *   browser kerja agent (halaman terakhir utuh) dalam mode NONTON: agent
 *   TETAP JALAN. Tombol "← Chat" kembali ke chat tanpa membunuh halaman
 *   agent; tap pill lagi kembali melihat browser. Agent baru PAUSE saat
 *   user benar-benar berinteraksi di halaman browser kerja itu
 *   (klik/ketik/scroll manual, bukan tap pill/tombol UI MuseHub);
 *   perintah berikutnya ditolak "paused_by_user" sampai user melepasnya
 *   kembali lewat pill di browser kerja.
 * - Batas keras (password/OTP/kartu, CAPTCHA, tombol pembayaran) ditegakkan
 *   di JS guard + cek domain native sebelum/sesudah. Domain Shopee hanya
 *   boleh dioperasikan agent Milo di slot kerjanya sendiri (akun 1) untuk
 *   mengelola Shopee Affiliate; agent/slot lain tetap ditolak dan URL
 *   Shopee-nya disamarkan, supaya tidak tercampur antar-agent.
 */
object RemoteControl {
    private const val TAG = "RemoteControl"
    private const val PREFS = "hub"
    private const val WRAP_ALIAS = "musehub_remote_wrap"
    private const val SALT = "musehub-remote-v1"
    private const val MAX_TS_SKEW_MS = 5 * 60_000L
    private const val ONCE_TTL_MS = 60 * 60_000L
    private const val LOCK_IDLE_MS = 5 * 60_000L
    /** Pill aktivitas hilang setelah sekian lama tanpa perintah browser. */
    const val ACTIVITY_PILL_MS = 60_000L
    private const val CMD_TIMEOUT_MS = 30_000L
    /** Shopee Affiliate hanya untuk Milo di slot 1; agent/slot lain tetap
     *  diblokir. Nama saja tidak cukup: agentId (sidik jari kunci agent
     *  yang sudah di-pairing) juga harus cocok, supaya agent lain tidak
     *  bisa mengaku bernama Milo. */
    private const val SHOPEE_AGENT_NAME = "Milo"
    private const val SHOPEE_AGENT_ID = "8LYXcdpBWXTNXljc"
    private const val SHOPEE_ACCOUNT_ID = 1
    private const val MAX_WS_MESSAGE = 2 * 1024 * 1024
    private const val NOTIF_CHANNEL = "muse_remote"
    private const val NOTIF_ID = 20_001

    /** URL relay bawaan; bisa diubah lewat tekan-lama switch. */
    const val DEFAULT_RELAY_URL = "https://musehub-relay.dani-ridwan0893.workers.dev"

    data class AgentInfo(val agentId: String, val name: String, val always: Boolean, val expiresAt: Long)

    /** Keadaan aktivitas agent untuk pill melayang di UI. */
    data class ActivityInfo(
        val agentId: String, val agentName: String, val accountId: Int,
        val paused: Boolean, val watching: Boolean, val lastActivityMs: Long
    )

    private class AgentRecord(
        val agentId: String,
        var name: String,
        var signPub: String,
        var encPub: String,
        var always: Boolean,
        var expiresAt: Long // 0 = selalu (tanpa kedaluwarsa)
    )

    private class PendingPair(
        val agentId: String, val name: String,
        val signPub: String, val encPub: String, val atMs: Long,
        val fingerprint: String
    )

    private class LockEntry(val agentId: String, val view: WeakReference<WebView>, var lastUsedMs: Long)

    // Callback ke MainActivity (dipanggil di main thread).
    var onStateChanged: ((connected: Boolean, activeAgentName: String?) -> Unit)? = null
    var onPairRequest: ((agentId: String, name: String, fingerprint: String) -> Unit)? = null
    /** Dipanggil tiap aktivitas/pause agent berubah; UI memperbarui pill. */
    var onActivityChanged: (() -> Unit)? = null
    var currentAccountProvider: (() -> Int)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    // Serial, antrean terbatas: banjir perintah ditolak "busy", bukan menumpuk.
    private val cmdExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(16),
        { r -> Thread(r, "remote-cmd").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )

    @Volatile private var appCtx: Context? = null
    @Volatile private var deviceIdValue: String = ""
    @Volatile private var enabled = false
    @Volatile private var connected = false
    @Volatile private var foreground = false
    @Volatile private var activeAgentName: String? = null

    private val generation = AtomicInteger(0)
    private val loopRunning = AtomicBoolean(false)
    @Volatile private var ws: WsClient? = null

    private val agents = ConcurrentHashMap<String, AgentRecord>()
    private val sessionKeys = ConcurrentHashMap<String, ByteArray>()
    private val pendingPairs = LinkedHashMap<String, PendingPair>()
    // Cooldown setelah user menolak pairing: agent yang sama tidak bisa
    // memicu popup lagi selama 5 menit (anti spam / spoof nama).
    private val pairCooldownUntil = ConcurrentHashMap<String, Long>()
    private val locks = ConcurrentHashMap<String, LockEntry>()
    // Slot kerja background per agent (dipilih agent lewat switch_account).
    private val workAccounts = ConcurrentHashMap<String, Int>()
    // Agent yang sedang di-pause user (ambil alih); nilai = slot kerjanya.
    private val pausedAgents = ConcurrentHashMap<String, Int>()
    // Aktivitas perintah browser terakhir per agent (untuk pill 60 detik).
    private val lastActivityMs = ConcurrentHashMap<String, Long>()
    private val pendingRevokes = LinkedHashMap<String, Boolean>()

    // Kunci device (dimuat/dibuat malas di thread koneksi, bukan main thread).
    @Volatile private var signPriv: PrivateKey? = null
    @Volatile private var encPriv: PrivateKey? = null
    @Volatile private var signPubB64: String = ""
    @Volatile private var encPubB64: String = ""

    private fun prefs(): SharedPreferences =
        appCtx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ init

    @Synchronized
    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        val p = prefs()
        var id = p.getString("remote_device_id", "") ?: ""
        if (!id.matches(Regex("[0-9a-f]{32}"))) {
            val b = ByteArray(16).also { random.nextBytes(it) }
            id = b.joinToString("") { "%02x".format(it) }
            p.edit().putString("remote_device_id", id).commit()
        }
        deviceIdValue = id
        loadAgents()
        val revokes = JSONArray(p.getString("remote_pending_revokes", "[]") ?: "[]")
        for (i in 0 until revokes.length()) pendingRevokes[revokes.optString(i)] = true
        enabled = p.getBoolean("remote_enabled", false) && relayUrl().isNotBlank()
        if (enabled) startLoop()
    }

    fun deviceId(): String = deviceIdValue
    fun isEnabled(): Boolean = enabled
    fun isConnected(): Boolean = connected
    fun activeAgent(): String? = activeAgentName
    fun relayUrl(): String = appCtx?.let { prefs().getString("remote_relay_url", DEFAULT_RELAY_URL) ?: DEFAULT_RELAY_URL }
        ?: DEFAULT_RELAY_URL

    fun setForeground(fg: Boolean) {
        foreground = fg
        if (fg) drainPendingPairRequests()
    }

    /** Panggil saat activity kembali ke depan: tampilkan pairing yang menunggu. */
    fun drainPendingPairRequests() {
        val cb = onPairRequest ?: return
        val now = System.currentTimeMillis()
        val ready: List<PendingPair>
        synchronized(pendingPairs) {
            pendingPairs.entries.removeAll { now - it.value.atMs > 10 * 60_000L }
            ready = pendingPairs.values.toList()
        }
        ready.forEach { cb(it.agentId, it.name, it.fingerprint) }
    }

    // ------------------------------------------------------------- on / off

    /** Mengembalikan false bila URL relay kosong (switch harus kembali off). */
    fun setEnabled(on: Boolean): Boolean {
        if (on && relayUrl().isBlank()) return false
        if (on == enabled) {
            if (on) startLoop()
            return true
        }
        enabled = on
        prefs().edit().putBoolean("remote_enabled", on).apply()
        generation.incrementAndGet()
        if (on) {
            startLoop()
        } else {
            // OFF = putus WS, tolak semua, sesi agent dibatalkan.
            ws?.close()
            ws = null
            connected = false
            activeAgentName = null
            locks.clear()
            workAccounts.clear()
            pausedAgents.clear()
            lastActivityMs.clear()
            sessionKeys.clear()
            synchronized(pendingPairs) { pendingPairs.clear() }
            agents.entries.removeAll { !it.value.always }
            notifyState()
        }
        return true
    }

    fun isValidRelayUrl(url: String): Boolean =
        url.isBlank() || try {
            buildWsUri(url)
            true
        } catch (e: Exception) {
            false
        }

    fun setRelayUrl(url: String) {
        val clean = url.trim()
        if (clean == relayUrl()) return
        prefs().edit().putString("remote_relay_url", clean).apply()
        if (enabled) {
            if (clean.isBlank()) {
                setEnabled(false)
            } else {
                generation.incrementAndGet()
                ws?.close() // loop akan menyambung ulang ke URL baru
                startLoop()
            }
        }
    }

    private fun notifyState() {
        val cb = onStateChanged ?: return
        val c = connected
        val name = activeAgentName
        mainHandler.post { cb(c, name) }
    }

    // ---------------------------------------------------------------- agents

    fun approvedAgents(): List<AgentInfo> {
        pruneExpired()
        return agents.values
            .sortedBy { it.name.lowercase() }
            .map { AgentInfo(it.agentId, it.name, it.always, it.expiresAt) }
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        agents.entries.removeAll { e ->
            val expired = !e.value.always && e.value.expiresAt in 1..now
            if (expired) {
                sessionKeys.remove(e.key)
                clearAgentSession(e.key)
            }
            expired
        }
    }

    private fun loadAgents() {
        try {
            val arr = JSONArray(prefs().getString("remote_agents", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val rec = AgentRecord(
                    o.getString("agentId"), o.optString("name", "Agent"),
                    o.getString("signPub"), o.getString("encPub"),
                    always = true, expiresAt = 0L
                )
                agents[rec.agentId] = rec
            }
        } catch (e: Exception) {
            Log.w(TAG, "gagal memuat agent tersimpan: ${e.message}")
        }
    }

    private fun persistAgents() {
        val arr = JSONArray()
        agents.values.filter { it.always }.forEach {
            arr.put(
                JSONObject()
                    .put("agentId", it.agentId).put("name", it.name)
                    .put("signPub", it.signPub).put("encPub", it.encPub)
            )
        }
        prefs().edit().putString("remote_agents", arr.toString()).commit()
    }

    private fun persistPendingRevokes() {
        val arr = JSONArray()
        synchronized(pendingRevokes) { pendingRevokes.keys.forEach { arr.put(it) } }
        prefs().edit().putString("remote_pending_revokes", arr.toString()).commit()
    }

    /** Sidik jari pendek dari kedua public key agent, untuk dicocokkan user. */
    private fun agentFingerprint(signPub: String, encPub: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest((signPub + "|" + encPub).toByteArray(Charsets.UTF_8))
            digest.take(8).joinToString("") { "%02x".format(it) }
                .uppercase().chunked(4).joinToString("-")
        } catch (e: Exception) {
            "????-????-????-????"
        }
    }

    /** Keputusan user dari popup pairing. */
    fun decidePair(agentId: String, approve: Boolean, always: Boolean) {
        val pending = synchronized(pendingPairs) { pendingPairs.remove(agentId) }
        // Pending sudah tidak ada (mis. switch dimatikan saat dialog terbuka):
        // jangan kirim keputusan; agent akan meminta pairing lagi.
        if (pending == null) return
        if (!approve) {
            pairCooldownUntil[agentId] = System.currentTimeMillis() + 5 * 60_000L
        }
        if (approve) {
            val old = agents[agentId]
            val keysChanged = old != null && (old.signPub != pending.signPub || old.encPub != pending.encPub)
            if (keysChanged) resetSeq(agentId)
            agents[agentId] = AgentRecord(
                agentId, pending.name, pending.signPub, pending.encPub,
                always = always,
                expiresAt = if (always) 0L else System.currentTimeMillis() + ONCE_TTL_MS
            )
            sessionKeys.remove(agentId)
            if (always) persistAgents()
            activeAgentName = pending.name
            notifyState()
        }
        sendSigned(
            JSONObject()
                .put("t", "pair_decision").put("agentId", agentId)
                .put("approve", approve).put("always", approve && always),
            "pair_decision|$deviceIdValue|$agentId|$approve|${approve && always}"
        )
    }

    fun revokeAgent(agentId: String) {
        agents.remove(agentId)
        sessionKeys.remove(agentId)
        clearAgentSession(agentId)
        persistAgents()
        synchronized(pendingPairs) { pendingPairs.remove(agentId) }
        if (activeAgentName != null && agents.values.none { it.name == activeAgentName }) {
            activeAgentName = null
            notifyState()
        }
        // Kirim sekarang bila terhubung; bila tidak, antre untuk auth_ok berikutnya.
        val sent = sendSigned(
            JSONObject().put("t", "revoke_agent").put("agentId", agentId),
            "revoke_agent|$deviceIdValue|$agentId"
        )
        if (!sent) {
            synchronized(pendingRevokes) { pendingRevokes[agentId] = true }
            persistPendingRevokes()
        }
    }

    private fun releaseLocks(agentId: String) {
        locks.entries.removeAll { it.value.agentId == agentId }
    }

    /** Lepas seluruh sesi background agent: lock, slot kerja, pause, aktivitas. */
    private fun clearAgentSession(agentId: String) {
        releaseLocks(agentId)
        workAccounts.remove(agentId)
        pausedAgents.remove(agentId)
        lastActivityMs.remove(agentId)
        notifyActivity()
    }

    private fun notifyActivity() {
        val cb = onActivityChanged ?: return
        mainHandler.post { cb() }
    }

    private fun markActivity(agent: AgentRecord) {
        lastActivityMs[agent.agentId] = System.currentTimeMillis()
        activeAgentName = agent.name
        notifyActivity()
    }

    fun isPaused(agentId: String): Boolean = pausedAgents.containsKey(agentId)

    /**
     * Agent paling baru aktif yang pill-nya harus tampil, atau null.
     * Pill tampil selama sesi belum dilepas dan perintah browser terakhir
     * < ACTIVITY_PILL_MS lalu; agent yang di-pause user tetap tampil
     * (sebagai tombol balikin) sampai dilepas/di-release/switch off.
     */
    fun activitySnapshot(): ActivityInfo? {
        if (!enabled) return null
        val now = System.currentTimeMillis()
        return lastActivityMs.entries
            .filter { (agentId, at) ->
                agents.containsKey(agentId) && workAccounts.containsKey(agentId) &&
                    (pausedAgents.containsKey(agentId) ||
                        Hub.workBrowserVisibleAccountId == workAccounts[agentId] ||
                        now - at < ACTIVITY_PILL_MS)
            }
            .maxByOrNull { it.value }
            ?.let { (agentId, at) ->
                ActivityInfo(
                    agentId, agents[agentId]?.name ?: "Agent",
                    workAccounts[agentId] ?: -1,
                    pausedAgents.containsKey(agentId),
                    Hub.workBrowserVisibleAccountId == (workAccounts[agentId] ?: -1),
                    at
                )
            }
    }

    /**
     * User membuka slot [accountId] sendiri (tap avatar / tap pill).
     * Ini mode NONTON: agent TIDAK di-pause dan tetap jalan, seperti user
     * berada di browser Muse. Pause hanya dari interaksi di halaman
     * (lihat onUserInteractedWithPage).
     */
    fun onUserOpenedAccount(accountId: Int) {
        // User menonton: segarkan jendela pill supaya setelah balik ke chat
        // pill tetap tampil dan bisa tap lagi buat lihat browser (bolak-balik).
        workAccounts.forEach { (agentId, workId) ->
            if (workId == accountId && agents.containsKey(agentId)) {
                lastActivityMs[agentId] = System.currentTimeMillis()
            }
        }
        notifyActivity()
    }

    /**
     * User tap "← Chat" dari browser agent. Pill TIDAK hilang karena ini:
     * jendela aktivitas disegarkan, sesi/pause tidak berubah, tap pill
     * membawa user kembali melihat browser dalam mode nonton.
     */
    fun onUserReturnedToChat(accountId: Int) {
        workAccounts.forEach { (agentId, workId) ->
            if (workId == accountId && agents.containsKey(agentId)) {
                lastActivityMs[agentId] = System.currentTimeMillis()
            }
        }
        notifyActivity()
    }

    /**
     * User benar-benar berinteraksi di halaman WebView slot [accountId]
     * (klik/ketik/scroll manual). Bila slot itu slot kerja agent yang
     * sesinya aktif, agent di-pause: user mengambil alih browsernya.
     * Tap pill/tombol UI MuseHub tidak lewat sini.
     */
    fun onUserInteractedWithPage(accountId: Int) {
        val now = System.currentTimeMillis()
        var changed = false
        workAccounts.forEach { (agentId, workId) ->
            if (workId == accountId && agents.containsKey(agentId)) {
                val at = lastActivityMs[agentId] ?: 0L
                val sessionActive = pausedAgents.containsKey(agentId) ||
                    now - at < LOCK_IDLE_MS ||
                    locks.values.any { it.agentId == agentId }
                if (sessionActive && pausedAgents.put(agentId, accountId) == null) {
                    changed = true
                    Log.i(TAG, "agent $agentId di-pause user (interaksi di halaman slot $accountId)")
                }
            }
        }
        if (changed) notifyActivity()
    }

    /** User melepas pause lewat pill: agent boleh lanjut di background. */
    fun resumeAgent(agentId: String) {
        if (pausedAgents.remove(agentId) != null) {
            // Segarkan jendela pill supaya user melihat agent jalan lagi.
            lastActivityMs[agentId] = System.currentTimeMillis()
            Log.i(TAG, "agent $agentId dilanjutkan user")
            notifyActivity()
        }
    }

    private fun resetSeq(agentId: String) {
        prefs().edit()
            .remove("remote_seq_in_$agentId")
            .remove("remote_seq_out_$agentId")
            .commit()
    }

    // ------------------------------------------------------------ kripto util

    private fun b64u(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun b64uDecode(s: String): ByteArray {
        var t = s.trim().replace('-', '+').replace('_', '/')
        while (t.length % 4 != 0) t += "="
        return Base64.getDecoder().decode(t)
    }

    private fun genEcKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()

    private fun parseEcPublic(spkiB64u: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b64uDecode(spkiB64u)))

    private fun parseEcPrivate(pkcs8: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    private fun wrapKey(): javax.crypto.SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            (ks.getEntry(WRAP_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        } catch (e: Exception) {
            // Kunci pembungkus rusak/terinvalidasi: hapus dan buat baru
            // (identitas device akan dibuat ulang oleh ensureKeys).
            Log.w(TAG, "kunci pembungkus tidak bisa dibuka, membuat baru: ${e.message}")
            try { ks.deleteEntry(WRAP_ALIAS) } catch (_: Exception) { }
        }
        val gen = javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun wrapPrivate(priv: PrivateKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val ct = cipher.doFinal(priv.encoded)
        return b64u(cipher.iv) + "." + b64u(ct)
    }

    private fun unwrapPrivate(stored: String): PrivateKey {
        val parts = stored.split(".")
        require(parts.size == 2) { "format kunci tersimpan rusak" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, b64uDecode(parts[0])))
        return parseEcPrivate(cipher.doFinal(b64uDecode(parts[1])))
    }

    /**
     * Pastikan keypair device ada. Bila kunci tersimpan tidak bisa dibuka
     * (mis. AndroidKeyStore ter-reset), buat identitas kunci baru dan cabut
     * semua persetujuan lama karena jangkar kepercayaannya berubah.
     */
    @Synchronized
    private fun ensureKeys() {
        if (signPriv != null && encPriv != null) return
        val p = prefs()
        val sPub = p.getString("remote_sign_pub", "") ?: ""
        val ePub = p.getString("remote_enc_pub", "") ?: ""
        val sPriv = p.getString("remote_sign_priv", "") ?: ""
        val ePriv = p.getString("remote_enc_priv", "") ?: ""
        if (sPub.isNotEmpty() && ePub.isNotEmpty() && sPriv.isNotEmpty() && ePriv.isNotEmpty()) {
            try {
                signPriv = unwrapPrivate(sPriv)
                encPriv = unwrapPrivate(ePriv)
                signPubB64 = sPub
                encPubB64 = ePub
                return
            } catch (e: Exception) {
                Log.w(TAG, "kunci device tidak bisa dibuka, membuat baru: ${e.message}")
                agents.clear()
                sessionKeys.clear()
                persistAgents()
            }
        }
        val sign = genEcKeyPair()
        val enc = genEcKeyPair()
        signPriv = sign.private
        encPriv = enc.private
        signPubB64 = b64u(sign.public.encoded) // SPKI DER
        encPubB64 = b64u(enc.public.encoded)
        p.edit()
            .putString("remote_sign_pub", signPubB64)
            .putString("remote_enc_pub", encPubB64)
            .putString("remote_sign_priv", wrapPrivate(sign.private))
            .putString("remote_enc_priv", wrapPrivate(enc.private))
            .commit()
    }

    /** ECDSA P-256 SHA256, hasil raw r||s (konversi dari DER JCA). */
    private fun signRaw(message: String): String {
        ensureKeys()
        val der = Signature.getInstance("SHA256withECDSA").apply {
            initSign(signPriv)
            update(message.toByteArray(Charsets.UTF_8))
        }.sign()
        return b64u(derToRaw(der))
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        var i = 0
        require(der[i++] == 0x30.toByte()) { "DER tidak valid" }
        var len = der[i++].toInt() and 0xFF
        if (len and 0x80 != 0) { // long-form length (tidak lazim untuk P-256)
            val n = len and 0x7F
            len = 0
            repeat(n) { len = (len shl 8) or (der[i++].toInt() and 0xFF) }
        }
        fun readInt(): ByteArray {
            require(der[i++] == 0x02.toByte()) { "DER INTEGER tidak valid" }
            val l = der[i++].toInt() and 0xFF
            var v = der.copyOfRange(i, i + l)
            i += l
            while (v.size > 32 && v[0] == 0.toByte()) v = v.copyOfRange(1, v.size)
            require(v.size <= 32) { "komponen ECDSA terlalu panjang" }
            return ByteArray(32 - v.size) + v
        }
        return readInt() + readInt()
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(salt, ikm)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            t = hmac(prk, t + info + byteArrayOf(counter.toByte()))
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun sessionKey(agent: AgentRecord): ByteArray =
        sessionKeys.getOrPut(agent.agentId) {
            ensureKeys()
            val secret = KeyAgreement.getInstance("ECDH").apply {
                init(encPriv)
                doPhase(parseEcPublic(agent.encPub), true)
            }.generateSecret()
            // Samakan dengan WebCrypto deriveBits(256): koordinat X 32 byte.
            val ikm = when {
                secret.size == 32 -> secret
                secret.size < 32 -> ByteArray(32 - secret.size) + secret
                else -> secret.copyOfRange(secret.size - 32, secret.size)
            }
            hkdf(
                ikm,
                SALT.toByteArray(Charsets.UTF_8),
                "$deviceIdValue|${agent.agentId}".toByteArray(Charsets.UTF_8),
                32
            )
        }

    private fun aad(agentId: String, from: String): ByteArray =
        "$SALT|$deviceIdValue|$agentId|$from".toByteArray(Charsets.UTF_8)

    private fun encryptFor(agent: AgentRecord, plaintext: JSONObject): JSONObject {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey(agent), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad(agent.agentId, deviceIdValue))
        val ct = cipher.doFinal(plaintext.toString().toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("t", "msg").put("from", deviceIdValue).put("to", agent.agentId)
            .put("iv", b64u(iv)).put("ct", b64u(ct))
    }

    private fun decryptFrom(agent: AgentRecord, ivB64: String, ctB64: String): JSONObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey(agent), "AES"),
            GCMParameterSpec(128, b64uDecode(ivB64))
        )
        cipher.updateAAD(aad(agent.agentId, agent.agentId))
        val pt = cipher.doFinal(b64uDecode(ctB64))
        return JSONObject(String(pt, Charsets.UTF_8))
    }

    // ------------------------------------------------------- kirim ke relay

    private fun sendJson(obj: JSONObject): Boolean {
        val client = ws ?: return false
        if (!connected && obj.optString("t") != "auth") return false
        return try {
            client.sendText(obj.toString())
            true
        } catch (e: Exception) {
            Log.w(TAG, "gagal kirim: ${e.message}")
            false
        }
    }

    /** Tambahkan sig lalu kirim. False bila sedang tidak terhubung. */
    private fun sendSigned(obj: JSONObject, signOver: String): Boolean {
        if (!connected) return false
        return try {
            obj.put("sig", signRaw(signOver))
            sendJson(obj)
        } catch (e: Exception) {
            Log.w(TAG, "gagal menandatangani/kirim: ${e.message}")
            false
        }
    }

    @Synchronized
    private fun sendResult(agent: AgentRecord, id: Any?, ok: Boolean, data: JSONObject?, error: String?) {
        try {
            val seq = prefs().getLong("remote_seq_out_${agent.agentId}", 0L) + 1
            prefs().edit().putLong("remote_seq_out_${agent.agentId}", seq).commit()
            val pt = JSONObject()
                .put("seq", seq)
                .put("ts", System.currentTimeMillis())
                .put("kind", "result")
                .put("id", id ?: JSONObject.NULL)
                .put("ok", ok)
            if (ok) pt.put("data", data ?: JSONObject()) else pt.put("error", error ?: "error")
            sendJson(encryptFor(agent, pt))
        } catch (e: Exception) {
            Log.w(TAG, "gagal mengirim hasil: ${e.message}")
        }
    }

    // ------------------------------------------------------------ koneksi WS

    private fun startLoop() {
        if (!loopRunning.compareAndSet(false, true)) return
        Thread({
            var backoffMs = 1_000L
            try {
                while (enabled) {
                    val gen = generation.get()
                    try {
                        ensureKeys()
                        val client = WsClient(buildWsUri(relayUrl()))
                        ws = client
                        client.connect()
                        Log.i(TAG, "WS tersambung, menunggu challenge")
                        val authedAt = AtomicReference(0L)
                        val pingThread = Thread({
                            var lastPing = System.currentTimeMillis()
                            val started = System.currentTimeMillis()
                            while (!client.closed && gen == generation.get() && enabled) {
                                Thread.sleep(5_000)
                                val now = System.currentTimeMillis()
                                if (authedAt.get() == 0L && now - started > 15_000) {
                                    Log.w(TAG, "auth tidak selesai 15 dtk, putus")
                                    client.close()
                                    break
                                }
                                if (now - lastPing >= 25_000) {
                                    lastPing = now
                                    try { client.sendPing() } catch (e: Exception) { client.close(); break }
                                }
                            }
                        }, "remote-ping").apply { isDaemon = true }
                        pingThread.start()
                        client.readLoop { text -> onRelayMessage(text, gen, authedAt) }
                    } catch (e: Exception) {
                        if (enabled && gen == generation.get()) {
                            Log.w(TAG, "koneksi relay gagal/putus: ${e.message}")
                        }
                    } finally {
                        if (ws != null && gen == generation.get()) ws = null
                        if (connected) {
                            connected = false
                            activeAgentName = null
                            notifyState()
                        }
                    }
                    if (!enabled) break
                    if (gen != generation.get()) {
                        backoffMs = 1_000L
                        continue // URL berubah / toggle: sambung ulang segera
                    }
                    // Backoff 1 dtk -> maks 30 dtk + jitter, bisa diinterupsi toggle.
                    val sleepMs = backoffMs + random.nextInt(500)
                    backoffMs = minOf(backoffMs * 2, 30_000L)
                    var slept = 0L
                    while (enabled && gen == generation.get() && slept < sleepMs) {
                        Thread.sleep(200)
                        slept += 200
                    }
                    if (connected) backoffMs = 1_000L
                }
            } finally {
                loopRunning.set(false)
                if (enabled) startLoop()
            }
        }, "remote-ws").apply { isDaemon = true }.start()
    }

    /**
     * relayUrl user (https/http/wss/ws, boleh tanpa skema = https) ->
     * endpoint WS <relay>/ws?room=<deviceId>. Path yang sudah berakhiran
     * /ws dipakai apa adanya.
     */
    private fun buildWsUri(raw: String): URI {
        var s = raw.trim()
        require(s.isNotEmpty()) { "URL relay kosong" }
        s = when {
            s.startsWith("https://", true) -> "wss://" + s.substring(8)
            s.startsWith("http://", true) -> "ws://" + s.substring(7)
            s.startsWith("wss://", true) || s.startsWith("ws://", true) -> s
            else -> "wss://$s"
        }
        val uri = URI(s)
        require(!uri.host.isNullOrEmpty()) { "URL relay tidak valid: $raw" }
        val basePath = (uri.path ?: "").trimEnd('/')
        val path = if (basePath.endsWith("/ws")) basePath else "$basePath/ws"
        val query = if (uri.query.isNullOrEmpty()) "room=$deviceIdValue" else "${uri.query}&room=$deviceIdValue"
        return URI(uri.scheme.lowercase(), null, uri.host, uri.port, path, query, null)
    }

    private fun onRelayMessage(text: String, gen: Int, authedAt: AtomicReference<Long>) {
        if (gen != generation.get() || !enabled) return
        val obj = try { JSONObject(text) } catch (e: Exception) { return }
        when (obj.optString("t")) {
            "challenge" -> {
                val nonce = obj.optString("nonce")
                if (nonce.isEmpty()) return
                try {
                    val auth = JSONObject()
                        .put("t", "auth").put("role", "device").put("deviceId", deviceIdValue)
                        .put("signPub", signPubB64).put("encPub", encPubB64)
                        .put("sig", signRaw("auth|device|$deviceIdValue||$nonce"))
                    ws?.sendText(auth.toString())
                } catch (e: Exception) {
                    Log.w(TAG, "gagal menjawab challenge: ${e.message}")
                    ws?.close()
                }
            }
            "auth_ok" -> {
                connected = true
                authedAt.set(System.currentTimeMillis())
                Log.i(TAG, "auth_ok, agents=${obj.optJSONArray("agents")}")
                notifyState()
                // Kirim pencabutan yang tertunda saat offline.
                val toRevoke: List<String>
                synchronized(pendingRevokes) {
                    toRevoke = pendingRevokes.keys.toList()
                    pendingRevokes.clear()
                }
                if (toRevoke.isNotEmpty()) {
                    persistPendingRevokes()
                    toRevoke.forEach { agentId ->
                        sendSigned(
                            JSONObject().put("t", "revoke_agent").put("agentId", agentId),
                            "revoke_agent|$deviceIdValue|$agentId"
                        )
                    }
                }
            }
            "pair_request" -> if (connected) onPairRequestMessage(obj)
            "msg" -> if (connected) onEncryptedMessage(obj)
            else -> Log.i(TAG, "pesan relay diabaikan t=${obj.optString("t")}")
        }
    }

    private fun onPairRequestMessage(obj: JSONObject) {
        val agentId = obj.optString("agentId")
        val name = obj.optString("name", "Agent").take(60).ifBlank { "Agent" }
        val signPub = obj.optString("signPub")
        val encPub = obj.optString("encPub")
        if (agentId.isEmpty() || signPub.isEmpty() || encPub.isEmpty()) return
        try {
            parseEcPublic(signPub)
            parseEcPublic(encPub)
        } catch (e: Exception) {
            Log.w(TAG, "pair_request dengan public key tidak valid dari $agentId")
            return
        }
        pruneExpired()
        val cooldown = pairCooldownUntil[agentId] ?: 0L
        if (cooldown > System.currentTimeMillis() && agents[agentId] == null) {
            // Baru ditolak user: jangan tampilkan popup lagi, jawab tolak
            // supaya agent tidak menunggu.
            sendSigned(
                JSONObject().put("t", "pair_decision").put("agentId", agentId)
                    .put("approve", false).put("always", false),
                "pair_decision|$deviceIdValue|$agentId|false|false"
            )
            return
        }
        val existing = agents[agentId]
        if (existing != null && existing.signPub == signPub && existing.encPub == encPub) {
            // Sudah disetujui (selalu / sekali masih berlaku) dengan kunci sama:
            // setujui ulang tanpa mengganggu user.
            existing.name = name
            if (existing.always) persistAgents()
            sendSigned(
                JSONObject().put("t", "pair_decision").put("agentId", agentId)
                    .put("approve", true).put("always", existing.always),
                "pair_decision|$deviceIdValue|$agentId|true|${existing.always}"
            )
            return
        }
        val fingerprint = agentFingerprint(signPub, encPub)
        synchronized(pendingPairs) {
            pendingPairs[agentId] =
                PendingPair(agentId, name, signPub, encPub, System.currentTimeMillis(), fingerprint)
        }
        val cb = onPairRequest
        if (foreground && cb != null) {
            mainHandler.post { cb(agentId, name, fingerprint) }
        } else {
            // Activity tidak di depan: simpan pending (ditampilkan saat
            // onResume) + notifikasi sederhana supaya user tahu.
            showPairNotification(name)
        }
    }

    private fun showPairNotification(name: String) {
        try {
            val ctx = appCtx ?: return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(NOTIF_CHANNEL, "Kendali Browser", NotificationManager.IMPORTANCE_HIGH)
                        .apply { description = "Permintaan izin kendali browser dari agent" }
                )
            }
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                ctx, NOTIF_ID, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(ctx, NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Kendali Browser")
                .setContentText("$name mau kendalikan browser?")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "notifikasi pairing gagal: ${e.message}")
        }
    }

    private fun onEncryptedMessage(obj: JSONObject) {
        val from = obj.optString("from")
        val to = obj.optString("to")
        if (from.isEmpty() || (to.isNotEmpty() && to != deviceIdValue && to != "device")) return
        val agent = agents[from] ?: run {
            Log.w(TAG, "msg dari agent tidak disetujui: $from")
            return
        }
        val pt = try {
            decryptFrom(agent, obj.optString("iv"), obj.optString("ct"))
        } catch (e: Exception) {
            Log.w(TAG, "dekripsi msg dari $from gagal: ${e.message}")
            return
        }
        val id: Any? = if (pt.has("id") && !pt.isNull("id")) pt.get("id") else null
        val kind = pt.optString("kind", "cmd")
        if (kind == "result") return
        val cmd = pt.optString("cmd")
        val args = pt.optJSONObject("args") ?: JSONObject()
        val seq = pt.optLong("seq", -1)
        val ts = pt.optLong("ts", 0)
        val now = System.currentTimeMillis()

        if (seq < 0 || kotlin.math.abs(now - ts) > MAX_TS_SKEW_MS) {
            sendResult(agent, id, false, null, "replay_or_clock: seq/ts tidak valid")
            return
        }
        val lastSeq = prefs().getLong("remote_seq_in_${agent.agentId}", 0L)
        if (seq <= lastSeq) {
            sendResult(agent, id, false, null, "replay: seq tidak naik")
            return
        }
        prefs().edit().putLong("remote_seq_in_${agent.agentId}", seq).commit()

        if (!agent.always && agent.expiresAt in 1..now) {
            agents.remove(agent.agentId)
            sessionKeys.remove(agent.agentId)
            clearAgentSession(agent.agentId)
            sendResult(agent, id, false, null, "pairing_expired: izin sekali sudah kedaluwarsa")
            return
        }
        if (cmd.isEmpty()) {
            sendResult(agent, id, false, null, "unknown_command: (kosong)")
            return
        }
        activeAgentName = agent.name
        notifyState()
        try {
            cmdExecutor.execute {
                val started = System.currentTimeMillis()
                try {
                    val data = executeCommand(agent, cmd, args, started + CMD_TIMEOUT_MS)
                    // Bila izin dicabut di tengah perintah, hasil tidak dikirim.
                    if (agents[agent.agentId] === agent) sendResult(agent, id, true, data, null)
                } catch (e: CmdException) {
                    if (agents[agent.agentId] === agent) sendResult(agent, id, false, null, e.message)
                } catch (e: Exception) {
                    Log.w(TAG, "perintah $cmd gagal: ${e.message}")
                    if (agents[agent.agentId] === agent) {
                        sendResult(agent, id, false, null, "error: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            sendResult(agent, id, false, null, "busy")
        }
    }

    private class CmdException(message: String) : Exception(message)
    private fun fail(message: String): Nothing = throw CmdException(message)

    // ------------------------------------------------------------- perintah
    //
    // Semua perintah dieksekusi serial di satu thread "remote-cmd" (hasil
    // async dikirim balik terenkripsi), pekerjaan WebView-nya di main thread.
    // Karena serial, "busy" untuk agent lain dikembalikan setelah perintah
    // yang sedang jalan selesai (maks timeout 30 dtk), bukan antre perintahnya.

    private class Target(val accountId: Int, val target: String, val popupIndex: Int, val view: WebView)

    private fun <T> onMain(deadline: Long, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val result = AtomicReference<T?>()
        val error = AtomicReference<Throwable?>()
        mainHandler.post {
            try { result.set(block()) } catch (e: Throwable) { error.set(e) } finally { latch.countDown() }
        }
        val wait = deadline - System.currentTimeMillis()
        if (wait <= 0 || !latch.await(wait, TimeUnit.MILLISECONDS)) fail("timeout")
        error.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }

    private fun isShopeeHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h.contains("shopee.") || h == "shopee"
    }

    private fun isShopeeUrl(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        return try { isShopeeHost(URI(url).host) } catch (e: Exception) { false }
    }

    private fun canUseShopee(agent: AgentRecord, accountId: Int): Boolean =
        accountId == SHOPEE_ACCOUNT_ID &&
            agent.agentId == SHOPEE_AGENT_ID &&
            agent.name.equals(SHOPEE_AGENT_NAME, ignoreCase = true)

    /** URL aman ditampilkan ke agent: path/query Shopee disembunyikan,
     *  kecuali untuk Milo di slot Shopee-nya sendiri. */
    private fun displayUrl(url: String?, revealShopee: Boolean = false): String {
        if (url.isNullOrEmpty()) return ""
        if (revealShopee || !isShopeeUrl(url)) return url
        return try {
            val u = URI(url)
            "${u.scheme}://${u.host}/"
        } catch (e: Exception) { "https://shopee/" }
    }

    private fun acquireLock(agent: AgentRecord, t: Target) {
        val now = System.currentTimeMillis()
        locks.entries.removeAll { now - it.value.lastUsedMs > LOCK_IDLE_MS || it.value.view.get() == null }
        val key = "${t.accountId}|${t.target}|${System.identityHashCode(t.view)}"
        val existing = locks[key]
        if (existing != null && existing.view.get() === t.view && existing.agentId != agent.agentId) {
            fail("busy")
        }
        locks[key] = LockEntry(agent.agentId, WeakReference(t.view), now)
    }

    private fun resolveTarget(agent: AgentRecord, args: JSONObject, deadline: Long): Target = onMain(deadline) {
        // Background: target adalah slot kerja agent itu sendiri, BUKAN slot
        // yang sedang dilihat user. accountId eksplisit menetapkan slot kerja.
        val accountId = when {
            args.has("accountId") && !args.isNull("accountId") -> args.optInt("accountId", -1)
            workAccounts.containsKey(agent.agentId) -> workAccounts[agent.agentId]!!
            else -> fail(
                "no_work_account: pilih slot kerja background dulu lewat " +
                    "switch_account {\"accountId\":N} (slot agent sendiri, bukan slot user)"
            )
        }
        if (Hub.accounts.none { it.id == accountId }) fail("not_found: akun $accountId tidak ada")
        val target = args.optString("target", "main").lowercase()
        when (target) {
            "main" -> Target(accountId, target, -1, Hub.ensureWork(appCtx!!, accountId))
            "popup" -> {
                val popups = Hub.popupWebViews(accountId)
                if (popups.isEmpty()) fail("no_popup: tidak ada popup untuk akun $accountId")
                val idx = if (args.has("popupIndex") && !args.isNull("popupIndex")) {
                    args.optInt("popupIndex", -1)
                } else popups.lastIndex
                if (idx !in popups.indices) fail("not_found: popupIndex $idx di luar jangkauan")
                Target(accountId, target, idx, popups[idx])
            }
            else -> fail("bad_args: target harus \"main\" atau \"popup\"")
        }
    }

    private fun pageInfo(agent: AgentRecord, t: Target, deadline: Long): JSONObject = onMain(deadline) {
        JSONObject()
            .put("accountId", t.accountId)
            .put("target", t.target)
            .put("popupIndex", t.popupIndex)
            .put("url", displayUrl(t.view.url, canUseShopee(agent, t.accountId)))
            .put("title", t.view.title ?: "")
    }

    /** Domain Shopee: hanya Milo di slot 1 yang boleh mengendalikan. */
    private fun checkShopeeBefore(agent: AgentRecord, cmd: String, t: Target, deadline: Long) {
        if (canUseShopee(agent, t.accountId)) return
        val url = onMain(deadline) { t.view.url }
        if (!isShopeeUrl(url)) return
        if (cmd in setOf("back", "popup_close", "navigate")) return
        fail("forbidden: halaman Shopee hanya boleh dikendalikan Milo di slot $SHOPEE_ACCOUNT_ID (hanya back/popup_close/navigate keluar)")
    }

    /** Setelah click/type/navigate/forward/reload: agent/slot lain jangan
     *  sampai mendarat di Shopee. */
    private fun checkShopeeAfter(agent: AgentRecord, t: Target, deadline: Long) {
        if (canUseShopee(agent, t.accountId)) return
        val url = onMain(deadline) { t.view.url }
        if (!isShopeeUrl(url)) return
        onMain(deadline) {
            t.view.stopLoading()
            if (t.view.canGoBack()) t.view.goBack()
        }
        fail("forbidden: navigasi ke domain Shopee dibatalkan")
    }

    private fun sleepUntil(deadline: Long, ms: Long) {
        val wait = minOf(ms, deadline - System.currentTimeMillis())
        if (wait > 0) Thread.sleep(wait)
        if (System.currentTimeMillis() > deadline) fail("timeout")
    }

    private fun evalRemoteJs(agent: AgentRecord, t: Target, payload: JSONObject, deadline: Long): JSONObject {
        payload.put("allowShopee", canUseShopee(agent, t.accountId))
        val script = REMOTE_JS.replace("__A__", payload.toString())
        val latch = CountDownLatch(1)
        val raw = AtomicReference<String?>()
        mainHandler.post {
            try {
                t.view.evaluateJavascript(script) { value ->
                    raw.set(value)
                    latch.countDown()
                }
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        // Cap 15 dtk: WebView yang sudah hancur tidak akan pernah callback.
        val wait = minOf(deadline - System.currentTimeMillis(), 15_000L)
        if (wait <= 0 || !latch.await(wait, TimeUnit.MILLISECONDS)) fail("timeout")
        val value = raw.get()
        if (value.isNullOrEmpty() || value == "null") fail("error: JS tidak mengembalikan hasil")
        val inner = try {
            JSONArray("[$value]").getString(0)
        } catch (e: Exception) {
            fail("error: hasil JS tidak valid")
        }
        val result = JSONObject(inner)
        if (!result.optBoolean("ok", false)) {
            fail(result.optString("error", "error: perintah JS gagal"))
        }
        return result.optJSONObject("data") ?: JSONObject()
    }

    private fun executeCommand(agent: AgentRecord, cmd: String, args: JSONObject, deadline: Long): JSONObject {
        // Pause oleh user: hanya status/list_accounts/release yang boleh lewat.
        if (pausedAgents.containsKey(agent.agentId) &&
            cmd !in setOf("status", "list_accounts", "release")
        ) {
            fail(
                "paused_by_user: user sedang mengambil alih browser slot " +
                    "${pausedAgents[agent.agentId]}; perintah ditahan sampai user melepasnya kembali"
            )
        }
        return when (cmd) {
            "status" -> statusData(agent, deadline)
            "list_accounts" -> listAccountsData(agent, deadline)
            "switch_account" -> switchAccount(agent, args, deadline)
            "release" -> {
                clearAgentSession(agent.agentId)
                JSONObject().put("released", true).put("background", true)
            }
            "popup_list" -> popupList(agent, args, deadline)
            "navigate", "back", "forward", "reload", "read_text", "dom",
            "click", "type", "scroll", "screenshot", "popup_close" -> {
                if (cmd == "popup_close") args.put("target", "popup")
                val t = resolveTarget(agent, args, deadline)
                acquireLock(agent, t)
                workAccounts[agent.agentId] = t.accountId
                markActivity(agent)
                checkShopeeBefore(agent, cmd, t, deadline)
                when (cmd) {
                    "navigate" -> navigate(agent, t, args, deadline)
                    "back", "forward", "reload" -> historyNav(agent, cmd, t, deadline)
                    "read_text" -> evalRemoteJs(
                        agent, t,
                        JSONObject().put("cmd", "read_text")
                            .put("selector", args.optString("selector")),
                        deadline
                    ).also { it.put("accountId", t.accountId).put("target", t.target) }
                    "dom" -> evalRemoteJs(agent, t, JSONObject().put("cmd", "dom"), deadline)
                        .also { it.put("accountId", t.accountId).put("target", t.target) }
                    "click" -> {
                        val payload = JSONObject().put("cmd", "click")
                        if (args.has("selector")) payload.put("selector", args.optString("selector"))
                        if (args.has("text")) payload.put("text", args.optString("text"))
                        if (args.has("x")) payload.put("x", args.optDouble("x"))
                        if (args.has("y")) payload.put("y", args.optDouble("y"))
                        val data = evalRemoteJs(agent, t, payload, deadline)
                        sleepUntil(deadline, 600)
                        checkShopeeAfter(agent, t, deadline)
                        data.put("url", pageInfo(agent, t, deadline).optString("url"))
                    }
                    "type" -> {
                        val selector = args.optString("selector")
                        if (selector.isEmpty()) fail("bad_args: type butuh selector")
                        if (!args.has("text")) fail("bad_args: type butuh text")
                        val payload = JSONObject().put("cmd", "type")
                            .put("selector", selector)
                            .put("text", args.optString("text"))
                            .put("submit", args.optBoolean("submit", false))
                        val data = evalRemoteJs(agent, t, payload, deadline)
                        sleepUntil(deadline, 600)
                        checkShopeeAfter(agent, t, deadline)
                        data.put("url", pageInfo(agent, t, deadline).optString("url"))
                    }
                    "scroll" -> {
                        val payload = JSONObject().put("cmd", "scroll")
                        if (args.has("dy")) payload.put("dy", args.optDouble("dy"))
                        if (args.has("dx")) payload.put("dx", args.optDouble("dx"))
                        if (args.has("selector")) payload.put("selector", args.optString("selector"))
                        evalRemoteJs(agent, t, payload, deadline)
                    }
                    "screenshot" -> screenshot(agent, t, deadline)
                    "popup_close" -> {
                        if (t.target != "popup") fail("bad_args: popup_close butuh target popup")
                        val closed = onMain(deadline) { Hub.closePopup(t.accountId, t.popupIndex) }
                        if (!closed) fail("no_popup: popup sudah tertutup")
                        JSONObject().put("closed", true).put("accountId", t.accountId)
                            .put("index", t.popupIndex)
                            .put("remaining", onMain(deadline) { Hub.popupWebViews(t.accountId).size })
                    }
                    else -> fail("unknown_command: $cmd")
                }
            }
            else -> fail("unknown_command: $cmd")
        }
    }

    private fun accountsSnapshot(agent: AgentRecord, deadline: Long): JSONArray = onMain(deadline) {
        val arr = JSONArray()
        Hub.accounts.forEach { acc ->
            val view = Hub.chatView(acc.id)
            val revealShopee = canUseShopee(agent, acc.id)
            val chatShopee = isShopeeUrl(view?.url)
            val workShopee = isShopeeUrl(Hub.workUrl(acc.id))
            arr.put(
                JSONObject()
                    .put("id", acc.id)
                    .put("name", acc.name)
                    .put("visible", acc.id == Hub.visibleAccountId)
                    .put("loaded", view != null)
                    .put("url", displayUrl(view?.url, revealShopee))
                    .put("title", if (chatShopee && !revealShopee) "(Shopee)" else (view?.title ?: ""))
                    .put("popups", Hub.popupWebViews(acc.id).size)
                    .put("workUrl", displayUrl(Hub.workUrl(acc.id), revealShopee))
                    .put("workTitle", if (workShopee && !revealShopee) "(Shopee)" else (Hub.workTitle(acc.id) ?: ""))
            )
        }
        arr
    }

    private fun statusData(agent: AgentRecord, deadline: Long): JSONObject {
        val workId = workAccounts[agent.agentId]
        return JSONObject()
            .put("connected", connected)
            .put("remoteEnabled", enabled)
            .put("deviceId", deviceIdValue)
            .put("background", true)
            .put("paused", pausedAgents.containsKey(agent.agentId))
            .put("workAccountId", workId ?: JSONObject.NULL)
            .put("visibleAccountId", Hub.visibleAccountId)
            .put("currentAccountId", currentAccountProvider?.invoke() ?: Hub.visibleAccountId)
            .put("userViewingWorkAccount", workId != null && workId == Hub.workBrowserVisibleAccountId)
            .put("watching", workId != null && workId == Hub.workBrowserVisibleAccountId &&
                !pausedAgents.containsKey(agent.agentId))
            .put("agent", JSONObject().put("agentId", agent.agentId).put("name", agent.name))
            .put("accounts", accountsSnapshot(agent, deadline))
            .put("ts", System.currentTimeMillis())
    }

    private fun listAccountsData(agent: AgentRecord, deadline: Long): JSONObject = JSONObject()
        .put("background", true)
        .put("paused", pausedAgents.containsKey(agent.agentId))
        .put("watching", workAccounts[agent.agentId] != null &&
            workAccounts[agent.agentId] == Hub.workBrowserVisibleAccountId &&
            !pausedAgents.containsKey(agent.agentId))
        .put("workAccountId", workAccounts[agent.agentId] ?: JSONObject.NULL)
        .put("visibleAccountId", Hub.visibleAccountId)
        .put("accounts", accountsSnapshot(agent, deadline))

    /**
     * switch_account = memilih slot kerja BACKGROUND agent itu sendiri.
     * Layar user TIDAK dipindah; visibleAccountId user tidak berubah.
     * WebView slot itu disiapkan (ensure) tanpa ditampilkan.
     */
    private fun switchAccount(agent: AgentRecord, args: JSONObject, deadline: Long): JSONObject {
        val accountId = args.optInt("accountId", -1)
        Log.i(TAG, "switch_account (slot kerja background) oleh agent ${agent.agentId} (${agent.name}) ke akun $accountId")
        onMain(deadline) {
            if (Hub.accounts.none { it.id == accountId }) fail("not_found: akun $accountId tidak ada")
            Hub.ensureWork(appCtx!!, accountId)
        }
        // Pindah slot kerja: lock lama di slot lain dilepas.
        locks.entries.removeAll { it.value.agentId == agent.agentId }
        workAccounts[agent.agentId] = accountId
        markActivity(agent)
        return JSONObject()
            .put("accountId", accountId)
            .put("workAccountId", accountId)
            .put("background", true)
            .put("paused", pausedAgents.containsKey(agent.agentId))
            .put("visibleAccountId", Hub.visibleAccountId)
    }

    private fun popupList(agent: AgentRecord, args: JSONObject, deadline: Long): JSONObject {
        // Tanpa accountId: semua akun. URL/judul popup Shopee disamarkan
        // untuk agent/slot lain (index tetap diberikan supaya bisa
        // popup_close); Milo di slot 1 melihat popup Shopee-nya apa adanya.
        val onlyAccount = if (args.has("accountId") && !args.isNull("accountId")) {
            args.optInt("accountId", -1)
        } else null
        val popups = onMain(deadline) {
            val arr = JSONArray()
            Hub.accounts.filter { onlyAccount == null || it.id == onlyAccount }.forEach { acc ->
                Hub.popupWebViews(acc.id).forEachIndexed { index, view ->
                    val shopee = isShopeeUrl(view.url)
                    val revealShopee = canUseShopee(agent, acc.id)
                    arr.put(
                        JSONObject()
                            .put("accountId", acc.id)
                            .put("index", index)
                            .put("url", displayUrl(view.url, revealShopee))
                            .put("title", if (shopee && !revealShopee) "(Shopee)" else (view.title ?: ""))
                    )
                }
            }
            arr
        }
        return JSONObject().put("popups", popups)
    }

    private fun navigate(agent: AgentRecord, t: Target, args: JSONObject, deadline: Long): JSONObject {
        val url = args.optString("url").trim()
        if (url.isEmpty()) fail("bad_args: navigate butuh url")
        val uri = try { URI(url) } catch (e: Exception) { fail("bad_args: url tidak valid") }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") fail("forbidden: url hanya boleh http/https")
        if (uri.host.isNullOrEmpty()) fail("bad_args: url tanpa host")
        if (uri.userInfo != null) fail("forbidden: url dengan kredensial tidak boleh")
        if (isShopeeHost(uri.host) && !canUseShopee(agent, t.accountId)) {
            fail("forbidden: domain Shopee hanya boleh dibuka Milo di slot $SHOPEE_ACCOUNT_ID")
        }
        onMain(deadline) { t.view.loadUrl(url) }
        // Beri waktu redirect awal, lalu cek lagi domainnya secara native.
        sleepUntil(deadline, 700)
        checkShopeeAfter(agent, t, deadline)
        return pageInfo(agent, t, deadline)
    }

    private fun historyNav(agent: AgentRecord, cmd: String, t: Target, deadline: Long): JSONObject {
        var moved = false
        onMain(deadline) {
            when (cmd) {
                "back" -> if (t.view.canGoBack()) { t.view.goBack(); moved = true }
                "forward" -> if (t.view.canGoForward()) { t.view.goForward(); moved = true }
                "reload" -> { t.view.reload(); moved = true }
            }
        }
        sleepUntil(deadline, 400)
        if (cmd != "back") checkShopeeAfter(agent, t, deadline)
        val info = pageInfo(agent, t, deadline)
        info.put("moved", moved)
        onMain(deadline) {
            info.put("canGoBack", t.view.canGoBack())
            info.put("canGoForward", t.view.canGoForward())
        }
        return info
    }

    private fun screenshot(agent: AgentRecord, t: Target, deadline: Long): JSONObject {
        val jpeg = onMain(deadline) {
            val view = t.view
            var w = view.width
            var h = view.height
            if (w <= 0 || h <= 0) {
                val dm = appCtx!!.resources.displayMetrics
                w = dm.widthPixels
                h = dm.heightPixels
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                view.layout(0, 0, w, h)
            }
            val scale = if (w > 720) 720f / w else 1f
            val outW = maxOf(1, (w * scale).toInt())
            val outH = maxOf(1, (h * scale).toInt())
            val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                canvas.scale(scale, scale)
                val oldAlpha = view.alpha
                view.alpha = 1f
                try { view.draw(canvas) } finally { view.alpha = oldAlpha }
                var quality = 70
                var bytes: ByteArray
                do {
                    val baos = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                    bytes = baos.toByteArray()
                    quality -= 15
                } while (bytes.size > 900_000 && quality >= 25)
                Triple(bytes, outW, outH)
            } finally {
                bitmap.recycle()
            }
        }
        val b64 = Base64.getEncoder().encodeToString(jpeg.first)
        return JSONObject()
            .put("format", "jpeg")
            .put("base64", b64)
            .put("mime", "image/jpeg")
            .put("width", jpeg.second)
            .put("height", jpeg.third)
            .put("accountId", t.accountId)
            .put("target", t.target)
            .put("url", pageInfo(agent, t, deadline).optString("url"))
            .put("data", b64)
    }

    // ------------------------------------------------------------ JS di halaman
    //
    // Guard di sisi JS (selain cek domain native):
    // - type ditolak ke input password / autocomplete one-time-code / cc-* /
    //   name,id,placeholder,aria-label mengandung otp/password/cvv/card,
    //   atau token pin (pinCode, user_pin, ...; "shipping" tidak kena).
    // - click/type ditolak pada elemen CAPTCHA (recaptcha/hcaptcha/turnstile).
    // - click ditolak bila teks elemen cocok pola pembayaran.
    // - click pada tautan ke domain Shopee ditolak, kecuali payload
    //   allowShopee (Milo di slot 1) dari cek native.
    // - dom tidak pernah menyertakan value input (apalagi password).

    private val REMOTE_JS = """
(function(){
  var A = __A__;
  function ok(data){ return JSON.stringify({ok:true, data:data}); }
  function err(m){ return JSON.stringify({ok:false, error:m}); }
  function clean(t){ return String(t == null ? '' : t).replace(/\s+/g,' ').trim(); }
  var PAY_RE = /(pay\s*now|bayar\s*sekarang|checkout|place\s*order|buat\s*pesanan|konfirmasi\s*pembayaran)/i;
  var CAPTCHA_RE = /(recaptcha|hcaptcha|turnstile|captcha)/i;
  function attr(el, n){ try { return el.getAttribute(n) || ''; } catch(e){ return ''; } }
  function classStr(el){
    var c = el.className;
    if (c && typeof c !== 'string') c = c.baseVal || '';
    return String(c || '');
  }
  function inCaptcha(el){
    var n = el;
    while (n && n.nodeType === 1) {
      var s = (n.id || '') + ' ' + classStr(n) + ' ' + attr(n,'src') + ' ' + attr(n,'title') + ' ' + attr(n,'data-sitekey');
      if (CAPTCHA_RE.test(s)) return true;
      n = n.parentElement;
    }
    return false;
  }
  function elText(el){
    return clean(el.innerText || el.textContent || attr(el,'aria-label') || attr(el,'title') || el.value || '');
  }
  function isShopeeHref(href){
    try { var h = new URL(href, location.href).hostname.toLowerCase(); return h.indexOf('shopee.') >= 0 || h === 'shopee'; }
    catch(e){ return false; }
  }
  function guardClickable(el){
    if (inCaptcha(el)) return 'forbidden: elemen CAPTCHA tidak boleh diklik agent';
    var label = clean(elText(el) + ' ' + attr(el,'aria-label') + ' ' + attr(el,'title'));
    if (PAY_RE.test(label)) return 'forbidden: tombol pembayaran/checkout tidak boleh diklik agent';
    var a = el.closest ? el.closest('a[href]') : null;
    if (!A.allowShopee && a && isShopeeHref(a.href)) return 'forbidden: tautan ke domain Shopee';
    return null;
  }
  function sensitiveReason(el){
    var type = String(el.type || '').toLowerCase();
    if (type === 'password') return 'input password';
    var ac = attr(el,'autocomplete').toLowerCase();
    if (ac.indexOf('one-time-code') >= 0) return 'input one-time-code';
    var tokens = ac.split(/\s+/);
    for (var i = 0; i < tokens.length; i++) if (tokens[i].indexOf('cc-') === 0) return 'input kartu (cc-*)';
    var meta = [el.name || '', el.id || '', attr(el,'placeholder'), attr(el,'aria-label')].join(' ');
    if (/(otp|password|passwd|cvv|cvc|card)/i.test(meta)) return 'input sensitif (otp/password/cvv/card)';
    if (/(^|[^a-zA-Z])pin([^a-zA-Z]|$)|pin[A-Z]|[a-z]Pin([^a-z]|$)/.test(meta)) return 'input PIN';
    return null;
  }
  function uniqueSelector(el){
    if (el.id) {
      var byId = '#' + (window.CSS && CSS.escape ? CSS.escape(el.id) : el.id);
      try { if (document.querySelectorAll(byId).length === 1) return byId; } catch(e){}
    }
    var parts = [];
    var n = el;
    while (n && n.nodeType === 1 && n !== document.body && parts.length < 8) {
      var tag = n.tagName.toLowerCase();
      var parent = n.parentElement;
      if (parent) {
        var same = [];
        for (var i = 0; i < parent.children.length; i++) {
          if (parent.children[i].tagName === n.tagName) same.push(parent.children[i]);
        }
        if (same.length > 1) tag += ':nth-of-type(' + (same.indexOf(n) + 1) + ')';
      }
      parts.unshift(tag);
      var sel = parts.join(' > ');
      try { if (document.querySelectorAll(sel).length === 1) return sel; } catch(e){}
      n = parent;
    }
    return parts.join(' > ');
  }
  function visible(el){
    try {
      var r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) return false;
      var st = getComputedStyle(el);
      return st.visibility !== 'hidden' && st.display !== 'none';
    } catch(e){ return false; }
  }
  // Focus-guard MuseHub memblokir focus() programatik ke input; pointerdown
  // sintetis membuka jendela izinnya, sama seperti sentuhan user.
  function poke(el){
    try { el.dispatchEvent(new PointerEvent('pointerdown', {bubbles:true, cancelable:true})); } catch(e){}
    try { el.dispatchEvent(new Event('touchstart', {bubbles:true, cancelable:true})); } catch(e){}
  }
  try {
    if (A.cmd === 'read_text') {
      var el = A.selector ? document.querySelector(A.selector) : document.body;
      if (!el) return err('not_found: selector tidak ditemukan');
      if (el.tagName === 'INPUT' && String(el.type || '').toLowerCase() === 'password') {
        return err('forbidden: isi input password tidak boleh dibaca');
      }
      var text = '';
      if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT') {
        text = clean(attr(el,'placeholder') || attr(el,'aria-label'));
      } else {
        text = String(el.innerText || el.textContent || '');
      }
      var truncated = text.length > 20000;
      return ok({url: location.href, title: document.title || '',
                 text: truncated ? text.slice(0, 20000) : text, truncated: truncated});
    }
    if (A.cmd === 'dom') {
      var nodes = document.querySelectorAll(
        'a[href], button, input, select, textarea, summary, label, [role="button"], [role="link"], [role="textbox"], [role="checkbox"], [role="radio"], [role="tab"], [contenteditable="true"], [contenteditable=""]');
      var elements = [];
      for (var i = 0; i < nodes.length && elements.length < 200; i++) {
        var n = nodes[i];
        if (!visible(n)) continue;
        var r = n.getBoundingClientRect();
        var item = {
          tag: n.tagName.toLowerCase(),
          text: clean(elText(n) || attr(n,'placeholder')).slice(0, 120),
          selector: uniqueSelector(n),
          rect: {x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height)}
        };
        if (n.tagName === 'INPUT') {
          item.type = String(n.type || 'text').toLowerCase();
          if (n.name) item.name = n.name;
          var ph = attr(n,'placeholder'); if (ph) item.placeholder = ph.slice(0, 80);
          // value sengaja tidak pernah disertakan.
        }
        if (n.tagName === 'A' && n.href) item.href = String(n.href).slice(0, 300);
        var role = attr(n,'role'); if (role) item.role = role;
        if (n.disabled) item.disabled = true;
        if (inCaptcha(n)) item.captcha = true;
        elements.push(item);
      }
      return ok({url: location.href, title: document.title || '', elements: elements});
    }
    if (A.cmd === 'click') {
      var target = null, byCoords = false;
      if (A.selector) {
        target = document.querySelector(A.selector);
        if (!target) return err('not_found: selector tidak ditemukan');
      } else if (A.text) {
        var want = clean(A.text).toLowerCase();
        var cands = document.querySelectorAll(
          'a[href], button, input[type="button"], input[type="submit"], summary, label, [role="button"], [role="link"], [role="tab"]');
        var exact = null, partial = null;
        for (var j = 0; j < cands.length; j++) {
          var c = cands[j];
          if (!visible(c)) continue;
          var t = clean(elText(c) + ' ' + attr(c,'aria-label')).toLowerCase();
          if (!t) continue;
          if (t === want && (!exact || t.length < exact.len)) exact = {el: c, len: t.length};
          else if (t.indexOf(want) >= 0 && (!partial || t.length < partial.len)) partial = {el: c, len: t.length};
        }
        var found = exact || partial;
        if (!found) return err('not_found: teks elemen tidak ditemukan');
        target = found.el;
      } else if (typeof A.x === 'number' && typeof A.y === 'number') {
        target = document.elementFromPoint(A.x, A.y);
        if (!target) return err('not_found: tidak ada elemen di koordinat itu');
        byCoords = true;
      } else {
        return err('bad_args: click butuh selector, text, atau x/y');
      }
      var clickable = (target.closest && target.closest('a[href], button, [role="button"], [role="link"], input, label, summary')) || target;
      var blocked = guardClickable(clickable) || guardClickable(target);
      if (blocked) return err(blocked);
      if (clickable.disabled) return err('error: elemen nonaktif (disabled)');
      try { clickable.scrollIntoView({block:'center', inline:'center'}); } catch(e){}
      poke(clickable);
      if (byCoords) {
        var opts = {bubbles:true, cancelable:true, clientX:A.x, clientY:A.y, view:window};
        try { target.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch(e){}
        target.dispatchEvent(new MouseEvent('mousedown', opts));
        try { target.dispatchEvent(new PointerEvent('pointerup', opts)); } catch(e){}
        target.dispatchEvent(new MouseEvent('mouseup', opts));
        target.dispatchEvent(new MouseEvent('click', opts));
      } else {
        clickable.click();
      }
      return ok({clicked:true, tag: clickable.tagName.toLowerCase(),
                 text: elText(clickable).slice(0, 120), url: location.href});
    }
    if (A.cmd === 'type') {
      var input = document.querySelector(A.selector);
      if (!input) return err('not_found: selector tidak ditemukan');
      if (inCaptcha(input)) return err('forbidden: elemen CAPTCHA tidak boleh diisi agent');
      var sensitive = sensitiveReason(input);
      if (sensitive) return err('forbidden: agent tidak boleh mengisi ' + sensitive);
      var tag = input.tagName;
      var editable = tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || input.isContentEditable;
      if (!editable) return err('bad_args: elemen bukan input/textarea/contenteditable');
      if (input.disabled || input.readOnly) return err('error: input nonaktif/read-only');
      try { input.scrollIntoView({block:'center', inline:'center'}); } catch(e){}
      poke(input);
      try { input.focus(); } catch(e){}
      var text = String(A.text == null ? '' : A.text);
      if (tag === 'SELECT') {
        var matched = false;
        for (var k = 0; k < input.options.length; k++) {
          if (input.options[k].value === text || clean(input.options[k].text) === clean(text)) {
            input.selectedIndex = k; matched = true; break;
          }
        }
        if (!matched) return err('not_found: opsi select tidak ditemukan');
      } else if (input.isContentEditable) {
        try {
          document.execCommand('selectAll', false, null);
          if (!document.execCommand('insertText', false, text)) input.textContent = text;
        } catch(e){ input.textContent = text; }
      } else {
        var proto = tag === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
        var setter = Object.getOwnPropertyDescriptor(proto, 'value');
        if (setter && setter.set) setter.set.call(input, text); else input.value = text;
      }
      try { input.dispatchEvent(new InputEvent('input', {bubbles:true, inputType:'insertText', data:text})); }
      catch(e){ input.dispatchEvent(new Event('input', {bubbles:true})); }
      input.dispatchEvent(new Event('change', {bubbles:true}));
      var submitted = false;
      if (A.submit) {
        var form = input.form || (input.closest ? input.closest('form') : null);
        if (form && PAY_RE.test(clean(form.innerText || ''))) {
          return err('forbidden: submit form pembayaran/checkout tidak boleh');
        }
        ['keydown','keypress','keyup'].forEach(function(kind){
          input.dispatchEvent(new KeyboardEvent(kind,
            {bubbles:true, cancelable:true, key:'Enter', code:'Enter', keyCode:13, which:13}));
        });
        submitted = true;
        // requestSubmit hanya untuk input satu baris; textarea/contenteditable
        // cukup Enter (menghindari kirim ganda di UI chat).
        if (form && tag === 'INPUT') {
          if (form.requestSubmit) form.requestSubmit(); else form.submit();
        }
      }
      return ok({typed:true, tag: tag.toLowerCase(), length: text.length, submitted: submitted, url: location.href});
    }
    if (A.cmd === 'scroll') {
      if (A.selector) {
        var sEl = document.querySelector(A.selector);
        if (!sEl) return err('not_found: selector tidak ditemukan');
        sEl.scrollIntoView({block:'center', inline:'center'});
        return ok({scrolled:true, scrollY: Math.round(window.scrollY), url: location.href});
      }
      var dy = typeof A.dy === 'number' ? A.dy : 0;
      var dx = typeof A.dx === 'number' ? A.dx : 0;
      var before = window.scrollY;
      window.scrollBy(dx, dy);
      if (window.scrollY === before && dy !== 0) {
        // Halaman chat sering scroll di kontainer dalam, bukan window.
        var best = null, bestArea = 0;
        var all = document.querySelectorAll('div, main, section, ul');
        for (var m = 0; m < all.length; m++) {
          var e2 = all[m];
          if (e2.scrollHeight > e2.clientHeight + 50 && e2.clientHeight > 100) {
            var area = e2.clientWidth * e2.clientHeight;
            if (area > bestArea) { best = e2; bestArea = area; }
          }
        }
        if (best) best.scrollBy(dx, dy);
      }
      return ok({scrolled:true, scrollY: Math.round(window.scrollY),
                 innerHeight: window.innerHeight, url: location.href});
    }
    return err('unknown_command: ' + A.cmd);
  } catch (e) {
    return err('error: ' + (e && e.message ? e.message : String(e)));
  }
})()
""".trimIndent()

    // ------------------------------------------------- WebSocket client minimal
    //
    // Implementasi RFC 6455 secukupnya di atas Socket/SSLSocket (tanpa
    // dependensi eksternal): handshake klien, frame teks termasking,
    // fragmentasi masuk, ping/pong, close. Hanya wss:// (TLS + verifikasi
    // hostname + SNI) dan ws:// untuk tes lokal.

    private class WsClient(private val uri: URI) {
        @Volatile var closed = false
            private set
        private var socket: Socket? = null
        private var input: BufferedInputStream? = null
        private var output: OutputStream? = null
        private val writeLock = Any()
        private val rnd = SecureRandom()

        fun connect() {
            val secure = uri.scheme == "wss"
            val host = uri.host ?: throw IOException("host kosong")
            val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
            val plain = Socket()
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(host, port), 10_000)
            val sock: Socket = if (secure) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
                val params = ssl.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                try { params.serverNames = listOf(SNIHostName(host)) } catch (e: Exception) { }
                ssl.sslParameters = params
                ssl.soTimeout = 10_000
                ssl.startHandshake()
                ssl.soTimeout = 0
                ssl
            } else {
                plain
            }
            socket = sock
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            input = inp
            output = out

            val keyBytes = ByteArray(16).also { rnd.nextBytes(it) }
            val key = Base64.getEncoder().encodeToString(keyBytes)
            val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") +
                (if (uri.rawQuery.isNullOrEmpty()) "" else "?${uri.rawQuery}")
            val hostHeader = if ((secure && port == 443) || (!secure && port == 80)) host else "$host:$port"
            val request = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: $hostHeader\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $key\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("\r\n")
            }
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()

            // Baca header respons byte-per-byte supaya frame pertama tidak tertelan buffer.
            val header = ByteArrayOutputStream()
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (matched < 4) {
                val b = inp.read()
                if (b < 0) throw IOException("koneksi tertutup saat handshake")
                header.write(b)
                if (header.size() > 16_384) throw IOException("header handshake terlalu besar")
                matched = if (b.toByte() == terminator[matched]) matched + 1
                          else if (b.toByte() == terminator[0]) 1 else 0
            }
            val headerText = header.toString(Charsets.US_ASCII.name())
            val statusLine = headerText.lineSequence().firstOrNull() ?: ""
            if (!statusLine.contains(" 101")) {
                throw IOException("handshake ditolak: $statusLine")
            }
            val expectedAccept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            )
            val accept = headerText.lineSequence()
                .firstOrNull { it.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            if (accept != expectedAccept) throw IOException("Sec-WebSocket-Accept tidak cocok")
        }

        fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        fun sendPing() = sendFrame(0x9, "hb".toByteArray(Charsets.US_ASCII))

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            val out = output ?: throw IOException("belum tersambung")
            synchronized(writeLock) {
                if (closed) throw IOException("koneksi sudah ditutup")
                val mask = ByteArray(4).also { rnd.nextBytes(it) }
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                when {
                    payload.size < 126 -> header.write(0x80 or payload.size)
                    payload.size <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write(payload.size shr 8)
                        header.write(payload.size)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        var len = payload.size.toLong()
                        val lenBytes = ByteArray(8)
                        for (i in 7 downTo 0) { lenBytes[i] = (len and 0xFF).toByte(); len = len shr 8 }
                        header.write(lenBytes)
                    }
                }
                header.write(mask)
                out.write(header.toByteArray())
                val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
                out.write(masked)
                out.flush()
            }
        }

        private fun readExact(buf: ByteArray, off: Int, len: Int): Boolean {
            val inp = input ?: return false
            var read = 0
            while (read < len) {
                val n = inp.read(buf, off + read, len - read)
                if (n < 0) return false
                read += n
            }
            return true
        }

        /** Loop baca sampai close/EOF/error. onText dipanggil di thread ini. */
        fun readLoop(onText: (String) -> Unit) {
            val fragments = ByteArrayOutputStream()
            var fragmentOpcode = -1
            try {
                while (!closed) {
                    val head = ByteArray(2)
                    if (!readExact(head, 0, 2)) break
                    val fin = head[0].toInt() and 0x80 != 0
                    val opcode = head[0].toInt() and 0x0F
                    val masked = head[1].toInt() and 0x80 != 0
                    var length = (head[1].toInt() and 0x7F).toLong()
                    when (length) {
                        126L -> {
                            val ext = ByteArray(2)
                            if (!readExact(ext, 0, 2)) return
                            length = ((ext[0].toInt() and 0xFF) shl 8 or (ext[1].toInt() and 0xFF)).toLong()
                        }
                        127L -> {
                            val ext = ByteArray(8)
                            if (!readExact(ext, 0, 8)) return
                            length = 0
                            for (b in ext) length = (length shl 8) or (b.toInt() and 0xFF).toLong()
                        }
                    }
                    if (length < 0 || length > MAX_WS_MESSAGE) {
                        throw IOException("frame terlalu besar: $length")
                    }
                    val mask = if (masked) ByteArray(4).also {
                        if (!readExact(it, 0, 4)) return
                    } else null
                    val payload = ByteArray(length.toInt())
                    if (length > 0 && !readExact(payload, 0, payload.size)) break
                    if (mask != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                        }
                    }
                    when (opcode) {
                        0x8 -> { // close: balas sekali, jangan kirim lagi di close()
                            closeSent.set(true)
                            try { sendFrame(0x8, payload.copyOf(minOf(payload.size, 125))) } catch (e: Exception) { }
                            break
                        }
                        0x9 -> sendFrame(0xA, payload) // ping -> pong
                        0xA -> { } // pong
                        0x1, 0x2 -> {
                            if (fin) {
                                if (opcode == 0x1) onText(String(payload, Charsets.UTF_8))
                            } else {
                                fragmentOpcode = opcode
                                fragments.reset()
                                fragments.write(payload)
                            }
                        }
                        0x0 -> { // continuation
                            fragments.write(payload)
                            if (fragments.size() > MAX_WS_MESSAGE) throw IOException("pesan terlalu besar")
                            if (fin) {
                                if (fragmentOpcode == 0x1) {
                                    onText(String(fragments.toByteArray(), Charsets.UTF_8))
                                }
                                fragments.reset()
                                fragmentOpcode = -1
                            }
                        }
                        else -> throw IOException("opcode tidak dikenal: $opcode")
                    }
                }
            } finally {
                close()
            }
        }

        private val closeSent = AtomicBoolean(false)

        fun close() {
            if (closeSent.compareAndSet(false, true)) {
                try { sendFrame(0x8, ByteArray(0)) } catch (e: Exception) { }
            }
            closed = true
            try { socket?.close() } catch (e: Exception) { }
        }
    }
}
