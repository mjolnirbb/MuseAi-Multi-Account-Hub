package com.example.musehub

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature

class MainActivity : Activity() {
    companion object {
        private const val FILE_CHOOSER_REQ = 1001
        private const val MEDIA_PERM_REQ = 1002
        private const val LOCATION_PERM_REQ = 1003
    }

    private class Slot(val root: LinearLayout, val avatar: TextView, val label: TextView, val dot: View)

    private val slots = mutableMapOf<Int, Slot>()
    private val revealed = mutableSetOf<Int>()
    private var currentId = -1
    /** Akun yang browser KERJA agent-nya sedang ditampilkan di atas chat (-1 = chat). */
    private var viewingWorkId = -1
    private var allActive = false
    // Slot lain yang saat switch semua akun dimatikan masih dipakai
    // agent (sesi/browser kerja ter-pin/agen kecil jalan): tidak
    // dibunuh saat itu juga, tapi dicek berkala dan dihancurkan
    // begitu tidak dipakai lagi selama switch tetap OFF.
    private val pendingOffCleanup = mutableSetOf<Int>()
    private val offCleanupHandler = Handler(Looper.getMainLooper())
    private val offCleanupRetry = object : Runnable {
        override fun run() {
            if (allActive || pendingOffCleanup.isEmpty()) return
            pendingOffCleanup.toList().forEach { other ->
                if (other == currentId || !RemoteControl.isSlotInUse(other)) {
                    pendingOffCleanup.remove(other)
                    if (other != currentId) {
                        revealed.remove(other)
                        Hub.destroy(other)
                    }
                }
            }
            if (pendingOffCleanup.isNotEmpty()) {
                offCleanupHandler.postDelayed(this, 30_000L)
            }
        }
    }
    private var bgEnabled = false
    private var resumedFlag = false
    /** Keyboard layar sedang terbuka (dari window insets). */
    private var imeVisible = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraUri: Uri? = null
    private var pendingCameraFile: java.io.File? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingGeolocation: Pair<String, GeolocationPermissions.Callback>? = null

    private lateinit var rootView: LinearLayout
    private lateinit var headerView: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var strip: LinearLayout
    private lateinit var stripScroll: HorizontalScrollView
    private lateinit var allSwitch: Switch
    private lateinit var remoteSwitch: Switch
    private lateinit var remoteDot: View
    private lateinit var remoteLabel: TextView
    private lateinit var agentPill: TextView
    private lateinit var backToChatButton: TextView
    private lateinit var browserButton: ImageButton
    private lateinit var cropChip: TextView
    // Crop jalur utama (deep research): gambar yang dipilih user lewat
    // file chooser chat disalin ke cache, chip crop native tampil selama
    // lampiran itu pending. Tap chip = crop; tidak tap = kirim biasa.
    private class PendingCrop(
        val accountId: Int, val cacheFile: java.io.File,
        val mime: String, val sinceMs: Long
    ) { var seenAttachment = false }
    private var pendingCrop: PendingCrop? = null
    private var pendingChooserAccount = -1
    private var pendingChooserIsWork = false
    private val cropPollHandler = Handler(Looper.getMainLooper())
    private val cropPoll = object : Runnable {
        override fun run() { pollPendingCrop() }
    }
    private val pillHandler = Handler(Looper.getMainLooper())
    private val pillTicker = object : Runnable {
        override fun run() {
            updateAgentPill()
            if (::agentPill.isInitialized && agentPill.visibility == View.VISIBLE) {
                pillHandler.postDelayed(this, 5_000L)
            }
        }
    }
    private var remoteSwitchGuard = false
    private var lastToastText: String? = null
    private var lastToastAtMs = 0L
    private var activeToast: Toast? = null
    private val pairDialogsShowing = mutableSetOf<String>()
    private lateinit var progress: ProgressBar

    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }
    private val multi: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    /** Tema chat slot yang sedang dilihat (null = fallback tema sistem). */
    private var chatDarkOverride: Boolean? = null
    private val dark: Boolean
        get() = chatDarkOverride ?:
            ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
    private val bg: Int get() = if (dark) Color.parseColor("#111318") else Color.parseColor("#FFFFFF")
    private val surface: Int get() = if (dark) Color.parseColor("#1B1E25") else Color.parseColor("#F3F4F7")
    private val textMain: Int get() = if (dark) Color.parseColor("#F1F2F4") else Color.parseColor("#14161A")
    private val textSub: Int get() = if (dark) Color.parseColor("#9AA0AC") else Color.parseColor("#6B7280")
    private val accent: Int = Color.parseColor("#5B5BD6")
    private val palette = intArrayOf(
        0xFF5B5BD6.toInt(), 0xFF0EA5A4.toInt(), 0xFFE5484D.toInt(), 0xFFF59E0B.toInt(),
        0xFF3B82F6.toInt(), 0xFF8E4EC6.toInt(), 0xFF30A46C.toInt(), 0xFFE93D82.toInt()
    )

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dialogThemeRes(): Int =
        if (dark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert

    /** Terapkan tema chat slot ini ke chrome MuseHub (header, slot, pill,
     *  ikon, dialog berikutnya). null = kembali ke tema sistem. */
    private fun applyChatTheme(darkTheme: Boolean?) {
        if (chatDarkOverride == darkTheme) return
        chatDarkOverride = darkTheme
        if (!::rootView.isInitialized) return
        rootView.setBackgroundColor(bg)
        headerView.setBackgroundColor(bg)
        if (::container.isInitialized) container.setBackgroundColor(bg)
        if (::remoteLabel.isInitialized) remoteLabel.setTextColor(textSub)
        if (::browserButton.isInitialized) {
            browserButton.imageTintList = ColorStateList.valueOf(textMain)
            (browserButton.background as? GradientDrawable)?.setColor(
                if (dark) Color.parseColor("#262A33") else Color.WHITE)
        }
        if (::cropChip.isInitialized) styleCropChip()
        if (::agentPill.isInitialized) {
            (agentPill.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (dark) "#262A33" else "#1F2430"))
        }
        styleSystemBars()
        if (::strip.isInitialized) buildStrip()
    }

    /**
     * Ketik-untuk-fokus (keyboard fisik): kursor kotak ketik chat tidak
     * aktif sendiri dan keyboard tidak dimunculkan saat buka/pindah slot,
     * tetapi ketikan pertama user tetap masuk ke composer. Hanya bila
     * chat yang sedang dilihat, bukan browser kerja, tidak ada input
     * native lain yang fokus, dan WebView chat belum fokus native
     * (bila sudah, listener keydown di halaman yang menangani, jadi
     * tidak dobel). Gagal aman: karakter diteruskan ke perilaku biasa.
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed &&
            viewingWorkId == -1 && currentId != -1
        ) {
            val ch = event.unicodeChar
            val focused = currentFocus
            val chat = Hub.chatView(currentId)
            if (ch > 0 && !Character.isISOControl(ch) &&
                focused !is EditText && focused !== chat && chat != null
            ) {
                Hub.typeFirstChar(currentId, ch.toChar().toString())
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        styleSystemBars()
        Hub.load(this)
        RemoteControl.init(this)
        if (Hub.accounts.isEmpty()) Hub.createAccount(this, "Akun 1")
        allActive = prefs.getBoolean("all", false)
        bgEnabled = prefs.getBoolean("bg", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            // Jangan fitsSystemWindows: digabung adjustResize, inset keyboard
            // diterapkan dua kali (window menyusut + padding bawah), tinggi
            // WebView berosilasi dan kotak chat muse.ai naik-turun saat teks
            // wrap ke baris ke-2. Insets ditangani manual & stabil di bawah.
            fitsSystemWindows = false
        }
        rootView = root
        applyStableInsets(root)

        val header = LinearLayout(this).apply {
            headerView = this
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(4), dp(4))
        }
        strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }

        val switchHolder = FrameLayout(this)
        allSwitch = Switch(this).apply {
            isChecked = allActive
            scaleX = 0.7f
            scaleY = 0.7f
        }
        // Sejajar baris switch Kendali (28dp teratas), bukan tengah kolom.
        switchHolder.addView(allSwitch, FrameLayout.LayoutParams(
            dp(44), dp(28), Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // Switch kecil "Kendali Browser" + titik status. Tekan lama = pengaturan.
        remoteDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(textSub)
            }
        }
        remoteSwitch = Switch(this).apply {
            isChecked = RemoteControl.isEnabled()
            scaleX = 0.7f
            scaleY = 0.7f
            contentDescription = "Kendali Browser"
        }
        remoteLabel = TextView(this).apply {
            text = "Kendali"
            textSize = 8f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(textSub)
        }
        // Komposisi kanan atas rapat ke tepi kanan: titik hijau mepet
        // switch Kendali (jarak 2dp), label "Kendali"/nama agent center
        // persis terhadap switch di atasnya (lebar label = lebar switch,
        // rata kanan), kolom kontrol sesempit mungkin agar deretan slot
        // dapat ruang lebih dan tidak terpotong berlebihan.
        val remoteTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            addView(remoteDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(2)
            })
            addView(remoteSwitch, LinearLayout.LayoutParams(dp(44), dp(28)))
        }
        val remoteHolder = FrameLayout(this).apply {
            addView(remoteTopRow, FrameLayout.LayoutParams(MATCH_PARENT, dp(28), Gravity.TOP))
            addView(remoteLabel, FrameLayout.LayoutParams(dp(44), dp(12),
                Gravity.BOTTOM or Gravity.END))
            setOnLongClickListener { showRemoteSettings(); true }
        }
        remoteSwitch.setOnLongClickListener { showRemoteSettings(); true }

        header.addView(stripScroll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(remoteHolder, LinearLayout.LayoutParams(dp(54), dp(40)).apply {
            marginStart = dp(4)
        })
        header.addView(switchHolder, LinearLayout.LayoutParams(dp(46), dp(40)).apply {
            marginStart = dp(2)
            marginEnd = dp(0)
        })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
            progressTintList = ColorStateList.valueOf(accent)
        }
        container = FrameLayout(this).apply { setBackgroundColor(bg) }
        // Pill melayang aktivitas agent background: muncul saat agent aktif
        // memakai browser di slotnya, hilang sendiri setelah 60 detik idle.
        // Tap = lihat browser kerja agent (nonton, agent tetap jalan);
        // pause hanya bila user klik halaman; di browser + pause, tap = balikin.
        agentPill = TextView(this).apply {
            visibility = View.GONE
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#1F2430"))
                setStroke(dp(1), Color.parseColor("#3A4152"))
            }
            elevation = dp(6).toFloat()
            setOnClickListener { onAgentPillClicked() }
        }
        container.addView(
            agentPill,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(18) }
        )
        // Tombol "← Chat": muncul saat slot yang dilihat bukan chat muse.ai
        // (mis. halaman GitHub saat ambil alih browser agent) atau popup
        // browser terbuka. Hilang sendiri begitu sudah di chat.
        backToChatButton = TextView(this).apply {
            visibility = View.GONE
            text = "\u2190 Chat"
            contentDescription = "Kembali ke chat"
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(accent)
                setStroke(dp(1), Color.parseColor("#3A4152"))
            }
            elevation = dp(6).toFloat()
            setOnClickListener { onBackToChatClicked() }
        }
        container.addView(
            backToChatButton,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START)
                .apply { bottomMargin = dp(18); marginStart = dp(14) }
        )
        agentCursor = AgentCursorView(this)
        container.addView(
            agentCursor,
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        )
        // Ikon Browser: overlay native persis di kiri ikon call header chat
        // (lingkaran putih telepon di kanan atas area chat, gift di kanannya).
        // Diikat ke kanan container dengan margin tetap selebar gift+call+
        // celahnya, sejajar baris ikon itu, jadi tidak menggeser deretan
        // Kalibrasi dari screenshot HP Jasa (Build #67): ikon digeser
        // turun 4dp dan kiri 6dp, glyph diperkecil (padding 10dp),
        // agar lingkaran/glyph/jarak globe->call sama dengan call->gift.
        // slot/header MuseHub. Ukuran, lingkaran latar, dan tema sama
        // dengan ikon call (terang/gelap mengikuti tema aplikasi).
        browserButton = ImageButton(this).apply {
            visibility = View.GONE
            setImageResource(R.drawable.ic_browser_globe)
            imageTintList = ColorStateList.valueOf(textMain)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (dark) Color.parseColor("#262A33") else Color.WHITE)
            }
            elevation = dp(3).toFloat()
            contentDescription = "Buka browser kerja slot ini"
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onBrowserButtonClicked() }
            // Tekan lama: pin/lepas halaman kerja slot ini agar tidak
            // ditutup otomatis setelah 20 menit nganggur.
            setOnLongClickListener {
                val id = currentId
                if (id != -1 && Hub.hasWorkView(id)) {
                    val pinned = RemoteControl.toggleUserWorkPin(id)
                    toast(
                        if (pinned) "Browser kerja di-pin — tidak ditutup otomatis"
                        else "Pin browser kerja dilepas — tutup otomatis 20 menit nganggur",
                        false
                    )
                    updateBrowserButton()
                }
                true
            }
        }
        container.addView(
            browserButton,
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END)
                .apply { topMargin = dp(12); marginEnd = dp(98) }
        )

        // Chip crop native: tampil hanya selama lampiran gambar yang
        // dipilih user masih pending di typing box chat slot ini.
        cropChip = TextView(this).apply {
            visibility = View.GONE
            text = "\u2702 Crop"
            contentDescription = "Crop gambar lampiran"
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            elevation = dp(6).toFloat()
            // Chip tidak boleh mencuri fokus dari textarea WebView.
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { onCropChipClicked() }
        }
        styleCropChip()
        // Di tepi kiri tengah layar, jauh dari typing box dan keyboard:
        // posisi bawah lama (208dp dari bawah container) mendarat tepat
        // di atas typing box saat keyboard terbuka (adjustResize
        // menyusutkan container), sehingga menutupi area ketik dan
        // membuat ngetik susah selama chip tampil.
        container.addView(
            cropChip,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START)
                .apply { marginStart = dp(8) }
        )

        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(2)))
        root.addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        allSwitch.setOnCheckedChangeListener { _, checked -> setAllActive(checked) }
        Hub.onProgress = { id, p -> onProgress(id, p) }
        Hub.onUnread = { runOnUiThread { updateBadges() } }
        Hub.onFileChooser = { accountId, isWork, callback, params ->
            // Jembatan file: upload agent yang di-arm untuk browser kerja akun
            // ini langsung mengisi file-chooser, tanpa picker manual. Di luar
            // itu (chat / tidak ada arm) picker manual seperti biasa.
            val armed = if (isWork) {
                RemoteControl.consumeArmedUpload(
                    accountId,
                    params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                )
            } else null to false
            when {
                armed.second && armed.first != null -> {
                    toast("File agent terpasang", false)
                    callback.onReceiveValue(arrayOf(armed.first!!))
                    true
                }
                armed.second -> {
                    toast("Upload agent ditolak halaman (tipe file tidak cocok)", false)
                    callback.onReceiveValue(null)
                    true
                }
                else -> {
                    pendingChooserAccount = accountId
                    pendingChooserIsWork = isWork
                    android.util.Log.d("MuseHubCrop", "chooser tertangkap akun=$accountId work=$isWork")
                    launchFileChooser(callback, params)
                }
            }
        }
        Hub.onChatTheme = { accountId, darkTheme ->
            if (accountId == currentId) runOnUiThread { applyChatTheme(darkTheme) }
        }
        Hub.onCropImageRequest = { _, webView, bytes, _, index ->
            runOnUiThread { showCropDialog(webView, bytes, index) }
        }
        Hub.onPermissionRequest = { req -> handleWebPermission(req) }
        Hub.onGeolocationRequest = { origin, callback -> handleGeolocation(origin, callback) }
        Hub.onUrlChanged = { id -> if (id == currentId) runOnUiThread { updateBackToChatButton(); updateBrowserButton() } }
        Hub.onUserPageInteraction = { id ->
            // Klik/ketik/scroll user di halaman browser kerja agent = pause.
            // Nonton saja / sentuhan di chat tidak.
            RemoteControl.onUserInteractedWithPage(id)
            runOnUiThread { updateAgentPill() }
        }
        Hub.onWorkPopupBackToChat = { id ->
            // Popup browser kerja tap "← Chat": pulang ke chat, halaman
            // agent di browser kerja tetap hidup di belakang.
            runOnUiThread {
                if (viewingWorkId == id) hideWorkBrowser()
                RemoteControl.onUserReturnedToChat(id)
                updateAgentPill()
                updateBackToChatButton()
            }
        }

        remoteSwitch.setOnCheckedChangeListener { _, checked -> onRemoteSwitchChanged(checked) }
        RemoteControl.onStateChanged = { connected, agentName ->
            updateRemoteUi(connected, agentName)
            updateAgentPill()
            updateBrowserButton()
        }
        RemoteControl.onPairRequest = { agentId, name, fingerprint -> showPairDialog(agentId, name, fingerprint) }
        RemoteControl.onPaymentApprovalRequest = { name, accountId, label, url, respond ->
            showPaymentApprovalDialog(name, accountId, label, url, respond)
        }
        RemoteControl.onSlotAssignRequest = { agentId, name, respond ->
            showSlotAssignDialog(name, respond)
        }
        RemoteControl.onShopeeGrantRequest = { _, name, accountId, fingerprint, respond ->
            showShopeeGrantDialog(name, accountId, fingerprint, respond)
        }
        RemoteControl.onActivityChanged = { updateAgentPill(); updateBrowserButton() }
        RemoteControl.onAgentCursor = { name, accountId, rect, viewport ->
            showAgentCursor(name, accountId, rect, viewport)
        }
        RemoteControl.onAgentCursorHide = { hideAgentCursor() }
        RemoteControl.currentAccountProvider = { currentId }
        updateRemoteUi(RemoteControl.isConnected(), RemoteControl.activeAgent())

        if (!multi && (!prefs.getBoolean("warned_no_multi", false) || Hub.accounts.size > 1)) {
            prefs.edit().putBoolean("warned_no_multi", true).apply()
            toast("WebView HP ini belum mendukung multi-akun. Update Android System WebView / Chrome di Play Store.", true)
        }
        buildStrip()
        val last = prefs.getInt("last", Hub.accounts.first().id)
        open(Hub.accounts.firstOrNull { it.id == last }?.id ?: Hub.accounts.first().id)

        if (bgEnabled) startKeepAlive()
        if (needsNotificationPermission()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        } else if (!bgEnabled) {
            window.decorView.post { askBackgroundConsent() }
        }
        handleIntent(intent)
        AppUpdater.checkInBackground(this)
    }

    // --- Crop gambar ringan -------------------------------------------------
    // Alur: pilih gambar -> thumbnail di typing box -> klik thumbnail ->
    // dialog crop ini -> hasil mengganti lampiran. Tidak diklik = kirim
    // biasa tanpa perubahan. Tanpa library: Canvas + sentuhan bawaan.

    private inner class CropView(context: Context, val bitmap: android.graphics.Bitmap) : View(context) {
        var square = false
            set(v) { field = v; if (v) makeSquare(); invalidate() }
        private val imgRect = android.graphics.RectF()
        private val crop = android.graphics.RectF()
        private var dragCorner = -1 // 0 TL 1 TR 2 BL 3 BR, 4 = geser kotak
        private var lastX = 0f; private var lastY = 0f
        private val dimPaint = android.graphics.Paint().apply { color = Color.argb(140, 0, 0, 0) }
        private val linePaint = android.graphics.Paint().apply {
            color = Color.WHITE; style = android.graphics.Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
        }
        private val handlePaint = android.graphics.Paint().apply { color = Color.WHITE }
        private val scaleDetector = android.view.ScaleGestureDetector(context,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    val cx = crop.centerX(); val cy = crop.centerY()
                    var w = crop.width() * d.scaleFactor
                    var h = crop.height() * d.scaleFactor
                    w = w.coerceIn(dp(48).toFloat(), imgRect.width())
                    h = if (square) w else h.coerceIn(dp(48).toFloat(), imgRect.height())
                    crop.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
                    clampCrop(); invalidate(); return true
                }
            })

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            val scale = minOf(w.toFloat() / bitmap.width, h.toFloat() / bitmap.height)
            val dw = bitmap.width * scale; val dh = bitmap.height * scale
            imgRect.set((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2)
            if (crop.isEmpty) {
                val ix = imgRect.width() * 0.08f; val iy = imgRect.height() * 0.08f
                crop.set(imgRect.left + ix, imgRect.top + iy, imgRect.right - ix, imgRect.bottom - iy)
                if (square) makeSquare()
            }
        }

        private fun makeSquare() {
            if (crop.isEmpty) return
            val side = minOf(crop.width(), crop.height())
            val cx = crop.centerX(); val cy = crop.centerY()
            crop.set(cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2)
            clampCrop()
        }

        private fun clampCrop() {
            val min = dp(48).toFloat()
            if (crop.width() < min) crop.right = crop.left + min
            if (crop.height() < min) crop.bottom = crop.top + min
            if (crop.left < imgRect.left) crop.offset(imgRect.left - crop.left, 0f)
            if (crop.top < imgRect.top) crop.offset(0f, imgRect.top - crop.top)
            if (crop.right > imgRect.right) crop.offset(imgRect.right - crop.right, 0f)
            if (crop.bottom > imgRect.bottom) crop.offset(0f, imgRect.bottom - crop.bottom)
            crop.left = maxOf(crop.left, imgRect.left); crop.top = maxOf(crop.top, imgRect.top)
            crop.right = minOf(crop.right, imgRect.right); crop.bottom = minOf(crop.bottom, imgRect.bottom)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bitmap, null, imgRect, null)
            // Gelapkan area di luar kotak crop.
            canvas.drawRect(imgRect.left, imgRect.top, imgRect.right, crop.top, dimPaint)
            canvas.drawRect(imgRect.left, crop.bottom, imgRect.right, imgRect.bottom, dimPaint)
            canvas.drawRect(imgRect.left, crop.top, crop.left, crop.bottom, dimPaint)
            canvas.drawRect(crop.right, crop.top, imgRect.right, crop.bottom, dimPaint)
            canvas.drawRect(crop, linePaint)
            val r = dp(7).toFloat()
            listOf(crop.left to crop.top, crop.right to crop.top,
                crop.left to crop.bottom, crop.right to crop.bottom)
                .forEach { (x, y) -> canvas.drawCircle(x, y, r, handlePaint) }
        }

        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            scaleDetector.onTouchEvent(e)
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y
                    val corners = listOf(crop.left to crop.top, crop.right to crop.top,
                        crop.left to crop.bottom, crop.right to crop.bottom)
                    dragCorner = corners.indexOfFirst {
                        kotlin.math.hypot(e.x - it.first, e.y - it.second) < dp(36)
                    }
                    if (dragCorner < 0 && crop.contains(e.x, e.y)) dragCorner = 4
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount > 1) return true // pinch ditangani detector
                    val dx = e.x - lastX; val dy = e.y - lastY
                    lastX = e.x; lastY = e.y
                    when (dragCorner) {
                        0 -> { crop.left += dx; crop.top += dy }
                        1 -> { crop.right += dx; crop.top += dy }
                        2 -> { crop.left += dx; crop.bottom += dy }
                        3 -> { crop.right += dx; crop.bottom += dy }
                        4 -> crop.offset(dx, dy)
                    }
                    if (square && dragCorner in 0..3) {
                        val side = maxOf(crop.width(), crop.height())
                        if (dragCorner == 0 || dragCorner == 2) crop.left = crop.right - side
                        else crop.right = crop.left + side
                        if (dragCorner == 0 || dragCorner == 1) crop.top = crop.bottom - side
                        else crop.bottom = crop.top + side
                    }
                    clampCrop(); invalidate()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> dragCorner = -1
            }
            return true
        }

        /** Hasil crop sebagai JPEG terkompres seperlunya (maks sisi 2048). */
        fun croppedJpeg(): ByteArray? {
            if (imgRect.width() <= 0 || crop.isEmpty) return null
            val sx = bitmap.width / imgRect.width(); val sy = bitmap.height / imgRect.height()
            val x = ((crop.left - imgRect.left) * sx).toInt().coerceIn(0, bitmap.width - 1)
            val y = ((crop.top - imgRect.top) * sy).toInt().coerceIn(0, bitmap.height - 1)
            val w = (crop.width() * sx).toInt().coerceIn(1, bitmap.width - x)
            val h = (crop.height() * sy).toInt().coerceIn(1, bitmap.height - y)
            var out = android.graphics.Bitmap.createBitmap(bitmap, x, y, w, h)
            val maxSide = maxOf(out.width, out.height)
            if (maxSide > 2048) {
                val f = 2048f / maxSide
                out = android.graphics.Bitmap.createScaledBitmap(
                    out, (out.width * f).toInt().coerceAtLeast(1),
                    (out.height * f).toInt().coerceAtLeast(1), true)
            }
            val bos = java.io.ByteArrayOutputStream()
            out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, bos)
            return bos.toByteArray()
        }
    }

    private fun decodeForCrop(bytes: ByteArray): android.graphics.Bitmap? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: return null
            // Hormati orientasi EXIF foto kamera.
            try {
                val exif = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                val deg = when (exif.getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (deg != 0f) {
                    val m = android.graphics.Matrix().apply { postRotate(deg) }
                    bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }
            } catch (_: Exception) { }
            bmp
        } catch (_: Exception) { null }
    }

    private fun showCropDialog(
        webView: android.webkit.WebView, bytes: ByteArray, index: Int,
        onReplaced: ((String, ByteArray) -> Unit)? = null
    ) {
        if (isFinishing || isDestroyed) return
        val bmp = decodeForCrop(bytes)
        if (bmp == null) { toast("Gambar tidak bisa dibaca untuk crop.", false); return }
        val cropView = CropView(this, bmp)
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(2))
        }
        val freeBtn = Button(this).apply { text = "Bebas" }
        val squareBtn = Button(this).apply { text = "1:1" }
        fun markMode() {
            freeBtn.alpha = if (cropView.square) 0.5f else 1f
            squareBtn.alpha = if (cropView.square) 1f else 0.5f
        }
        freeBtn.setOnClickListener { cropView.square = false; markMode() }
        squareBtn.setOnClickListener { cropView.square = true; markMode() }
        modeRow.addView(freeBtn); modeRow.addView(squareBtn); markMode()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(cropView, LinearLayout.LayoutParams(MATCH_PARENT, dp(420)))
            addView(modeRow)
        }
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Crop gambar")
            .setView(box)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Selesai") { _, _ ->
                val jpeg = cropView.croppedJpeg()
                if (jpeg == null) toast("Crop gagal.", false)
                else Hub.replaceAttachment(webView, index, jpeg) { result ->
                    android.util.Log.d("MuseHubCrop", "ganti lampiran hasil=$result")
                    runOnUiThread {
                        onReplaced?.invoke(result, jpeg)
                        toast(
                            when (result) {
                                "ok" -> "Hasil crop terpasang, tinggal kirim."
                                "restored", "intact" ->
                                    "Hasil crop gagal dipasang, lampiran asli tetap utuh."
                                else -> "Hasil crop gagal dipasang."
                            },
                            false
                        )
                    }
                }
            }
            .show()
    }

    private fun styleCropChip() {
        if (!::cropChip.isInitialized) return
        cropChip.setTextColor(textMain)
        cropChip.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (dark) Color.parseColor("#262A33") else Color.WHITE)
            setStroke(dp(1), if (dark) Color.parseColor("#3A4152") else Color.parseColor("#D8DCE3"))
        }
    }

    private fun updateCropChipVisibility() {
        if (!::cropChip.isInitialized) return
        val show = pendingCrop != null && pendingCrop!!.accountId == currentId &&
            viewingWorkId == -1
        val target = if (show) View.VISIBLE else View.GONE
        // Hanya sentuh hierarki view saat berubah: bringChildToFront di
        // tiap poll (1,5 dtk) memicu layout berulang di atas WebView
        // yang sedang dipakai mengetik.
        if (cropChip.visibility != target) {
            cropChip.visibility = target
            if (show) container.bringChildToFront(cropChip)
        }
    }

    private fun clearPendingCrop(reason: String) {
        val pending = pendingCrop ?: return
        pendingCrop = null
        cropPollHandler.removeCallbacks(cropPoll)
        try { pending.cacheFile.delete() } catch (_: Exception) { }
        android.util.Log.d("MuseHubCrop", "chip hilang: $reason")
        updateCropChipVisibility()
    }

    private fun imeVisibleNow(): Boolean {
        if (imeVisible) return true
        if (Build.VERSION.SDK_INT >= 30 || !::rootView.isInitialized) return false
        // API <30: bandingkan frame terlihat dengan tinggi root.
        val rect = android.graphics.Rect()
        rootView.getWindowVisibleDisplayFrame(rect)
        return rootView.height > 0 && rect.height() < rootView.height * 0.85
    }

    private fun pollPendingCrop() {
        val pending = pendingCrop ?: return
        if (System.currentTimeMillis() - pending.sinceMs > 10 * 60_000L) {
            clearPendingCrop("kedaluwarsa 10 menit")
            return
        }
        val webView = Hub.chatView(pending.accountId)
        if (webView == null) { clearPendingCrop("webview hilang"); return }
        Hub.attachmentCount(webView) { count ->
            runOnUiThread {
                val cur = pendingCrop ?: return@runOnUiThread
                if (cur !== pending) return@runOnUiThread
                when {
                    count >= 1 -> cur.seenAttachment = true
                    count == 0 && cur.seenAttachment -> {
                        // Terkirim atau dihapus user (tap x): chip hilang.
                        clearPendingCrop("lampiran terkirim/dihapus")
                        return@runOnUiThread
                    }
                    count == 0 && System.currentTimeMillis() - cur.sinceMs > 30_000L -> {
                        clearPendingCrop("lampiran tidak pernah tampil")
                        return@runOnUiThread
                    }
                }
                updateCropChipVisibility()
                cropPollHandler.postDelayed(cropPoll, 3_000L)
            }
        }
    }

    private fun onCropChipClicked() {
        val pending = pendingCrop ?: return
        val webView = Hub.chatView(pending.accountId) ?: return
        android.util.Log.d("MuseHubCrop", "chip di-tap")
        val bytes = try { pending.cacheFile.readBytes() } catch (_: Exception) { null }
        if (bytes == null || bytes.isEmpty()) {
            toast("Salinan gambar untuk crop tidak terbaca.", false)
            clearPendingCrop("cache tidak terbaca")
            return
        }
        showCropDialog(webView, bytes, 0) { result, jpeg ->
            when (result) {
                "ok" -> {
                    // Salinan cache ikut hasil crop: crop ulang mulai dari sini.
                    try { pending.cacheFile.writeBytes(jpeg) } catch (_: Exception) { }
                    updateCropChipVisibility()
                }
                "failed", "timeout" -> clearPendingCrop("ganti lampiran gagal: $result")
                else -> updateCropChipVisibility() // restored/intact: chip tetap
            }
        }
    }

    /** Setelah user memilih file di chat utama: bila tepat satu gambar,
     *  salin ke cache dan tampilkan chip crop. Multi/non-gambar: alur
     *  biasa, chip lama dibersihkan. Aslinya sudah dikirim ke halaman
     *  sebelum ini dipanggil, jadi thumbnail muncul seperti biasa. */
    private fun maybeStartCropChip(uris: List<Uri>) {
        val accountId = pendingChooserAccount
        val isWork = pendingChooserIsWork
        pendingChooserAccount = -1
        pendingChooserIsWork = false
        if (isWork || accountId == -1 || uris.size != 1) {
            if (uris.isNotEmpty()) clearPendingCrop("pilihan multi/non-chat")
            return
        }
        val uri = uris[0]
        val mime = (try { contentResolver.getType(uri) } catch (_: Exception) { null })
            ?.lowercase() ?: ""
        val host = try {
            Uri.parse(Hub.chatView(accountId)?.url ?: "").host?.lowercase()
        } catch (_: Exception) { null }
        if (!mime.startsWith("image/") ||
            !(host == "muse.ai" || host?.endsWith(".muse.ai") == true)) {
            clearPendingCrop("bukan gambar chat muse.ai")
            return
        }
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null || bytes.isEmpty() || bytes.size > 25_000_000) {
                    android.util.Log.d("MuseHubCrop", "salinan cache gagal/terlalu besar")
                    return@Thread
                }
                val bounds = android.graphics.BitmapFactory.Options()
                    .apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    android.util.Log.d("MuseHubCrop", "salinan cache bukan gambar terbaca")
                    return@Thread
                }
                val dir = java.io.File(cacheDir, "crop-pending").apply { mkdirs() }
                val file = java.io.File(dir, "pending_${System.currentTimeMillis()}.img")
                file.writeBytes(bytes)
                runOnUiThread {
                    clearPendingCrop("diganti gambar baru")
                    pendingCrop = PendingCrop(accountId, file, mime, System.currentTimeMillis())
                    android.util.Log.d(
                        "MuseHubCrop",
                        "chip tampil akun=$accountId bytes=${bytes.size} mime=$mime")
                    updateCropChipVisibility()
                    cropPollHandler.removeCallbacks(cropPoll)
                    cropPollHandler.postDelayed(cropPoll, 3_000L)
                }
            } catch (e: Exception) {
                android.util.Log.d("MuseHubCrop", "salinan cache error: ${e.message}")
            }
        }.start()
    }

    private fun launchFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams?
    ): Boolean {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
        pendingCameraUri = null
        pendingCameraFile = null
        val multiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val accept = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
        val wantsImage = accept.isEmpty() || accept.any {
            it == "*/*" || it.startsWith("image/") || it.lowercase() in
                listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".heif")
        }
        val wantsVideo = accept.any { it.startsWith("video/") }
        val capture = params?.isCaptureEnabled == true

        // Intent galeri/file sesuai accept types & mode multiple halaman.
        val galleryIntent = try {
            params?.createIntent()?.apply {
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        } catch (_: Exception) { null } ?: Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = accept.firstOrNull { it.contains("/") } ?: "*/*"
            if (accept.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }

        // Intent kamera sistem (tanpa izin kamera manual): foto ditulis ke
        // file cache lewat FileProvider, URI-nya dikembalikan ke WebView.
        val cameraIntent = if (wantsImage || wantsVideo) buildCameraIntent(wantsVideo && !wantsImage) else null

        // Halaman minta capture langsung -> buka kamera saja.
        if (capture && cameraIntent != null) {
            return try {
                startActivityForResult(cameraIntent, FILE_CHOOSER_REQ); true
            } catch (_: Exception) { launchGalleryOnly(galleryIntent) }
        }
        // Accept gambar umum -> chooser Kamera + Galeri/File.
        if (cameraIntent != null) {
            return try {
                val chooser = Intent.createChooser(galleryIntent, "Kamera atau Galeri")
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
                startActivityForResult(chooser, FILE_CHOOSER_REQ); true
            } catch (_: Exception) { launchGalleryOnly(galleryIntent) }
        }
        return launchGalleryOnly(galleryIntent)
    }

    private fun launchGalleryOnly(galleryIntent: Intent): Boolean = try {
        startActivityForResult(Intent.createChooser(galleryIntent, "Pilih File"), FILE_CHOOSER_REQ)
        true
    } catch (_: Exception) {
        val cb = filePathCallback; filePathCallback = null
        pendingCameraUri = null; pendingCameraFile = null
        toast("Gagal membuka pemilih file di HP.", false)
        cb?.onReceiveValue(null)
        false
    }

    private fun buildCameraIntent(video: Boolean): Intent? {
        return try {
            val dir = java.io.File(cacheDir, "camera").apply { mkdirs() }
            val ext = if (video) "mp4" else "jpg"
            val file = java.io.File(dir, "capture_${System.currentTimeMillis()}.$ext")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            pendingCameraUri = uri
            pendingCameraFile = file
            Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            pendingCameraUri = null; pendingCameraFile = null; null
        }
    }

    /**
     * Perkecil foto kamera sebelum diserahkan ke WebView. Hanya bekerja
     * bila sisi terpanjang > 2048px atau file > 1,5 MB; di bawah itu
     * mengembalikan null (file asli dipakai apa adanya). Hasil JPEG q85
     * sisi maks 2048 dengan orientasi EXIF diterapkan, ditulis ke file
     * cache baru di folder kamera yang sama. Semua kegagalan -> null,
     * pemanggil menyerahkan file asli. Jalan di thread latar pemanggil.
     */
    private fun normalizeCameraPhoto(file: java.io.File): java.io.File? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxSide <= 0) return null
            if (maxSide <= 2048 && file.length() <= 1_500_000L) return null
            var sample = 1
            while (maxSide / (sample * 2) >= 2048) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return null
            // Hormati orientasi EXIF foto kamera (sama seperti jalur crop).
            try {
                val exif = android.media.ExifInterface(file.absolutePath)
                val deg = when (exif.getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL)) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (deg != 0f) {
                    val m = android.graphics.Matrix().apply { postRotate(deg) }
                    bmp = android.graphics.Bitmap.createBitmap(
                        bmp, 0, 0, bmp.width, bmp.height, m, true)
                }
            } catch (_: Exception) { }
            val side = maxOf(bmp.width, bmp.height)
            if (side > 2048) {
                val f = 2048f / side
                bmp = android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * f).toInt().coerceAtLeast(1),
                    (bmp.height * f).toInt().coerceAtLeast(1), true)
            }
            val out = java.io.File(
                file.parentFile, "capture_${System.currentTimeMillis()}_kirim.jpg")
            java.io.FileOutputStream(out).use { stream ->
                if (!bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, stream)) {
                    out.delete(); return null
                }
            }
            if (out.length() <= 0L) { out.delete(); return null }
            android.util.Log.d(
                "MuseHubCamera",
                "foto kamera dinormalkan ${file.length()} -> ${out.length()} bytes " +
                    "${bounds.outWidth}x${bounds.outHeight} -> ${bmp.width}x${bmp.height}")
            out
        } catch (e: Exception) {
            android.util.Log.d("MuseHubCamera", "normalisasi gagal, pakai asli: ${e.message}")
            null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_CHOOSER_REQ) {
            val cb = filePathCallback ?: return
            filePathCallback = null
            val camUri = pendingCameraUri
            val camFile = pendingCameraFile
            pendingCameraUri = null
            pendingCameraFile = null
            if (resultCode != RESULT_OK) {
                camFile?.delete()
                pendingChooserAccount = -1
                cb.onReceiveValue(null)
                return
            }
            val clip = data?.clipData
            val uri = data?.data
            val picked: List<Uri> = when {
                clip != null && clip.itemCount > 0 ->
                    List(clip.itemCount) { i -> clip.getItemAt(i).uri }
                uri != null -> listOf(uri)
                // Hasil kamera: data kosong, foto ada di file EXTRA_OUTPUT.
                camUri != null && camFile != null && camFile.length() > 0 ->
                    listOf(camUri)
                else -> emptyList()
            }
            if (picked.isEmpty()) {
                camFile?.delete()
                pendingChooserAccount = -1
                cb.onReceiveValue(null)
            } else if (camUri != null && camFile != null && picked == listOf(camUri) &&
                camFile.extension.equals("jpg", ignoreCase = true)) {
                // Foto kamera resolusi penuh (sering 4000px+, beberapa MB)
                // yang diserahkan apa adanya membuat upload muse.ai
                // menggantung di "sending" sampai error, sedangkan
                // screenshot/galeri yang lebih kecil terkirim biasa.
                // Normalkan dulu di thread latar: sisi maks 2048, JPEG
                // q85, orientasi EXIF diterapkan. Foto kecil dan semua
                // pilihan galeri tidak disentuh. Gagal normalisasi =
                // file asli tetap diserahkan, tidak ada yang hilang.
                Thread {
                    val normalized = normalizeCameraPhoto(camFile)
                    runOnUiThread {
                        val deliver = if (normalized != null) {
                            try {
                                listOf(FileProvider.getUriForFile(
                                    this, "$packageName.fileprovider", normalized))
                            } catch (_: Exception) { picked }
                        } else picked
                        cb.onReceiveValue(deliver.toTypedArray())
                        maybeStartCropChip(deliver)
                    }
                }.start()
            } else {
                // Aslinya ke halaman dulu seperti biasa (thumbnail muncul),
                // salinan cache + chip crop menyusul tanpa menghalangi.
                cb.onReceiveValue(picked.toTypedArray())
                maybeStartCropChip(picked)
            }
        }
    }

    @Suppress("DEPRECATION")
    /**
     * Insets stabil anti-jitter keyboard.
     * API 30+: edge-to-edge, padding root = status bar (atas) dan
     * max(keyboard, nav bar) (bawah). Padding hanya diubah bila nilainya
     * benar-benar berubah, jadi mengetik/wrap teks di WebView tidak pernah
     * memicu resize native berulang. Tanpa WindowInsetsAnimation.
     * API <30: perilaku lama (fitsSystemWindows + adjustResize).
     */
    private fun applyStableInsets(root: View) {
        if (Build.VERSION.SDK_INT < 30) {
            root.fitsSystemWindows = true
            return
        }
        window.setDecorFitsSystemWindows(false)
        var lastL = -1; var lastT = -1; var lastR = -1; var lastB = -1
        // Ratchet tinggi keyboard: selama IME terbuka, padding bawah hanya
        // boleh naik (dan itu pun hanya bila naiknya berarti, >12dp, mis.
        // panel emoji). Inset IME yang berfluktuasi kecil saat mengetik
        // (strip saran Gboard, animasi, scroll-into-view WebView) tidak lagi
        // me-resize WebView bolak-balik yang bikin kotak chat naik-turun.
        var imeStable = 0
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout()
            )
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            imeVisible = ime.bottom > 0
            if (ime.bottom <= 0) {
                imeStable = 0
            } else if (imeStable == 0 || ime.bottom > imeStable + dp(12)) {
                imeStable = ime.bottom
            }
            val bottom = maxOf(bars.bottom, imeStable)
            if (bars.left != lastL || bars.top != lastT || bars.right != lastR || bottom != lastB) {
                lastL = bars.left; lastT = bars.top; lastR = bars.right; lastB = bottom
                v.setPadding(bars.left, bars.top, bars.right, bottom)
            }
            android.view.WindowInsets.CONSUMED
        }
        root.requestApplyInsets()
    }

    private fun styleSystemBars() {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.setBackgroundColor(bg)
        window.decorView.systemUiVisibility = if (!dark) {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else 0
    }

    private fun initialOf(name: String): String {
        val m = Regex("""^Akun\s*(\d+)$""", RegexOption.IGNORE_CASE).find(name.trim())
        if (m != null) return m.groupValues[1]
        return name.trim().take(1).uppercase().ifEmpty { "?" }
    }

    private fun makeAvatar(acc: Acc): TextView {
        return TextView(this).apply {
            text = initialOf(acc.name)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette[(acc.id - 1).mod(palette.size)])
            }
        }
    }

    private fun makeLabel(t: String): TextView {
        return TextView(this).apply {
            text = t
            textSize = 10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextColor(textSub)
        }
    }

    private fun buildStrip(animateId: Int = -1) {
        strip.removeAllViews()
        slots.clear()
        Hub.accounts.forEach { acc ->
            val av = makeAvatar(acc)
            val lb = makeLabel(acc.name)
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setOnClickListener { open(acc.id) }
                setOnLongClickListener { showMenu(acc); true }
            }
            item.addView(lb, LinearLayout.LayoutParams(dp(46), WRAP_CONTENT))
            val dot = View(this).apply {
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E5484D"))
                    setStroke(dp(1), bg)
                }
            }
            val box = FrameLayout(this)
            box.addView(av, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            box.addView(dot, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.TOP or Gravity.END))
            item.addView(box, LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(2) })
            strip.addView(item, LinearLayout.LayoutParams(dp(50), WRAP_CONTENT))
            slots[acc.id] = Slot(item, av, lb, dot)
        }

        val plusItem = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnClickListener { askNewAccount() }
        }
        val plus = TextView(this).apply {
            text = "+"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(textSub)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), textSub, dp(3).toFloat(), dp(2).toFloat())
            }
        }
        plusItem.addView(makeLabel("Tambah"), LinearLayout.LayoutParams(dp(46), WRAP_CONTENT))
        plusItem.addView(plus, LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(2) })
        strip.addView(plusItem, LinearLayout.LayoutParams(dp(50), WRAP_CONTENT))

        updateSelection(false)
        updateBadges()
        if (animateId != -1) {
            slots[animateId]?.root?.let {
                it.scaleX = 0f
                it.scaleY = 0f
                it.animate().scaleX(1f).scaleY(1f).setDuration(220).start()
            }
        }
    }

    private fun updateSelection(animated: Boolean) {
        Hub.accounts.forEach { acc ->
            val s = slots[acc.id] ?: return@forEach
            val sel = acc.id == currentId
            s.label.setTextColor(if (sel) textMain else textSub)
            s.label.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            (s.avatar.background as GradientDrawable).setStroke(if (sel) dp(2) else 0, textMain)
            val scale = if (sel) 1f else 0.82f
            val a = if (sel) 1f else 0.6f
            if (animated) {
                s.avatar.animate().scaleX(scale).scaleY(scale).alpha(a).setDuration(160).start()
            } else {
                s.avatar.scaleX = scale
                s.avatar.scaleY = scale
                s.avatar.alpha = a
            }
        }
        slots[currentId]?.let { s ->
            stripScroll.post {
                stripScroll.smoothScrollTo(s.root.left - (stripScroll.width - s.root.width) / 2, 0)
            }
        }
    }

    private fun updateBadges() {
        Hub.accounts.forEach { acc ->
            val s = slots[acc.id] ?: return@forEach
            s.dot.visibility = if (Hub.hasUnread(acc.id) && acc.id != currentId) View.VISIBLE else View.GONE
        }
    }

    private fun showTextInputDialog(
        title: String,
        message: String? = null,
        initialText: String = "",
        hintText: String = "",
        inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT,
        selectAllText: Boolean = false,
        positiveLabel: String,
        onSubmit: (String) -> Unit
    ) {
        val input = EditText(this).apply {
            setSingleLine(true)
            inputType = inputTypeFlags
            if (hintText.isNotEmpty()) hint = hintText
            setText(initialText)
            if (selectAllText && initialText.isNotEmpty()) selectAll()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(input, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val builder = AlertDialog.Builder(this, dialogThemeRes())
            .setTitle(title)
            .setView(box)
            .setPositiveButton(positiveLabel) { _, _ -> onSubmit(input.text.toString()) }
            .setNegativeButton("Batal", null)
        if (!message.isNullOrEmpty()) builder.setMessage(message)
        val dialog = builder.create()
        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        input.requestFocus()
    }

    private fun askNewAccount() {
        if (!multi && Hub.accounts.isNotEmpty()) {
            toast("Tidak bisa tambah akun: update Android System WebView dulu.", true)
            return
        }
        showTextInputDialog(
            title = "Tambah akun",
            message = "Beri nama akun ini",
            initialText = "Akun ${Hub.accounts.size + 1}",
            selectAllText = true,
            positiveLabel = "Tambah"
        ) { raw ->
            val name = raw.trim().ifEmpty { "Akun ${Hub.accounts.size + 1}" }
            val acc = Hub.createAccount(this, name)
            buildStrip(acc.id)
            open(acc.id)
        }
    }

    private fun showMenu(acc: Acc) {
        val capture = Hub.captureEnabled(this)
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle(acc.name)
            .setItems(
                arrayOf(
                    "Muat ulang",
                    "Ganti nama",
                    "Info notifikasi",
                    if (capture) "Matikan tangkap notifikasi" else "Aktifkan tangkap notifikasi",
                    "Hapus akun"
                )
            ) { _, which ->
                when (which) {
                    0 -> {
                        if (acc.id != currentId) open(acc.id)
                        Hub.chatView(acc.id)?.reload()
                    }
                    1 -> rename(acc)
                    2 -> AlertDialog.Builder(this, dialogThemeRes())
                        .setTitle("Info: ${acc.name}")
                        .setMessage(Hub.info(this, acc.id))
                        .setPositiveButton("Tutup", null)
                        .show()
                    3 -> {
                        Hub.setCapture(this, !capture)
                        Hub.destroyAll()
                        revealed.clear()
                        open(currentId)
                        toast(if (capture) "Tangkap notifikasi dimatikan" else "Tangkap notifikasi diaktifkan", false)
                    }
                    else -> confirmDelete(acc)
                }
            }
            .show()
    }

    private fun rename(acc: Acc) {
        showTextInputDialog(
            title = "Ganti nama",
            initialText = acc.name,
            selectAllText = true,
            positiveLabel = "Simpan"
        ) { raw ->
            val n = raw.trim()
            if (n.isNotEmpty()) {
                acc.name = n
                Hub.save(this)
                buildStrip()
            }
        }
    }

    private fun confirmDelete(acc: Acc) {
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Hapus ${acc.name}?")
            .setMessage("Sesi login akun ini di aplikasi dihapus. Akun Muse-nya sendiri tidak terhapus.")
            .setPositiveButton("Hapus") { _, _ -> delete(acc) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun delete(acc: Acc) {
        revealed.remove(acc.id)
        Hub.removeAccount(this, acc)
        if (multi) {
            try { ProfileStore.getInstance().deleteProfile("akun${acc.id}") } catch (e: Exception) { }
        }
        if (Hub.accounts.isEmpty()) Hub.createAccount(this, "Akun 1")
        val next = if (Hub.accounts.any { it.id == currentId }) currentId else Hub.accounts.first().id
        buildStrip()
        open(next)
    }

    private fun open(id: Int) {
        // Pindah slot manual = kembali ke chat slot itu; browser kerja
        // agent disembunyikan (halamannya tetap hidup, pill tetap tampil).
        if (viewingWorkId != -1) hideWorkBrowser()
        prefs.edit().putInt("last", id).apply()
        currentId = id
        // User memilih slot ini: bukan lagi kandidat cleanup switch OFF.
        pendingOffCleanup.remove(id)
        applyChatTheme(Hub.chatThemes[id])
        Hub.refreshChatHelpers(id)
        if (resumedFlag) {
            Hub.visibleAccountId = id
            // User membuka slot ini sendiri = nonton saja, agent tetap jalan.
            RemoteControl.onUserOpenedAccount(id)
        }
        Hub.clearUnread(id)
        NotificationHelper.cancelForAccount(this, id)

        // Hanya slot yang dibuka user yang dicatat aktivitasnya;
        // memasang slot lain (semua akun aktif) tidak boleh membuat
        // semuanya "busy" sehingga switch OFF gagal membersihkan.
        if (allActive) Hub.accounts.forEach { attachView(it.id, touch = it.id == id) }
        else attachView(id)

        Hub.ids().forEach { otherId ->
            if (otherId != id) {
                Hub.chatView(otherId)?.visibility = View.GONE
            }
        }

        val cw = Hub.chatView(id)
        cw?.visibility = View.VISIBLE
        if (cw != null) {
            container.bringChildToFront(cw)
            if (id in revealed) cw.alpha = 1f
        }
        progress.visibility = View.INVISIBLE
        if (id in revealed) fadeInCurrent()
        updateSelection(true)
        updateBadges()
        updateBackToChatButton()
        updateBrowserButton()
        updateAgentPill()
        if (pendingCrop != null && pendingCrop!!.accountId != id) {
            clearPendingCrop("pindah slot")
        }
        updateCropChipVisibility()
        // Balik ke slot ini saat keyboard masih terbuka (mis. habis
        // pindah slot buat approval agent lain): kursor composer mati
        // karena fokus hilang saat pindah, ketikan keyboard layar
        // tidak masuk. Pulihkan fokus composer supaya langsung bisa
        // ngetik tanpa klik box dulu. Keyboard tertutup = tidak
        // fokus otomatis, tidak memunculkan keyboard sendiri.
        if (imeVisibleNow()) Hub.refocusComposer(id)
    }

    @Suppress("DEPRECATION")
    private fun attachView(id: Int, touch: Boolean = true) {
        if (touch) Hub.touchActivity(id) else Hub.wakeAccount(id)
        val cw = Hub.ensure(this, id)
        val fresh = cw.parent !== container
        Hub.attach(this, id, container)
        if (cw.progress >= 70) revealed.add(id)
        if (fresh) {
            cw.alpha = 0f
            if (id !in revealed) cw.postDelayed({ reveal(id) }, 3000L)
        }
    }

    private fun reveal(id: Int) {
        if (!revealed.add(id)) return
        if (id == currentId) fadeInCurrent()
    }

    private fun fadeInCurrent() {
        val t = Hub.chatView(currentId) ?: return
        t.animate().cancel()
        t.animate().alpha(1f).setDuration(180).withEndAction {
            if (!allActive) cleanupOthers()
        }.start()
        if (allActive) {
            Hub.ids().filter { it != currentId && !Hub.isAccountBusy(it) }.forEach { other ->
                Hub.chatView(other)?.animate()?.alpha(0f)?.setDuration(180)?.start()
            }
        }
    }

    /**
     * Hancurkan WebView slot selain slot terpilih.
     *
     * [force] = user baru saja mematikan switch semua akun aktif:
     * slot lain yang tidak dipakai langsung dihentikan sekarang juga,
     * tidak menunggu "busy" 15 menit dan tidak ditahan browser
     * kerja/otak agen kecil yang sekadar pernah dibuat tapi nganggur.
     * Yang tetap dilindungi hanya slot yang benar-benar dipakai
     * (RemoteControl.isSlotInUse: sesi agent aktif, browser kerja
     * ter-pin/ditonton/paused, approval/upload/download berjalan,
     * tugas agen kecil running/paused) -- slot itu masuk
     * pendingOffCleanup dan dihancurkan begitu tidak dipakai lagi.
     *
     * Tanpa force (pindah slot biasa): perilaku lama dipertahankan,
     * slot baru dipakai dan yang punya browser kerja/otak tetap
     * hidup untuk bolak-balik cepat.
     */
    private fun cleanupOthers(force: Boolean = false) {
        val survivors = mutableSetOf<Int>()
        Hub.ids().filter { it != currentId }.forEach { other ->
            val inUse = RemoteControl.isSlotInUse(other)
            val keep = inUse ||
                (!force && Hub.isAccountBusy(other)) ||
                (!force && (Hub.hasWorkView(other) || Hub.hasBrainView(other)))
            if (keep) {
                if (force && inUse) survivors.add(other)
            } else {
                revealed.remove(other)
                Hub.destroy(other)
            }
        }
        if (force) {
            pendingOffCleanup.clear()
            pendingOffCleanup.addAll(survivors)
            offCleanupHandler.removeCallbacks(offCleanupRetry)
            if (pendingOffCleanup.isNotEmpty()) {
                offCleanupHandler.postDelayed(offCleanupRetry, 30_000L)
            }
        }
    }

    private fun onProgress(id: Int, p: Int) {
        if (p >= 70) reveal(id)
        if (id == currentId) {
            progress.progress = p
            progress.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun setAllActive(on: Boolean) {
        allActive = on
        prefs.edit().putBoolean("all", on).apply()
        if (on) {
            pendingOffCleanup.clear()
            offCleanupHandler.removeCallbacks(offCleanupRetry)
            val heavy = Hub.accounts.size >= 4
            toast(
                if (heavy) "Semua akun aktif. Butuh RAM besar, matikan kalau HP terasa berat." else "Semua akun aktif",
                heavy
            )
        } else {
            toast("Hanya akun terpilih yang aktif", false)
        }
        open(currentId)
        // OFF harus benar-benar menghentikan slot lain yang tidak
        // dipakai sekarang juga, bukan menunggu animasi fade +
        // masa "busy" 15 menit seperti sebelumnya.
        if (!on) cleanupOthers(force = true)
    }

    // ---------------------------------------------------- kendali browser

    private fun onRemoteSwitchChanged(checked: Boolean) {
        if (remoteSwitchGuard) return
        if (checked && RemoteControl.relayUrl().isBlank()) {
            toast("URL relay belum diisi (tekan lama switch)", true)
            remoteSwitchGuard = true
            remoteSwitch.isChecked = false
            remoteSwitchGuard = false
            return
        }
        if (checked && !RemoteControl.isValidRelayUrl(RemoteControl.relayUrl())) {
            toast("URL relay tidak valid (tekan lama switch untuk memperbaiki)", true)
            remoteSwitchGuard = true
            remoteSwitch.isChecked = false
            remoteSwitchGuard = false
            return
        }
        RemoteControl.setEnabled(checked)
        updateRemoteUi(RemoteControl.isConnected(), RemoteControl.activeAgent())
        updateAgentPill()
        toast(if (checked) "Kendali on" else "Kendali mati", false)
    }

    /**
     * Overlay kursor agent: meluncur ke elemen target dan menyorotnya
     * sebelum aksi dieksekusi. Murni animasi lokal, tidak menyentuh
     * halaman dan tidak menghalangi sentuhan user (pause tetap bisa).
     */
    private inner class AgentCursorView(context: Context) : View(context) {
        private val highlightPaint = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.FILL
            color = Color.parseColor("#335B5BD6")
            isAntiAlias = true
        }
        private val strokePaint = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = accent
            isAntiAlias = true
        }
        private val cursorPaint = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.FILL
            color = accent
            isAntiAlias = true
        }
        private val cursorStroke = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.WHITE
            isAntiAlias = true
        }
        private val labelPaint = android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.FILL
            color = Color.parseColor("#1F2430")
            isAntiAlias = true
        }
        private val labelTextPaint = android.graphics.Paint().apply {
            color = Color.WHITE
            textSize = dp(12).toFloat()
            typeface = Typeface.DEFAULT_BOLD
            isAntiAlias = true
        }
        private var targetRect: android.graphics.RectF? = null
        private var cursorX = 0f
        private var cursorY = 0f
        private var hasCursor = false
        private var label = ""
        private var animator: android.animation.ValueAnimator? = null
        private val hideRunnable = Runnable { hide() }

        init {
            visibility = GONE
            isClickable = false
            isFocusable = false
            elevation = dp(8).toFloat()
        }

        override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false

        fun show(agentName: String, rect: android.graphics.RectF) {
            removeCallbacks(hideRunnable)
            label = agentName
            targetRect = rect
            val destX = rect.centerX()
            val destY = rect.centerY()
            if (!hasCursor) {
                // Mulai dari tepi bawah-tengah layar agar luncurannya terlihat.
                cursorX = width / 2f
                cursorY = height.toFloat()
                hasCursor = true
            }
            visibility = VISIBLE
            bringToFront()
            animator?.cancel()
            val startX = cursorX
            val startY = cursorY
            animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 350L
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    cursorX = startX + (destX - startX) * f
                    cursorY = startY + (destY - startY) * f
                    invalidate()
                }
                start()
            }
            invalidate()
            // Hilang sendiri setelah aksi; idle/release juga menyembunyikan.
            postDelayed(hideRunnable, 1_600L)
        }

        fun hide() {
            removeCallbacks(hideRunnable)
            animator?.cancel()
            visibility = GONE
            targetRect = null
            hasCursor = false
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val rect = targetRect ?: return
            val radius = dp(8).toFloat()
            canvas.drawRoundRect(rect, radius, radius, highlightPaint)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
            // Panah kursor klasik menunjuk ke tengah target.
            val s = dp(11).toFloat()
            val path = android.graphics.Path().apply {
                moveTo(cursorX, cursorY)
                lineTo(cursorX, cursorY + s * 2.1f)
                lineTo(cursorX + s * 0.62f, cursorY + s * 1.55f)
                lineTo(cursorX + s * 1.05f, cursorY + s * 2.35f)
                lineTo(cursorX + s * 1.45f, cursorY + s * 2.15f)
                lineTo(cursorX + s * 1.02f, cursorY + s * 1.38f)
                lineTo(cursorX + s * 1.75f, cursorY + s * 1.38f)
                close()
            }
            canvas.drawPath(path, cursorPaint)
            canvas.drawPath(path, cursorStroke)
            if (label.isNotBlank()) {
                val textWidth = labelTextPaint.measureText(label)
                val padX = dp(8).toFloat()
                val padY = dp(4).toFloat()
                val labelHeight = labelTextPaint.textSize + padY * 2
                var left = cursorX + dp(16)
                var top = cursorY + dp(18)
                if (left + textWidth + padX * 2 > width) {
                    left = (width - textWidth - padX * 2).coerceAtLeast(0f)
                }
                if (top + labelHeight > height) {
                    top = (cursorY - labelHeight - dp(6)).coerceAtLeast(0f)
                }
                val labelRect = android.graphics.RectF(
                    left, top, left + textWidth + padX * 2, top + labelHeight
                )
                canvas.drawRoundRect(labelRect, dp(10).toFloat(), dp(10).toFloat(), labelPaint)
                canvas.drawText(
                    label, left + padX,
                    top + padY + labelTextPaint.textSize * 0.85f, labelTextPaint
                )
            }
        }
    }

    private lateinit var agentCursor: AgentCursorView

    /**
     * Dipanggil RemoteControl sebelum aksi: gambar kursor hanya bila user
     * sedang melihat browser kerja slot itu dan pengaturan kursor menyala.
     * Mengembalikan true bila animasi ditampilkan (aksi diberi jeda).
     */
    private fun showAgentCursor(
        agentName: String, accountId: Int,
        rect: org.json.JSONObject, viewport: org.json.JSONObject
    ): Boolean {
        if (!prefs.getBoolean("agent_cursor", true)) return false
        if (viewingWorkId != accountId) return false
        if (!::agentCursor.isInitialized || !::container.isInitialized) return false
        val viewW = container.width
        val viewH = container.height
        val cssW = viewport.optDouble("w", 0.0)
        val cssH = viewport.optDouble("h", 0.0)
        if (viewW <= 0 || viewH <= 0 || cssW <= 0 || cssH <= 0) return false
        val scaleX = viewW / cssW
        val scaleY = viewH / cssH
        val target = android.graphics.RectF(
            (rect.optDouble("x") * scaleX).toFloat(),
            (rect.optDouble("y") * scaleY).toFloat(),
            ((rect.optDouble("x") + rect.optDouble("w")) * scaleX).toFloat(),
            ((rect.optDouble("y") + rect.optDouble("h")) * scaleY).toFloat()
        )
        runOnUiThread {
            agentCursor.show(agentName, target)
            container.bringChildToFront(agentCursor)
            if (::agentPill.isInitialized && agentPill.visibility == View.VISIBLE) {
                container.bringChildToFront(agentPill)
            }
        }
        return true
    }

    private fun hideAgentCursor() {
        if (!::agentCursor.isInitialized) return
        runOnUiThread { agentCursor.hide() }
    }

    private fun updateRemoteUi(connected: Boolean, agentName: String?) {
        if (!::remoteDot.isInitialized) return
        val color = when {
            connected -> Color.parseColor("#30A46C")
            RemoteControl.isEnabled() -> Color.parseColor("#F59E0B")
            else -> textSub
        }
        (remoteDot.background as? GradientDrawable)?.setColor(color)
        remoteLabel.text = if (connected && !agentName.isNullOrBlank()) agentName else "Kendali"
    }

    /** Pill melayang: satu-satunya indikator agent background yang aktif. */
    private fun updateAgentPill() {
        if (!::agentPill.isInitialized) return
        val info = RemoteControl.activitySnapshot()
        if (info == null) {
            hideAgentCursor()
            agentPill.visibility = View.GONE
            pillHandler.removeCallbacks(pillTicker)
            return
        }
        agentPill.text = when {
            // Pause + sedang di browser kerja: tap pill = balikin ke agent.
            info.paused && viewingWorkId == info.accountId ->
                "⏸ ${info.agentName} pause — tap balikin"
            // Pause + sedang di chat: tap pill = lihat browser agent dulu.
            info.paused -> "⏸ ${info.agentName} pause — tap lihat"
            info.watching -> "● ${info.agentName} jalan — klik = pause"
            else -> "● ${info.agentName} pakai browser — tap lihat"
        }
        agentPill.contentDescription = agentPill.text
        agentPill.visibility = View.VISIBLE
        // Pill naik ke atas tombol Chat bila tombol itu tampil: tidak tumpang tindih.
        (agentPill.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = if (::backToChatButton.isInitialized &&
                backToChatButton.visibility == View.VISIBLE) dp(76) else dp(18)
            agentPill.layoutParams = lp
        }
        container.bringChildToFront(agentPill)
        if (::backToChatButton.isInitialized && backToChatButton.visibility == View.VISIBLE) {
            container.bringChildToFront(backToChatButton)
        }
        pillHandler.removeCallbacks(pillTicker)
        pillHandler.postDelayed(pillTicker, 5_000L)
    }

    /**
     * Tap pill selalu berarti MELIHAT browser kerja agent (halaman terakhir
     * utuh, mode nonton, agent tetap jalan). Satu pengecualian: user sudah
     * di browser kerja dan agent pause -> tap pill = balikin ke agent.
     */
    private fun onAgentPillClicked() {
        val info = RemoteControl.activitySnapshot() ?: run {
            updateAgentPill()
            return
        }
        if (info.paused && viewingWorkId == info.accountId) {
            RemoteControl.resumeAgent(info.agentId)
            toast("Lanjut", false)
        } else if (Hub.accounts.any { it.id == info.accountId }) {
            showWorkBrowser(info.accountId)
            toast(
                if (info.paused) "Pause — tap pill buat lanjut"
                else "Nonton — klik halaman = pause",
                false
            )
        }
        updateAgentPill()
        updateBackToChatButton()
    }

    /** Tampilkan browser kerja agent di atas chat slotnya (chat tetap hidup di bawah). */
    private fun showWorkBrowser(accountId: Int) {
        if (currentId != accountId) open(accountId)
        val w = Hub.attachWork(this, accountId, container)
        viewingWorkId = accountId
        Hub.workBrowserVisibleAccountId = accountId
        w.visibility = View.VISIBLE
        w.alpha = 1f
        container.bringChildToFront(w)
        RemoteControl.onUserOpenedAccount(accountId)
        updateBackToChatButton()
        updateBrowserButton()
        updateAgentPill()
        updateCropChipVisibility()
    }

    /** Sembunyikan browser kerja, kembali ke chat. Halaman agent tetap hidup. */
    private fun hideWorkBrowser() {
        hideAgentCursor()
        val id = viewingWorkId
        if (id == -1) return
        viewingWorkId = -1
        Hub.workBrowserVisibleAccountId = -1
        Hub.workView(id)?.visibility = View.GONE
        updateBackToChatButton()
        updateBrowserButton()
        updateAgentPill()
        updateCropChipVisibility()
    }

    /** Tombol "← Chat" tampil saat browser kerja agent terbuka / di luar chat / popup terbuka. */
    private fun updateBackToChatButton() {
        if (!::backToChatButton.isInitialized) return
        val url = if (currentId == -1) null else Hub.currentUrl(currentId)
        val show = viewingWorkId != -1 || (currentId != -1 &&
            (Hub.hasPopup(currentId) ||
                (!url.isNullOrBlank() && !Hub.isMuseChatUrl(url))))
        backToChatButton.visibility = if (show) View.VISIBLE else View.GONE
        if (backToChatButton.visibility == View.VISIBLE) container.bringChildToFront(backToChatButton)
        // Posisi pill menyesuaikan ada/tidaknya tombol Chat.
        if (::agentPill.isInitialized && agentPill.visibility == View.VISIBLE) updateAgentPill()
    }

    /**
     * Ikon Browser (overlay di kiri ikon call header chat) tampil di chat
     * slot yang halaman kerjanya masih hidup (pernah dibuat dan belum
     * ditutup), walau agent sudah release dan pill hilang. Sembunyi saat
     * browser kerja sedang dibuka, saat chat slot ini bukan tampilan chat,
     * atau halaman kerja tidak ada.
     */
    private fun updateBrowserButton() {
        if (!::browserButton.isInitialized) return
        val url = if (currentId == -1) null else Hub.currentUrl(currentId)
        val inChat = url.isNullOrBlank() || Hub.isMuseChatUrl(url)
        val show = currentId != -1 && viewingWorkId == -1 && inChat &&
            Hub.hasWorkView(currentId)
        browserButton.visibility = if (show) View.VISIBLE else View.GONE
        // Indikasi halus ter-pin: ring aksen di lingkaran ikon globe.
        val pinned = show && RemoteControl.isWorkPinned(currentId)
        (browserButton.background as? GradientDrawable)?.setStroke(
            if (pinned) dp(2) else 0,
            if (pinned) accent else Color.TRANSPARENT
        )
        browserButton.contentDescription = if (pinned) {
            "Buka browser kerja slot ini (ter-pin, tekan lama untuk lepas)"
        } else {
            "Buka browser kerja slot ini (tekan lama untuk pin)"
        }
        // WebView chat bisa terpasang belakangan dan menutupi overlay.
        if (show && ::container.isInitialized) container.bringChildToFront(browserButton)
    }

    private fun onBrowserButtonClicked() {
        val id = currentId
        if (id == -1 || !Hub.hasWorkView(id)) {
            updateBrowserButton()
            return
        }
        // Mode nonton yang sama seperti tap pill: agent tetap jalan,
        // pause hanya bila user berinteraksi dengan halaman.
        showWorkBrowser(id)
        toast("Nonton — klik halaman = pause", false)
        updateBrowserButton()
    }

    private fun onBackToChatClicked() {
        if (currentId == -1) return
        val info = RemoteControl.activitySnapshot()
        if (viewingWorkId != -1) {
            // Pulang ke chat: browser kerja disembunyikan, halamannya tetap
            // hidup. Chat di bawah tidak pernah ternavigasi pergi.
            val workId = viewingWorkId
            hideWorkBrowser()
            RemoteControl.onUserReturnedToChat(workId)
            if (info != null && info.paused && info.accountId == workId) {
                toast("Chat — agent pause", false)
            }
        } else {
            RemoteControl.onUserReturnedToChat(currentId)
            Hub.backToChat(currentId)
            if (info != null && info.paused && info.accountId == currentId) {
                toast("Chat — agent pause", false)
            }
        }
        updateBackToChatButton()
        updateBrowserButton()
        updateAgentPill()
    }

    private fun showPairDialog(agentId: String, name: String, fingerprint: String) {
        if (isFinishing || isDestroyed) return
        if (!pairDialogsShowing.add(agentId)) return
        var decided = false
        fun decide(approve: Boolean, always: Boolean) {
            if (decided) return
            decided = true
            RemoteControl.decidePair(agentId, approve, always)
        }
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Kendali Browser")
            .setMessage("$name mau kendalikan browser?\n\nSidik jari agent: $fingerprint\n\nNama bisa dipalsukan agent lain. Cocokkan sidik jari ini dengan yang ditampilkan agent yang memang kamu minta, sebelum mengizinkan.")
            .setNegativeButton("Tolak") { _, _ -> decide(false, false) }
            .setNeutralButton("Izinkan sekali") { _, _ -> decide(true, false) }
            .setPositiveButton("Selalu izinkan") { _, _ -> decide(true, true) }
            .setOnCancelListener { decide(false, false) }
            .setOnDismissListener { pairDialogsShowing.remove(agentId) }
            .show()
    }

    /**
     * Approval checkout/pembayaran: agent tidak boleh mengeksekusi langsung.
     * Satu persetujuan = satu aksi; tolak/tutup dialog = aksi batal.
     */
    private fun showPaymentApprovalDialog(
        name: String, accountId: Int, label: String, url: String,
        respond: (Boolean) -> Unit
    ) {
        if (isFinishing || isDestroyed) { respond(false); return }
        var decided = false
        fun decide(approve: Boolean) {
            if (decided) return
            decided = true
            respond(approve)
        }
        val where = if (url.isNotBlank()) "\n\nHalaman: $url" else ""
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Persetujuan pembayaran")
            .setMessage("$name (slot $accountId) minta izin:\n$label$where\n\n" +
                "Persetujuan ini hanya untuk aksi ini. Tanpa persetujuan, aksi dibatalkan.")
            .setNegativeButton("Tolak") { _, _ -> decide(false) }
            .setPositiveButton("Setujui") { _, _ -> decide(true) }
            .setOnCancelListener { decide(false) }
            .show()
    }

    /**
     * Penetapan slot pertama kali: agent approved yang belum punya slot
     * (pairing lama/agent baru tak dikenal) tidak bisa beroperasi sampai
     * user memilih slot kerjanya di sini. Batal = tetap belum ditetapkan.
     */
    private fun showSlotAssignDialog(name: String, respond: (Int?) -> Unit) {
        if (isFinishing || isDestroyed) { respond(null); return }
        var decided = false
        fun decide(slot: Int?) {
            if (decided) return
            decided = true
            respond(slot)
        }
        val accounts = Hub.accounts.toList()
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Penetapan slot agent")
            .setMessage(
                "$name belum punya slot kerja. Pilih slot yang boleh " +
                    "dioperasikan agent ini (slot lain tidak bisa ia baca/" +
                    "operasikan). Shopee hanya untuk agent berizin di slotnya."
            )
            .setItems(accounts.map { "Slot ${it.id} — ${it.name}" }.toTypedArray()) { _, which ->
                decide(accounts[which].id)
            }
            .setNegativeButton("Nanti saja") { _, _ -> decide(null) }
            .setOnCancelListener { decide(null) }
            .show()
    }

    /**
     * Izin Shopee pertama kali (mis. Bodhi slot 5): persetujuan di sini
     * mengikat izin ke agentId/kunci pairing agent ini, bukan namanya.
     */
    private fun showShopeeGrantDialog(
        name: String, accountId: Int, fingerprint: String, respond: (Boolean) -> Unit
    ) {
        if (isFinishing || isDestroyed) { respond(false); return }
        var decided = false
        fun decide(ok: Boolean) {
            if (decided) return
            decided = true
            respond(ok)
        }
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Izin Shopee agent")
            .setMessage(
                "$name (slot $accountId) minta izin mengoperasikan Shopee " +
                    "di slot kerjanya sendiri.\n\nSidik jari pairing: $fingerprint" +
                    "\n\nIzin ini terikat ke kunci pairing agent ini, bukan " +
                    "namanya, dan bisa dicabut di pengaturan Kendali. Agent/" +
                    "slot lain tetap diblokir Shopee."
            )
            .setNegativeButton("Tolak") { _, _ -> decide(false) }
            .setPositiveButton("Izinkan") { _, _ -> decide(true) }
            .setOnCancelListener { decide(false) }
            .show()
    }

    /** Ubah penetapan slot agent dari pengaturan Kendali. */
    private fun showAgentSlotPicker(agentId: String, name: String, onDone: () -> Unit) {
        val accounts = Hub.accounts.toList()
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Slot kerja $name")
            .setMessage(
                "Agent ini hanya boleh mengoperasikan slot pilihannya. " +
                    "Shopee hanya untuk agent berizin di slotnya."
            )
            .setItems(accounts.map { "Slot ${it.id} — ${it.name}" }.toTypedArray()) { _, which ->
                val slot = accounts[which].id
                if (RemoteControl.setAgentSlot(agentId, slot)) {
                    toast("$name sekarang slot $slot", false)
                }
                onDone()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Satu-satunya tempat pengaturan kendali: tekan lama switch. */
    private fun showRemoteSettings() {
        val pad = dp(16)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(4), pad, dp(4))
        }
        fun sectionTitle(text: String) = TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textMain)
            setPadding(0, dp(14), 0, dp(3))
        }
        // Aksi kecil tanpa latar tombol besar: dialog tetap ringkas,
        // nama agent tidak terdesak tombol.
        fun smallAction(text: String, color: Int, onClick: () -> Unit) =
            TextView(this).apply {
                this.text = text
                textSize = 12.5f
                setTextColor(color)
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(7), dp(8), dp(7))
                setOnClickListener { onClick() }
            }

        content.addView(sectionTitle("URL relay"))
        val urlInput = EditText(this).apply {
            setSingleLine(true)
            textSize = 13f
            hint = "https://relay.contoh.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(RemoteControl.relayUrl())
        }
        content.addView(urlInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content.addView(sectionTitle("Kode pairing (deviceId)"))
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val codeText = TextView(this).apply {
            val full = RemoteControl.deviceId()
            text = if (full.length > 10) full.take(4) + "\u2026" + full.takeLast(4) else full
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(textMain)
        }
        val copyBtn = smallAction("Salin", textMain) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("deviceId", RemoteControl.deviceId()))
            toast("Kode pairing disalin", false)
        }
        codeRow.addView(codeText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        codeRow.addView(copyBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        content.addView(codeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Sidik jari kunci device: agent mem-pin kunci ini saat pairing
        // dan menampilkannya; cocokkan bila agent melaporkan pin baru.
        content.addView(sectionTitle("Sidik jari device"))
        val deviceFp = RemoteControl.deviceFingerprint()
        content.addView(TextView(this).apply {
            text = if (deviceFp.isNotEmpty()) deviceFp
                else "(belum ada — nyalakan Kendali Browser sekali)"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextColor(textMain)
        })

        content.addView(sectionTitle("Kursor agent"))
        val cursorSwitch = Switch(this).apply {
            text = "Tampilkan kursor agent di browser kerja"
            textSize = 13f
            setTextColor(textMain)
            isChecked = prefs.getBoolean("agent_cursor", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("agent_cursor", checked).apply()
                if (!checked) hideAgentCursor()
            }
        }
        content.addView(cursorSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Status/teks langkah agen kecil sengaja tidak ditampilkan di
        // dialog ini (permintaan Jasa); agen kecil tetap jalan dan
        // statusnya tersedia untuk induk lewat relay.
        content.addView(sectionTitle("Agent yang diizinkan"))
        val agents = RemoteControl.approvedAgents()
        if (agents.isEmpty()) {
            content.addView(TextView(this).apply {
                text = "Belum ada agent."
                textSize = 12f
                setTextColor(textSub)
            })
        }
        var dialogRef: AlertDialog? = null
        // Kartu membulat + chip status + tombol kecil membulat,
        // warna mengikuti tema dialog (gelap/terang).
        fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(radiusDp).toFloat()
                setColor(fill)
                if (stroke != null) setStroke(dp(1), stroke)
            }
        val cardFill = if (dark) Color.parseColor("#262A32")
            else Color.parseColor("#F3F4F7")
        val cardStroke = if (dark) Color.parseColor("#343945")
            else Color.parseColor("#E2E5EA")
        val chipOnFill = if (dark) Color.parseColor("#123B2A")
            else Color.parseColor("#DCF5E7")
        val chipOnText = if (dark) Color.parseColor("#4ADE80")
            else Color.parseColor("#157347")
        val chipOffFill = if (dark) Color.parseColor("#31363F")
            else Color.parseColor("#E8EAEF")
        fun pillAction(text: String, color: Int, onClick: () -> Unit) =
            TextView(this).apply {
                this.text = text
                textSize = 12f
                setTextColor(color)
                isClickable = true
                isFocusable = true
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = rounded(
                    if (dark) Color.parseColor("#31363F")
                    else Color.parseColor("#FFFFFF"), 999, cardStroke)
                setOnClickListener { onClick() }
            }
        agents.forEach { agent ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(cardFill, 14, cardStroke)
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(TextView(this).apply {
                text = agent.name
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textMain)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(TextView(this).apply {
                text = if (agent.shopeeAllowed) "Shopee" else "Tanpa Shopee"
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (agent.shopeeAllowed) chipOnText else textSub)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(
                    if (agent.shopeeAllowed) chipOnFill else chipOffFill, 999)
            })
            card.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            card.addView(TextView(this).apply {
                val slotText = agent.assignedSlot?.let { "Slot $it" }
                    ?: "Slot belum ditetapkan"
                val alwaysText = if (agent.always) "selalu diizinkan"
                    else "sekali saja"
                text = "$slotText \u00b7 $alwaysText"
                textSize = 12f
                setTextColor(textSub)
                setPadding(0, dp(2), 0, dp(8))
            })
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun addAction(view: TextView) {
                actions.addView(view, LinearLayout.LayoutParams(
                    WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (actions.childCount > 0) leftMargin = dp(6)
                })
            }
            addAction(pillAction("Ubah slot", textMain) {
                RemoteControl.setRelayUrl(urlInput.text.toString())
                dialogRef?.dismiss()
                showAgentSlotPicker(agent.agentId, agent.name) {
                    showRemoteSettings()
                }
            })
            addAction(pillAction(
                if (agent.shopeeAllowed) "Cabut Shopee" else "Izinkan Shopee",
                textMain
            ) {
                RemoteControl.setRelayUrl(urlInput.text.toString())
                val now = !agent.shopeeAllowed
                if (RemoteControl.setAgentShopee(agent.agentId, now)) {
                    toast(
                        if (now) "${agent.name} boleh Shopee di slotnya"
                        else "Izin Shopee ${agent.name} dicabut", false)
                }
                dialogRef?.dismiss()
                showRemoteSettings()
            })
            addAction(pillAction("Cabut agent", textSub) {
                RemoteControl.setRelayUrl(urlInput.text.toString())
                RemoteControl.revokeAgent(agent.agentId)
                toast("Izin ${agent.name} dicabut", false)
                dialogRef?.dismiss()
                showRemoteSettings()
            })
            card.addView(actions,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            content.addView(card, LinearLayout.LayoutParams(
                MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }

        val scroll = ScrollView(this).apply { addView(content) }
        dialogRef = AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Kendali Browser")
            .setView(scroll)
            .setPositiveButton("Simpan") { _, _ ->
                if (!RemoteControl.isValidRelayUrl(urlInput.text.toString())) {
                    toast("URL relay tidak valid, tidak disimpan", true)
                    return@setPositiveButton
                }
                RemoteControl.setRelayUrl(urlInput.text.toString())
                if (remoteSwitch.isChecked && !RemoteControl.isEnabled()) {
                    remoteSwitchGuard = true
                    remoteSwitch.isChecked = false
                    remoteSwitchGuard = false
                }
                updateRemoteUi(RemoteControl.isConnected(), RemoteControl.activeAgent())
                toast("Pengaturan kendali disimpan", false)
            }
            .setNegativeButton("Tutup", null)
            .create()
        dialogRef?.show()
    }

    private fun askBackgroundConsent() {
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Jalankan di latar belakang?")
            .setMessage(
                "Muse Hub bisa tetap berjalan di belakang layar, bahkan setelah dibersihkan dari " +
                    "daftar aplikasi terbaru, supaya akun-akunmu tetap terhubung.\n\n" +
                    "Selama aktif akan ada notifikasi kecil. Kamu bisa menghentikannya kapan saja lewat " +
                    "Pengaturan HP (Info aplikasi, lalu Paksa berhenti atau batasi aktivitas latar belakang)."
            )
            .setPositiveButton("Izinkan") { _, _ -> enableBackground() }
            .setNegativeButton("Nanti saja", null)
            .show()
    }

    private fun enableBackground() {
        prefs.edit().putBoolean("bg", true).apply()
        bgEnabled = true
        startKeepAlive()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else {
            requestBatteryExemption()
        }
    }

    private fun isTrustedWebOrigin(origin: Uri?): Boolean {
        val host = origin?.host?.lowercase() ?: return false
        return origin.scheme == "https" && (host == "muse.ai" || host.endsWith(".muse.ai"))
    }

    private fun handleWebPermission(req: PermissionRequest) {
        if (isTrustedWebOrigin(req.origin)) {
            grantWebPermissionOrAskAndroid(req)
            return
        }
        // Origin lain: jangan grant diam-diam walau izin Android sudah ada.
        val host = req.origin?.host ?: "situs tidak dikenal"
        val what = mutableListOf<String>()
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in req.resources) what.add("kamera")
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources) what.add("mikrofon")
        if (what.isEmpty()) {
            req.deny()
            return
        }
        var decided = false
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Izin ${what.joinToString(" & ")}")
            .setMessage("$host meminta akses ${what.joinToString(" dan ")}. Izinkan sekali?")
            .setPositiveButton("Izinkan sekali") { _, _ ->
                if (!decided) { decided = true; grantWebPermissionOrAskAndroid(req) }
            }
            .setNegativeButton("Tolak") { _, _ ->
                if (!decided) { decided = true; req.deny() }
            }
            .setOnCancelListener { if (!decided) { decided = true; req.deny() } }
            .show()
    }

    private fun grantWebPermissionOrAskAndroid(req: PermissionRequest) {
        val needed = mutableListOf<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in req.resources &&
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (needed.isEmpty()) {
            req.grant(req.resources)
        } else {
            pendingWebPermission?.deny()
            pendingWebPermission = req
            requestPermissions(needed.toTypedArray(), MEDIA_PERM_REQ)
        }
    }

    private fun handleGeolocation(origin: String, callback: GeolocationPermissions.Callback) {
        val uri = try { Uri.parse(origin) } catch (e: Exception) { null }
        if (isTrustedWebOrigin(uri)) {
            grantGeolocationOrAskAndroid(origin, callback)
            return
        }
        val host = uri?.host ?: "situs tidak dikenal"
        var decided = false
        AlertDialog.Builder(this, dialogThemeRes())
            .setTitle("Izin lokasi")
            .setMessage("$host meminta lokasi kamu. Izinkan sekali?")
            .setPositiveButton("Izinkan sekali") { _, _ ->
                if (!decided) { decided = true; grantGeolocationOrAskAndroid(origin, callback) }
            }
            .setNegativeButton("Tolak") { _, _ ->
                if (!decided) { decided = true; callback.invoke(origin, false, false) }
            }
            .setOnCancelListener {
                if (!decided) { decided = true; callback.invoke(origin, false, false) }
            }
            .show()
    }

    private fun grantGeolocationOrAskAndroid(origin: String, callback: GeolocationPermissions.Callback) {
        val granted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            callback.invoke(origin, true, false)
        } else {
            pendingGeolocation?.second?.invoke(pendingGeolocation!!.first, false, false)
            pendingGeolocation = origin to callback
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                LOCATION_PERM_REQ
            )
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MEDIA_PERM_REQ) {
            val req = pendingWebPermission ?: return
            pendingWebPermission = null
            val allowed = mutableListOf<String>()
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in req.resources &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                allowed.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
            }
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in req.resources &&
                checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            ) {
                allowed.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
            }
            if (allowed.isNotEmpty()) req.grant(allowed.toTypedArray()) else req.deny()
            return
        }
        if (requestCode == LOCATION_PERM_REQ) {
            val pending = pendingGeolocation
            pendingGeolocation = null
            if (pending != null) {
                val granted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                pending.second.invoke(pending.first, granted, false)
            }
            return
        }
        if (requestCode == 1) requestBatteryExemption()
        if (requestCode == 2 && !bgEnabled) askBackgroundConsent()
    }

    private fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }
        } catch (e: Exception) { }
    }

    private fun startKeepAlive() {
        if (Build.VERSION.SDK_INT >= 28) {
            val am = getSystemService(ActivityManager::class.java)
            if (am != null && am.isBackgroundRestricted) return
        }
        try { startForegroundService(Intent(this, KeepAliveService::class.java)) } catch (e: Exception) { }
    }

    private fun toast(s: String, long: Boolean) {
        // Dedupe: toast yang sama tidak diulang dalam 20 detik, dan toast
        // baru menggantikan yang lama (tidak antre) supaya tap beruntun
        // tidak dibanjiri notifikasi. Peringatan penting tetap tampil
        // pertama kali; teksnya sendiri sudah dipersingkat di pemanggil.
        val now = System.currentTimeMillis()
        if (s == lastToastText && now - lastToastAtMs < 20_000L) return
        lastToastText = s
        lastToastAtMs = now
        activeToast?.cancel()
        activeToast = Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT)
        activeToast?.show()
    }

    private fun handleIntent(i: Intent?) {
        val id = i?.getIntExtra("open_account_id", -1)?.takeIf { it != -1 }
            ?: i?.getIntExtra("account_id", -1) ?: -1
        if (id != -1 && Hub.accounts.any { it.id == id }) open(id)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        AppUpdater.checkInBackground(this)
    }

    override fun onPause() {
        if (!bgEnabled) {
            Hub.ids().forEach {
                Hub.chatView(it)?.onPause()
                Hub.workView(it)?.onPause()
                Hub.brainView(it)?.onPause()
            }
        }
        resumedFlag = false
        Hub.visibleAccountId = -1
        Hub.workBrowserVisibleAccountId = -1
        RemoteControl.setForeground(false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumedFlag = true
        Hub.visibleAccountId = currentId
        Hub.workBrowserVisibleAccountId = viewingWorkId
        Hub.clearUnread(currentId)
        if (currentId != -1) NotificationHelper.cancelForAccount(this, currentId)
        Hub.ids().forEach {
            Hub.chatView(it)?.onResume()
            Hub.workView(it)?.onResume()
            Hub.brainView(it)?.onResume()
        }
        Hub.markAllAwake()
        AppUpdater.onHostResumed(this)
        // Tampilkan popup pairing yang masuk saat activity tidak di depan.
        RemoteControl.setForeground(true)
        updateRemoteUi(RemoteControl.isConnected(), RemoteControl.activeAgent())
        updateAgentPill()
        updateBackToChatButton()
        updateBrowserButton()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            Hub.trimMemoryNow()
        }
    }

    override fun onDestroy() {
        AppUpdater.detachActivity(this)
        Hub.onProgress = null
        Hub.onUnread = null
        Hub.onFileChooser = null
        Hub.onPermissionRequest = null
        Hub.onGeolocationRequest = null
        Hub.onUrlChanged = null
        Hub.onUserPageInteraction = null
        Hub.onWorkPopupBackToChat = null
        RemoteControl.setForeground(false)
        RemoteControl.onStateChanged = null
        RemoteControl.onPairRequest = null
        RemoteControl.onPaymentApprovalRequest = null
        RemoteControl.onSlotAssignRequest = null
        RemoteControl.onShopeeGrantRequest = null
        RemoteControl.onActivityChanged = null
        RemoteControl.currentAccountProvider = null
        pillHandler.removeCallbacks(pillTicker)
        offCleanupHandler.removeCallbacks(offCleanupRetry)
        pendingGeolocation?.second?.invoke(pendingGeolocation!!.first, false, false)
        pendingGeolocation = null
        pendingWebPermission?.deny()
        pendingWebPermission = null
        Hub.visibleAccountId = -1
        Hub.detachAll(this)
        if (!bgEnabled && isFinishing) Hub.destroyAll()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (Hub.exitFullscreenIfActive()) return
        if (viewingWorkId != -1) {
            // Back dari browser kerja = pulang ke chat, halaman agent tetap hidup.
            val workId = viewingWorkId
            hideWorkBrowser()
            RemoteControl.onUserReturnedToChat(workId)
            updateAgentPill()
            return
        }
        val cw = Hub.chatView(currentId)
        if (cw != null && cw.canGoBack()) cw.goBack() else moveTaskToBack(true)
    }
}