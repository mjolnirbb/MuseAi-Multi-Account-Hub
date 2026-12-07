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
    if (!title && !opts.body) return;   // notifikasi kosong: bukan sesuatu yang perlu dibaca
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
        if (!title && !opts.body) return Promise.resolve();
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

// Pembaca isi halaman: pesan terakhir dari AI dan permintaan Allow/Deny. Dikirim lewat
// MuseBridge yang sama (hanya origin muse.ai). Toast kecil dan langkah perantara diabaikan.
private val DOM_JS = """
        (function () {
          if (window.__museNotifInstalled) return;
          window.__museNotifInstalled = true;

          var MESSAGE_STABLE_MS = 5000;   // tunggu teks balasan berhenti berubah (streaming)
          var APPROVAL_STABLE_MS = 700;
          var TOAST_STABLE_MS = 800;      // toast cepat hilang, jangan ditunggu lama
          var QUIET_INITIAL_MS = 6000;    // pesan lama saat halaman baru dibuka: tandai, jangan notifikasi
          var QUIET_NAV_MS = 3000;

          var MESSAGE_SELECTORS = [
            '[data-message-item="true"][data-message-role="assistant"]',
            '[data-message-item="true"][data-message-side="agent"]'
          ];
          // Toast/banner generik DIMATIKAN: pop-up kecil ("Copied", "Saved", error) bukan
          // pesan penting dan menjadi sumber notifikasi berlebihan.
          var TOAST_SELECTORS = [];
          var CONTAINER_SELECTOR = '[role="dialog"],[aria-modal="true"],[role="alertdialog"],[data-message-item]';
          var BUTTON_SELECTOR = 'button,[role="button"],a,[tabindex],[class*="btn"],[class*="button"]';
          var ALLOW_RE = /^(always\s+|allow\s+)?(allow|approve|izinkan|setujui|setuju)\b/i;
          var DENY_RE = /^(deny|reject|decline|tolak)\b/i;

          var seen = new WeakSet();            // elemen pesan yang sudah dibaseline / sudah dikirim
          var handledApproval = new WeakMap(); // elemen approval -> teks yang sudah dikirim
          var pending = new Map();             // elemen -> {kind,title,text,at,stable}
          var sent = new Set();
          var quietUntil = Date.now() + QUIET_INITIAL_MS;
          var lastHref = location.href;

          function log(m) {}
          function clean(t) { return (t || '').replace(/\s+/g, ' ').trim(); }
          // textContent menempelkan teks antar elemen tanpa spasi ("onceDeny"); gabungkan per node.
          function joinedText(root) {
            var out = [];
            try {
              var tw = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null);
              var n;
              while ((n = tw.nextNode())) {
                var v = n.nodeValue;
                if (v && v.trim()) out.push(v.trim());
              }
            } catch (e) { return clean(root.textContent); }
            return clean(out.join(' '));
          }
          function messageText(el) {
            return clean(joinedText(el).replace(/^assistant message:\s*/i, ''));
          }

          function track(el, kind, title, text, stableMs) {
            var p = pending.get(el);
            // Elemen yang sudah dikenali sebagai approval tidak boleh diturunkan jadi pesan biasa.
            if (p && p.kind === 'approval' && kind !== 'approval') return;
            if (!p) {
              pending.set(el, { kind: kind, title: title, text: text, at: Date.now(), stable: stableMs });
              return;
            }
            if (kind === 'approval') { p.kind = 'approval'; p.title = title; p.stable = stableMs; }
            if (p.text !== text) { p.text = text; p.at = Date.now(); }
          }

          // Sedang menghasilkan jawaban? (tombol Stop terlihat). Tebakan: sesuaikan dengan DOM situs.
          function isGenerating() {
            try {
              return !!document.querySelector(
                'button[aria-label*="stop" i],button[aria-label*="berhenti" i],[data-testid*="stop" i]');
            } catch (e) { return false; }
          }

          // Hanya pesan TERAKHIR yang boleh jadi notifikasi. Pesan perantara (langkah-langkah
          // agent) langsung ditandai sudah dilihat, jadi tidak membunyikan notifikasi sendiri.
          function scanMessages(quiet) {
            MESSAGE_SELECTORS.forEach(function (sel) {
              var list;
              try { list = document.querySelectorAll(sel); } catch (e) { return; }
              if (!list.length) return;
              var last = list[list.length - 1];
              list.forEach(function (el) {
                if (seen.has(el) || handledApproval.has(el)) return;
                var pend = pending.get(el);
                if (pend && pend.kind === 'approval') return;   // jangan buang approval yang menunggu
                if (quiet || el !== last) { seen.add(el); pending.delete(el); return; }
                track(el, 'message', 'Muse AI', messageText(el), MESSAGE_STABLE_MS);
              });
            });
          }

          function isBtn(b, re) {
            var t = joinedText(b);
            return t.length > 0 && t.length <= 40 && re.test(t);
          }

          // Teks permintaan tanpa label tombol (Allow/Deny) supaya notifikasi terbaca rapi.
          function approvalText(c) {
            var t = '';
            try {
              var cl = c.cloneNode(true);
              cl.querySelectorAll(BUTTON_SELECTOR).forEach(function (b) { b.remove(); });
              t = joinedText(cl);
            } catch (e) {}
            return t || 'Ada permintaan persetujuan baru';
          }

          var DIALOG_SELECTOR = '[role="dialog"],[aria-modal="true"],[role="alertdialog"]';
          var ALLOW_WORD = /(allow|approve|izinkan|setujui)/i;
          var DENY_WORD = /(deny|reject|decline|tolak)/i;

          function scanApprovals() {
            var containers = new Set();
            // Dialog yang teksnya memuat pasangan allow/deny, apa pun jenis tombolnya.
            document.querySelectorAll(DIALOG_SELECTOR).forEach(function (d) {
              var t = joinedText(d);
              if (ALLOW_WORD.test(t) && DENY_WORD.test(t)) containers.add(d);
            });
            document.querySelectorAll(BUTTON_SELECTOR).forEach(function (b) {
              if (!isBtn(b, ALLOW_RE) && !isBtn(b, DENY_RE)) return;
              var c = b.closest(CONTAINER_SELECTOR) || (b.parentElement && b.parentElement.parentElement);
              if (c) containers.add(c);
            });
            containers.forEach(function (c) {
              var hasAllow = false, hasDeny = false;
              c.querySelectorAll(BUTTON_SELECTOR).forEach(function (b) {
                if (isBtn(b, ALLOW_RE)) hasAllow = true;
                if (isBtn(b, DENY_RE)) hasDeny = true;
              });
              var dialogMatch = false;
              if (c.matches && c.matches(DIALOG_SELECTOR)) {
                var ct = joinedText(c);
                dialogMatch = ALLOW_WORD.test(ct) && DENY_WORD.test(ct);
              }
              if (!(hasAllow && hasDeny) && !dialogMatch) return;   // harus ada pasangan Allow + Deny
              var text = approvalText(c);
              if (handledApproval.get(c) === text) return;
              track(c, 'approval', 'Butuh persetujuan', text, APPROVAL_STABLE_MS);
            });
          }

          function flush() {
            var now = Date.now();
            pending.forEach(function (p, el) {
              if (!el.isConnected) { pending.delete(el); return; }
              if (p.kind === 'message' && isGenerating()) { p.at = now; return; }
              if (now - p.at < p.stable) return;
              pending.delete(el);
              if (!p.text) return;   // masih kosong (belum ada isi): biarkan, akan dicek lagi
              if (p.kind === 'approval') { handledApproval.set(el, p.text); seen.add(el); }
              else seen.add(el);
              var key = p.kind + '|' + p.text;
              if (sent.has(key)) return;
              sent.add(key);
              if (sent.size > 300) sent.clear();
              var body = p.text.length > 200 ? p.text.slice(0, 197) + '...' : p.text;
              try {
                window.MuseBridge.postMessage(JSON.stringify({ t: 'dom', kind: p.kind, title: p.title, body: body }));
              } catch (e) { log('bridge error: ' + e.message); }
            });
          }

          function scan() {
            try {
              if (location.href !== lastHref) {
                lastHref = location.href;
                quietUntil = Date.now() + QUIET_NAV_MS;
                pending.clear();
              }
              scanMessages(Date.now() < quietUntil);
              scanApprovals();
              flush();
            } catch (e) { log('scan error: ' + e.message); }
          }

          var scheduled = false;
          function schedule() {
            if (scheduled) return;
            scheduled = true;
            setTimeout(function () { scheduled = false; scan(); }, 300);
          }

          function start() {
            try {
              new MutationObserver(schedule).observe(document.documentElement,
                { childList: true, subtree: true, characterData: true });
            } catch (e) { log('observer error: ' + e.message); }
            setInterval(scan, 1000);
            window.__museTick = scan;
            log('listener ready');
          }

          if (document.documentElement) start();
          else document.addEventListener('DOMContentLoaded', start);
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
    private val domCount = mutableMapOf<Int, Int>()
    private val lastMessageAt = mutableMapOf<Int, Long>()
    private const val MESSAGE_COOLDOWN_MS = 20_000L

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
            "\nTerbaca dari isi halaman: ${domCount[id] ?: 0} kali" +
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
                "dom" -> {
                    val approval = o.optString("kind") == "approval"
                    val body = o.optString("body").trim().take(300)
                    if (body.isNotEmpty()) {
                        domCount[id] = (domCount[id] ?: 0) + 1
                        alert(app, id, o.optString("title").take(80), body, if (approval) "approval" else "dom", 1, approval)
                    }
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
                    if (!first && n > prev && (apiCount[id] ?: 0) == 0 && (domCount[id] ?: 0) == 0) {
                        alert(app, id, "", "Ada ${n - prev} hal baru yang perlu dilihat", "title", n - prev)
                    }
                }
            }
        } catch (e: Exception) { }
    }

    private fun alert(
        app: Context, id: Int, title: String, body: String, tag: String, add: Int,
        approval: Boolean = false
    ) {
        if (id == visibleAccountId) return
        val key = "$title|$body|$tag"
        val now = System.currentTimeMillis()
        val last = lastKey[id]
        if (last != null && last.first == key && now - last.second < 4000) return
        lastKey[id] = Pair(key, now)
        // Titik merah tetap muncul untuk setiap hal baru, walau bunyi notifikasinya ditahan.
        unread[id] = (unread[id] ?: 0) + add
        onUnread?.invoke()
        // Pesan biasa: maksimal satu notifikasi per akun per 20 detik. Approval tidak dibatasi.
        if (!approval) {
            val lm = lastMessageAt[id]
            if (lm != null && now - lm < MESSAGE_COOLDOWN_MS) return
            lastMessageAt[id] = now
        }
        try {
            val name = accounts.firstOrNull { it.id == id }?.name ?: "Akun"
            NotificationHelper.show(app, id, name, approval, title.ifBlank { "Pemberitahuan baru" }, body)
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
                WebViewCompat.addDocumentStartJavaScript(w, DOM_JS, origins)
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

    // Dipanggil berkala oleh KeepAliveService: membangunkan pembaca halaman kalau timer WebView
    // ditahan Chromium saat halaman ada di latar belakang.
    fun tickAll() {
        views.values.forEach {
            it.evaluateJavascript("window.__museTick && window.__museTick()", null)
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
