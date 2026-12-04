package com.example.musehub

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject

// ====== ISI DI SINI ======
const val MUSE_URL = "https://muse.ai"
// =========================

class MainActivity : Activity() {
    private class Acc(val id: Int, var name: String)

    private lateinit var container: FrameLayout
    private lateinit var bar: LinearLayout
    private var web: WebView? = null
    private var currentId = -1
    private val accounts = mutableListOf<Acc>()
    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }
    private val multi get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bar = LinearLayout(this)
        val scroll = HorizontalScrollView(this).apply { addView(bar) }
        container = FrameLayout(this)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        if (!multi) {
            toast("WebView HP ini belum mendukung multi-akun. Update Android System WebView di Play Store.")
        }
        load()
        if (accounts.isEmpty()) createAccount("Akun 1")
        val last = prefs.getInt("last", accounts.first().id)
        open(accounts.firstOrNull { it.id == last }?.id ?: accounts.first().id)
    }

    // ---------- penyimpanan daftar akun ----------
    private fun load() {
        accounts.clear()
        val arr = JSONArray(prefs.getString("accounts", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            accounts.add(Acc(o.getInt("id"), o.getString("name")))
        }
    }

    private fun save() {
        val arr = JSONArray()
        accounts.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        prefs.edit().putString("accounts", arr.toString()).apply()
    }

    private fun createAccount(name: String): Acc {
        val id = prefs.getInt("next", 1)
        prefs.edit().putInt("next", id + 1).apply()
        val acc = Acc(id, name)
        accounts.add(acc)
        save()
        return acc
    }

    // ---------- tampilan tab ----------
    private fun render() {
        bar.removeAllViews()
        accounts.forEach { acc ->
            val b = Button(this).apply {
                text = acc.name
                isAllCaps = false
                setBackgroundColor(if (acc.id == currentId) Color.LTGRAY else Color.TRANSPARENT)
                setOnClickListener { open(acc.id) }
                setOnLongClickListener { showMenu(acc); true }
            }
            bar.addView(b)
        }
        val plus = Button(this).apply {
            text = "+"
            textSize = 20f
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { askNewAccount() }
        }
        bar.addView(plus)
    }

    private fun askNewAccount() {
        if (!multi && accounts.isNotEmpty()) {
            toast("Tidak bisa tambah akun: update Android System WebView dulu.")
            return
        }
        val input = EditText(this).apply {
            setText("Akun ${accounts.size + 1}")
            inputType = InputType.TYPE_CLASS_TEXT
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Tambah akun")
            .setMessage("Beri nama akun ini")
            .setView(input)
            .setPositiveButton("Tambah") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Akun ${accounts.size + 1}" }
                val acc = createAccount(name)
                open(acc.id)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showMenu(acc: Acc) {
        AlertDialog.Builder(this)
            .setTitle(acc.name)
            .setItems(arrayOf("Ganti nama", "Hapus akun")) { _, which ->
                if (which == 0) rename(acc) else confirmDelete(acc)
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
                if (n.isNotEmpty()) { acc.name = n; save(); render() }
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
        web?.let { container.removeView(it); it.destroy() }
        web = null
        currentId = -1
        if (multi) {
            try { ProfileStore.getInstance().deleteProfile("akun${acc.id}") } catch (e: Exception) { }
        }
        accounts.remove(acc)
        if (accounts.isEmpty()) createAccount("Akun 1") else save()
        open(accounts.first().id)
    }

    // ---------- buka akun ----------
    private fun open(id: Int) {
        if (id == currentId && web != null) return
        prefs.edit().putInt("last", id).apply()
        // Hanya 1 WebView hidup sekaligus (hemat RAM). Sesi tiap akun tetap
        // tersimpan di disk per profil, jadi tidak perlu login ulang.
        web?.let { container.removeView(it); it.destroy() }
        val w = WebView(this)
        if (multi) WebViewCompat.setProfile(w, "akun$id")
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.webViewClient = WebViewClient()
        container.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        w.loadUrl(MUSE_URL)
        web = w
        currentId = id
        render()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else super.onBackPressed()
    }
}
