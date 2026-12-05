package com.example.musehub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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

private const val CHANNEL_ID = "account_alerts"

// Dipasang di halaman Muse sebelum halaman dimuat. Menangkap notifikasi yang dibuat
// halaman (Notification API) dan angka "(3)" di judul halaman, lalu mengirimnya ke aplikasi.
private val BRIDGE_JS = """
(function(){
  if (window.__museHub) return;
  window.__museHub = true;
  function send(o){ try { MuseBridge.postMessage(JSON.stringify(o)); } catch(e){} }
  function N(title, opts){
    opts = opts || {};
    this.title = title; this.body = opts.body || ''; this.tag = opts.tag || '';
    send({t:'n', title:String(title||''), body:String(opts.body||''), tag:String(opts.tag||'')});
  }
  N.permission = 'granted';
  N.requestPermission = function(cb){ if (typeof cb === 'function') cb('granted'); return Promise.resolve('granted'); };
  N.prototype.close = function(){};
  N.prototype.addEventListener = function(){};
  N.prototype.removeEventListener = function(){};
  try { Object.defineProperty(window, 'Notification', {value: N, configurable: true, writable: true}); } catch(e) { window.Notification = N; }
  try {
    if (window.ServiceWorkerRegistration) {
      ServiceWorkerRegistration.prototype.showNotification = function(title, opts){
        opts = opts || {};
        send({t:'n', title:String(title||''), body:String(opts.body||''), tag:String(opts.tag||'')});
        return Promise.resolve();
      };
    }
  } catch(e) {}
  var vis = false;
  try {
    Object.defineProperty(document, 'hidden', {configurable: true, get: function(){ return !vis; }});
    Object.defineProperty(document, 'visibilityState', {configurable: true, get: function(){ return vis ? 'visible' : 'hidden'; }});
    document.hasFocus = function(){ return vis; };
  } catch(e) {}
  window.__mhSetVisible = function(v){
    v = !!v;
    if (vis === v) return;
    vis = v;
    try {
      document.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event(v ? 'focus' : 'blur'));
    } catch(e) {}
  };
  var last = null;
  function chk(){
    var t = document.title || '';
    if (t !== last) {
      last = t;
      var m = /^\((\d+)\)/.exec(t);
      send({t:'title', title:t, n: m ? parseInt(m[1], 10) : 0});
    }
  }
  setInterval(chk, 1500);
})();
""".trimIndent()

class Acc(val id: Int, var name: String)

// Pemegang semua akun dan halaman web. Hidup selama proses aplikasi hidup,
// jadi halaman tetap jalan walau layar aplikasi (Activity) ditutup.
object Hub {
    val accounts = mutableListOf<Acc>()
    var onProgress: ((Int, Int) -> Unit)? = null
    var onUnread: (() -> Unit)? = null
    var visibleAccountId: Int = -1
        set(value) {
            if (field != value) {
                field = value
                applyVisibility()
            }
        }

    private val views = mutableMapOf<Int, WebView>()
    private val wrappers = mutableMapOf<Int, MutableContextWrapper>()
    private var loaded = false

    private val unread = mutableMapOf<Int, Int>()
    private val titleCount = mutableMapOf<Int, Int>()
    private val titleSeen = mutableSetOf<Int>()
    private val apiCount = mutableMapOf<Int, Int>()
    private val titleEvents = mutableMapOf<Int, Int>()
    private val lastTitle = mutableMapOf<Int, String>()
    private val lastKey = mutableMapOf<Int, Pair<String, Long>>()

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
        unread.remove(acc.id)
        save(ctx)
    }

    // ---------- notifikasi dari halaman ----------
    fun captureEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("capture", true)

    fun setCapture(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("capture", on).apply()
    }

    fun hasUnread(id: Int): Boolean = (unread[id] ?: 0) > 0

    fun clearUnread(id: Int) {
        if ((unread[id] ?: 0) != 0) {
            unread[id] = 0
            onUnread?.invoke()
        }
    }

    fun info(ctx: Context, id: Int): String {
        val on = captureEnabled(ctx)
        val supported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val state = if (!on) "nonaktif" else if (supported) "aktif" else "tidak didukung WebView HP ini"
        return "Penangkap notifikasi: $state" +
            "\nNotifikasi dari halaman: ${apiCount[id] ?: 0} kali" +
            "\nPerubahan angka di judul: ${titleEvents[id] ?: 0} kali" +
            "\nJudul halaman terakhir: ${lastTitle[id] ?: "-"}"
    }

    private fun handleMessage(app: Context, id: Int, data: String?) {
        if (data == null) return
        try {
            val o = JSONObject(data)
            when (o.optString("t")) {
                "n" -> {
                    apiCount[id] = (apiCount[id] ?: 0) + 1
                    alert(app, id, o.optString("title"), o.optString("body"), o.optString("tag"), 1)
                }
                "title" -> {
                    lastTitle[id] = o.optString("title")
                    val n = o.optInt("n", 0)
                    val prev = titleCount[id] ?: 0
                    val first = titleSeen.add(id)
                    titleCount[id] = n
                    if (n > 0) titleEvents[id] = (titleEvents[id] ?: 0) + 1
                    // Cadangan: kalau halaman tidak membuat notifikasi sendiri,
                    // kenaikan angka di judul dianggap ada yang baru.
                    if (!first && n > prev && (apiCount[id] ?: 0) == 0) {
                        alert(app, id, "", "Ada ${n - prev} hal baru yang perlu dilihat", "title", n - prev)
                    }
                }
            }
        } catch (e: Exception) { }
    }

    private fun alert(app: Context, id: Int, title: String, body: String, tag: String, add: Int) {
        if (id == visibleAccountId) return
        val key = "$title|$body|$tag"
        val now = System.currentTimeMillis()
        val last = lastKey[id]
        if (last != null && last.first == key && now - last.second < 4000) return
        lastKey[id] = Pair(key, now)
        unread[id] = (unread[id] ?: 0) + add
        onUnread?.invoke()
        showNotification(app, id, title, body, tag)
    }

    private fun showNotification(app: Context, id: Int, title: String, body: String, tag: String) {
        try {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Notifikasi akun", NotificationManager.IMPORTANCE_HIGH)
            )
            val name = accounts.firstOrNull { it.id == id }?.name ?: "Akun"
            val intent = Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("account_id", id)
            val pi = PendingIntent.getActivity(
                app, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(app, CHANNEL_ID)
                .setContentTitle(if (title.isBlank()) name else "[$name] $title")
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            val nid = 1000 + id * 2000 + ((title + body + tag).hashCode() and 0x3FF)
            nm.notify(nid, n)
        } catch (e: Exception) { }
    }

    // Halaman yang tidak sedang dilihat dilaporkan sebagai tab di latar belakang,
    // supaya situs mau membuat notifikasi untuknya.
    private fun pushVisibility(w: WebView, id: Int) {
        try {
            w.evaluateJavascript("window.__mhSetVisible && window.__mhSetVisible(${id == visibleAccountId})", null)
        } catch (e: Exception) { }
    }

    private fun applyVisibility() {
        views.forEach { (id, w) -> pushVisibility(w, id) }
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

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) pushVisibility(view, id)
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgress?.invoke(id, newProgress)
            }
        }
        // Jembatan notifikasi: hanya untuk halaman muse.ai, bukan halaman login Google dll.
        if (captureEnabled(app) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            try {
                val origins = setOf("https://muse.ai", "https://*.muse.ai")
                WebViewCompat.addWebMessageListener(w, "MuseBridge", origins) { _, message, _, _, _ ->
                    handleMessage(app, id, message.data)
                }
                WebViewCompat.addDocumentStartJavaScript(w, BRIDGE_JS, origins)
            } catch (e: Exception) { }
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
        titleSeen.remove(id)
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
