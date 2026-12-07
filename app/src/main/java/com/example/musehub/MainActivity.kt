package com.example.musehub

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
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
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature

class MainActivity : Activity() {
    private class Slot(val root: LinearLayout, val avatar: TextView, val label: TextView, val dot: View)

    private val slots = mutableMapOf<Int, Slot>()
    private val revealed = mutableSetOf<Int>()
    private var currentId = -1
    private var allActive = false
    private var bgEnabled = false
    private var resumedFlag = false

    private lateinit var container: FrameLayout
    private lateinit var strip: LinearLayout
    private lateinit var stripScroll: HorizontalScrollView
    private lateinit var allSwitch: Switch
    private lateinit var progress: ProgressBar

    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }
    private val multi: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        styleSystemBars()
        Hub.load(this)
        if (Hub.accounts.isEmpty()) Hub.createAccount(this, "Akun 1")
        allActive = prefs.getBoolean("all", false)
        bgEnabled = prefs.getBoolean("bg", false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            fitsSystemWindows = true
        }

        // ----- header: ikon akun kecil + switch kecil -----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(2), dp(4))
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
        switchHolder.addView(allSwitch, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        header.addView(stripScroll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(switchHolder, LinearLayout.LayoutParams(dp(56), dp(36)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
            progressTintList = ColorStateList.valueOf(accent)
        }
        container = FrameLayout(this).apply { setBackgroundColor(bg) }

        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(2)))
        root.addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        allSwitch.setOnCheckedChangeListener { _, checked -> setAllActive(checked) }
        Hub.onProgress = { id, p -> onProgress(id, p) }
        Hub.onUnread = { runOnUiThread { updateBadges() } }

        if (!multi) {
            toast("WebView HP ini belum mendukung multi-akun. Update Android System WebView di Play Store.", true)
        }
        buildStrip()
        val last = prefs.getInt("last", Hub.accounts.first().id)
        open(Hub.accounts.firstOrNull { it.id == last }?.id ?: Hub.accounts.first().id)

        if (bgEnabled) startKeepAlive()
        // Android 13+: tanpa izin ini tidak ada notifikasi sama sekali, termasuk kalau
        // pengguna memilih "Nanti saja" pada mode latar belakang.
        if (needsNotificationPermission()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        } else if (!bgEnabled) {
            window.decorView.post { askBackgroundConsent() }
        }
        handleIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun styleSystemBars() {
        window.statusBarColor = bg
        window.navigationBarColor = surface
        if (!dark) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    // ---------- ikon akun di atas ----------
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

    // Titik merah di ikon akun yang punya notifikasi belum dilihat.
    private fun updateBadges() {
        Hub.accounts.forEach { acc ->
            val s = slots[acc.id] ?: return@forEach
            s.dot.visibility = if (Hub.hasUnread(acc.id) && acc.id != currentId) View.VISIBLE else View.GONE
        }
    }

    // ---------- dialog akun ----------
    private fun askNewAccount() {
        if (!multi && Hub.accounts.isNotEmpty()) {
            toast("Tidak bisa tambah akun: update Android System WebView dulu.", true)
            return
        }
        val input = EditText(this).apply {
            setText("Akun ${Hub.accounts.size + 1}")
            inputType = InputType.TYPE_CLASS_TEXT
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Tambah akun")
            .setMessage("Beri nama akun ini")
            .setView(input)
            .setPositiveButton("Tambah") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Akun ${Hub.accounts.size + 1}" }
                val acc = Hub.createAccount(this, name)
                buildStrip(acc.id)
                open(acc.id)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showMenu(acc: Acc) {
        val capture = Hub.captureEnabled(this)
        AlertDialog.Builder(this)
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
                        Hub.view(acc.id)?.reload()
                    }
                    1 -> rename(acc)
                    2 -> AlertDialog.Builder(this)
                        .setTitle("Info notifikasi: ${acc.name}")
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
        val input = EditText(this).apply { setText(acc.name); selectAll() }
        AlertDialog.Builder(this)
            .setTitle("Ganti nama")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    Hub.save(this)
                    buildStrip()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmDelete(acc: Acc) {
        AlertDialog.Builder(this)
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

    // ---------- buka akun, dengan transisi halus ----------
    private fun open(id: Int) {
        prefs.edit().putInt("last", id).apply()
        currentId = id
        if (resumedFlag) Hub.visibleAccountId = id
        Hub.clearUnread(id)
        NotificationHelper.cancelForAccount(this, id)
        if (allActive) Hub.accounts.forEach { attachView(it.id) } else attachView(id)
        val target = Hub.view(id) ?: return
        container.bringChildToFront(target)
        progress.visibility = View.INVISIBLE
        if (id in revealed) fadeInCurrent()
        updateSelection(true)
        updateBadges()
    }

    @Suppress("DEPRECATION")
    private fun attachView(id: Int) {
        val w = Hub.ensure(this, id)
        val fresh = w.parent !== container
        Hub.attach(this, id, container)
        if (w.progress >= 70) revealed.add(id)
        if (fresh) {
            w.alpha = 0f
            if (id !in revealed) w.postDelayed({ reveal(id) }, 3000L)
        }
    }

    private fun reveal(id: Int) {
        if (!revealed.add(id)) return
        if (id == currentId) fadeInCurrent()
    }

    private fun fadeInCurrent() {
        val t = Hub.view(currentId) ?: return
        t.animate().cancel()
        t.animate().alpha(1f).setDuration(180).withEndAction {
            if (!allActive) cleanupOthers()
        }.start()
        if (allActive) {
            Hub.ids().filter { it != currentId }.forEach { other ->
                Hub.view(other)?.animate()?.alpha(0f)?.setDuration(180)?.start()
            }
        }
    }

    // Mode hemat: setelah akun baru tampil, halaman akun lain dilepas dari memori.
    private fun cleanupOthers() {
        Hub.ids().filter { it != currentId }.forEach {
            revealed.remove(it)
            Hub.destroy(it)
        }
    }

    private fun onProgress(id: Int, p: Int) {
        if (p >= 70) reveal(id)
        if (id == currentId) {
            progress.progress = p
            progress.visibility = if (p in 1..99) View.VISIBLE else View.INVISIBLE
        }
    }

    // ---------- switch "semua akun aktif" ----------
    private fun setAllActive(on: Boolean) {
        allActive = on
        prefs.edit().putBoolean("all", on).apply()
        if (on) {
            val heavy = Hub.accounts.size >= 4
            toast(
                if (heavy) "Semua akun aktif. Butuh RAM besar, matikan kalau HP terasa berat." else "Semua akun aktif",
                heavy
            )
        } else {
            toast("Hanya akun terpilih yang aktif", false)
        }
        open(currentId)
    }

    // ---------- latar belakang (dengan persetujuan pengguna) ----------
    private fun askBackgroundConsent() {
        AlertDialog.Builder(this)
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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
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
        // Hormati pengaturan HP: kalau pengguna membatasi latar belakang untuk app ini, jangan dipaksa.
        if (Build.VERSION.SDK_INT >= 28) {
            val am = getSystemService(ActivityManager::class.java)
            if (am != null && am.isBackgroundRestricted) return
        }
        try { startForegroundService(Intent(this, KeepAliveService::class.java)) } catch (e: Exception) { }
    }

    private fun toast(s: String, long: Boolean) {
        Toast.makeText(this, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    // Ketuk notifikasi: langsung buka akun yang sesuai.
    private fun handleIntent(i: Intent?) {
        val id = i?.getIntExtra("open_account_id", -1)?.takeIf { it != -1 }
            ?: i?.getIntExtra("account_id", -1) ?: -1
        if (id != -1 && Hub.accounts.any { it.id == id }) open(id)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------- siklus hidup ----------
    override fun onPause() {
        // Tanpa mode latar belakang: jeda halaman saat app disembunyikan (hemat baterai).
        if (!bgEnabled) Hub.ids().forEach { Hub.view(it)?.onPause() }
        resumedFlag = false
        Hub.visibleAccountId = -1
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumedFlag = true
        Hub.visibleAccountId = currentId
        Hub.clearUnread(currentId)
        if (currentId != -1) NotificationHelper.cancelForAccount(this, currentId)
        Hub.ids().forEach { Hub.view(it)?.onResume() }
    }

    override fun onDestroy() {
        Hub.onProgress = null
        Hub.onUnread = null
        Hub.visibleAccountId = -1
        // Halaman dilepas dari layar tapi tetap hidup di Hub (dan dijaga service kalau diizinkan).
        Hub.detachAll(this)
        if (!bgEnabled && isFinishing) Hub.destroyAll()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = Hub.view(currentId)
        // Back: mundur di halaman; kalau sudah mentok, app ke background (tidak ditutup).
        if (w != null && w.canGoBack()) w.goBack() else moveTaskToBack(true)
    }
}
