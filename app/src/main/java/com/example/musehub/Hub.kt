package com.example.musehub

import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject

// ====== ISI DI SINI ======
const val MUSE_URL = "https://muse.ai"
// =========================

// Link ke host lain yang diketuk pengguna dibuka di browser HP, bukan di dalam app.
private val INTERNAL_HOSTS = listOf("muse.ai", "google.com", "gstatic.com", "googleusercontent.com", "firebaseapp.com")

class Acc(val id: Int, var name: String)

// Pemegang semua akun dan halaman web. Hidup selama proses aplikasi hidup,
// jadi halaman tetap jalan walau layar aplikasi (Activity) ditutup.
object Hub {
    val accounts = mutableListOf<Acc>()
    var onProgress: ((Int, Int) -> Unit)? = null

    private val views = mutableMapOf<Int, WebView>()
    private val wrappers = mutableMapOf<Int, MutableContextWrapper>()
    private var loaded = false

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("hub", Context.MODE_PRIVATE)

    // ---------- daftar akun ----------
    fun load(ctx: Context) {
        if (loaded) return
        accounts.clear()
        val arr = JSONArray(prefs(ctx).getString("accounts", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            accounts.add(Acc(o.getInt("id"), o.getString("name")))
        }
        loaded = true
    }

    fun save(ctx: Context) {
        val arr = JSONArray()
        accounts.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        prefs(ctx).edit().putString("accounts", arr.toString()).apply()
    }

    fun createAccount(ctx: Context, name: String): Acc {
        val p = prefs(ctx)
        val id = p.getInt("next", 1)
        p.edit().putInt("next", id + 1).apply()
        val acc = Acc(id, name)
        accounts.add(acc)
        save(ctx)
        return acc
    }

    fun removeAccount(ctx: Context, acc: Acc) {
        destroy(acc.id)
        accounts.remove(acc)
        save(ctx)
    }

    // ---------- halaman web ----------
    fun view(id: Int): WebView? = views[id]

    fun ids(): List<Int> = views.keys.toList()

    fun ensure(ctx: Context, id: Int): WebView {
        views[id]?.let { return it }
        val app = ctx.applicationContext
        val wrapper = MutableContextWrapper(app)
        val w = WebView(wrapper)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(w, "akun$id")
        }
        w.setBackgroundColor(Color.TRANSPARENT)
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = false
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.setSupportZoom(false)
        w.settings.builtInZoomControls = false
        w.settings.displayZoomControls = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return false
                val uri = req.url
                val scheme = uri.scheme ?: return false
                if (scheme == "mailto" || scheme == "tel" || scheme == "sms" ||
                    scheme == "intent" || scheme == "market"
                ) {
                    openExternal(app, uri)
                    return true
                }
                if (scheme != "http" && scheme != "https") return false
                val host = uri.host ?: return false
                val internal = INTERNAL_HOSTS.any { host == it || host.endsWith(".$it") }
                if (!internal && req.hasGesture() && !req.isRedirect) {
                    openExternal(app, uri)
                    return true
                }
                return false
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgress?.invoke(id, newProgress)
            }
        }
        wrappers[id] = wrapper
        views[id] = w
        w.loadUrl(MUSE_URL)
        return w
    }

    fun attach(activity: Context, id: Int, parent: ViewGroup) {
        val w = views[id] ?: return
        wrappers[id]?.setBaseContext(activity)
        if (w.parent !== parent) {
            (w.parent as? ViewGroup)?.removeView(w)
            parent.addView(
                w,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
    }

    fun detachAll(app: Context) {
        views.forEach { (id, w) ->
            (w.parent as? ViewGroup)?.removeView(w)
            wrappers[id]?.setBaseContext(app.applicationContext)
        }
    }

    fun destroy(id: Int) {
        wrappers.remove(id)
        views.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }

    fun destroyAll() {
        ids().forEach { destroy(it) }
    }

    private fun openExternal(app: Context, uri: Uri) {
        try {
            app.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    }
}
