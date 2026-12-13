package com.example.musehub

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

const val MUSE_URL = "https://muse.ai"
const val DEFAULT_BROWSER_URL = "https://www.google.com"

private val MUSE_HOSTS = listOf(
    "muse.ai", "firebaseapp.com", "googleapis.com", "accounts.google.com", "gstatic.com"
)

private val LAYOUT_FIX_JS = """
(function(){
  try {
    var noCqw = !(window.CSS && CSS.supports && CSS.supports('width', '100cqw'));
    var noDvh = !(window.CSS && CSS.supports && CSS.supports('height', '100dvh'));
    if (!noCqw && !noDvh) return;
    if (document.getElementById('__mh_compat_css')) return;
    var s = document.createElement('style');
    s.id = '__mh_compat_css';
    var css = '';
    if (noCqw) {
      css += 'html, body, main { max-width: 100vw !important; overflow-x: hidden !important; }' +
        'main > div, [class*="chat-feed"], [class*="chat-feed"] > * { max-width: 100% !important; min-width: 0 !important; box-sizing: border-box !important; }' +
        '[class*="cqw"] { max-width: min(100%, calc(100vw - 32px)) !important; min-width: 0 !important; box-sizing: border-box !important; }' +
        '[data-message-item="true"], [data-message-item="true"] > * { max-width: 100% !important; min-width: 0 !important; box-sizing: border-box !important; }' +
        'main p, main li, [data-message-item="true"] p, [data-message-item="true"] li { overflow-wrap: anywhere; word-break: break-word; }' +
        'main pre, main table, [data-message-item="true"] pre, [data-message-item="true"] table { max-width: 100% !important; overflow-x: auto !important; }' +
        '[role="dialog"], [aria-modal="true"] { max-width: calc(100vw - 16px) !important; box-sizing: border-box !important; }';
    }
    if (noDvh) {
      css += '[class*="100dvh"] { max-height: 100vh !important; }';
    }
    s.textContent = css;
    (document.head || document.documentElement).appendChild(s);
  } catch(e) {}
})();
""".trimIndent()

private val BRIDGE_JS = """
(function(){
  if (window.__museHub) return;
  window.__museHub = true;
  function send(o){ try { MuseBridge.postMessage(JSON.stringify(o)); } catch(e){} }

  var pendingReq = {};
  var reqSeq = 1;
  window.__mhBrowserReply = function(reqId, resJson) {
    var cb = pendingReq[reqId];
    if (cb) { delete pendingReq[reqId]; cb(resJson); }
  };
  window.MuseBrowser = {
    exec: function(cmd) {
      return new Promise(function(resolve) {
        var id = 'req_' + (reqSeq++);
        pendingReq[id] = function(raw) {
          try { resolve(JSON.parse(raw)); } catch(e) { resolve({ok:false, error:String(raw)}); }
        };
        send(Object.assign({t:'browser_cmd', reqId: id}, cmd || {}));
      });
    },
    open: function(url) { return this.exec({action:'open', url:url}); },
    getText: function() { return this.exec({action:'get_text'}); },
    getHtml: function() { return this.exec({action:'get_html'}); },
    evalJs: function(code) { return this.exec({action:'eval_js', script:code}); }
  };

  function N(title, opts){
    opts = opts || {};
    this.title = title; this.body = opts.body || ''; this.tag = opts.tag || '';
    if (!title && !opts.body) return;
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
  setInterval(chk, 2000);

  function injectLayoutFix(){ $LAYOUT_FIX_JS }
  if (document.head || document.documentElement) injectLayoutFix();
  document.addEventListener('DOMContentLoaded', injectLayoutFix);
  window.addEventListener('load', injectLayoutFix);
})();
""".trimIndent()

private val DOM_JS = """
(function () {
  if (window.__museNotifInstalled) return;
  window.__museNotifInstalled = true;

  var MESSAGE_STABLE_MS = 3500;
  var APPROVAL_STABLE_MS = 500;
  var QUIET_INITIAL_MS = 5000;
  var QUIET_NAV_MS = 2500;

  var MESSAGE_SELECTORS = [
    '[data-message-item="true"][data-message-role="assistant"]',
    '[data-message-item="true"][data-message-side="agent"]'
  ];
  var CONTAINER_SELECTOR = '[role="dialog"],[aria-modal="true"],[role="alertdialog"],[data-message-item]';
  var BUTTON_SELECTOR = 'button,[role="button"],a,[tabindex],[class*="btn"],[class*="button"]';
  var ALLOW_RE = /^(always\s+|allow\s+)?(allow|approve|izinkan|setujui|setuju)\b/i;
  var DENY_RE = /^(deny|reject|decline|tolak)\b/i;

  var seen = new WeakSet();
  var handledApproval = new WeakMap();
  var pending = new Map();
  var sent = new Set();
  var executedCmds = new Set();
  var quietUntil = Date.now() + QUIET_INITIAL_MS;
  var lastHref = location.href;

  function clean(t) { return (t || '').replace(/\s+/g, ' ').trim(); }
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

  function checkBrowserTag(rawText) {
    var m = /\[MUSE_BROWSER\]\s*(\{[\s\S]*?\})(?:\s*\[\/MUSE_BROWSER\])?/.exec(rawText);
    if (!m) return;
    var payload = m[1].trim();
    if (executedCmds.has(payload)) return;
    executedCmds.add(payload);
    try {
      var cmd = JSON.parse(payload);
      window.MuseBridge.postMessage(JSON.stringify(Object.assign({t:'browser_tag'}, cmd)));
    } catch (e) {}
  }

  function track(el, kind, title, text, stableMs) {
    var p = pending.get(el);
    if (p && p.kind === 'approval' && kind !== 'approval') return;
    if (!p) {
      pending.set(el, { kind: kind, title: title, text: text, at: Date.now(), stable: stableMs });
      return;
    }
    if (kind === 'approval') { p.kind = 'approval'; p.title = title; p.stable = stableMs; }
    if (p.text !== text) { p.text = text; p.at = Date.now(); }
  }

  function isGenerating() {
    try {
      return !!document.querySelector(
        'button[aria-label*="stop" i],button[aria-label*="berhenti" i],[data-testid*="stop" i]');
    } catch (e) { return false; }
  }

  function scanMessages(quiet) {
    MESSAGE_SELECTORS.forEach(function (sel) {
      var list;
      try { list = document.querySelectorAll(sel); } catch (e) { return; }
      if (!list.length) return;
      var last = list[list.length - 1];
      list.forEach(function (el) {
        if (seen.has(el) || handledApproval.has(el)) return;
        var pend = pending.get(el);
        if (pend && pend.kind === 'approval') return;
        if (quiet || el !== last) { seen.add(el); pending.delete(el); return; }
        track(el, 'message', 'Muse AI selesai membalas', messageText(el), MESSAGE_STABLE_MS);
      });
    });
  }

  function isBtn(b, re) {
    var t = joinedText(b);
    return t.length > 0 && t.length <= 40 && re.test(t);
  }

  function approvalText(c) {
    var t = '';
    try {
      var cl = c.cloneNode(true);
      cl.querySelectorAll(BUTTON_SELECTOR).forEach(function (b) { b.remove(); });
      t = joinedText(cl);
    } catch (e) {}
    return t || 'Muse membutuhkan persetujuan (Allow / Deny)';
  }

  var DIALOG_SELECTOR = '[role="dialog"],[aria-modal="true"],[role="alertdialog"]';
  var ALLOW_WORD = /(allow|approve|izinkan|setujui)/i;
  var DENY_WORD = /(deny|reject|decline|tolak)/i;

  function scanApprovals() {
    var containers = new Set();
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
      if (!(hasAllow && hasDeny) && !dialogMatch) return;
      var text = approvalText(c);
      if (handledApproval.get(c) === text) return;
      track(c, 'approval', 'Butuh Persetujuan', text, APPROVAL_STABLE_MS);
    });
  }

  function flush() {
    var now = Date.now();
    pending.forEach(function (p, el) {
      if (!el.isConnected) { pending.delete(el); return; }
      if (p.kind === 'message' && isGenerating()) { p.at = now; return; }
      if (now - p.at < p.stable) return;
      pending.delete(el);
      if (!p.text) return;
      if (p.kind === 'approval') { handledApproval.set(el, p.text); seen.add(el); }
      else {
        seen.add(el);
        checkBrowserTag(p.text);
      }
      var key = p.kind + '|' + p.text.slice(0, 120);
      if (sent.has(key)) return;
      sent.add(key);
      if (sent.size > 300) sent.clear();
      var body = p.text.length > 200 ? p.text.slice(0, 197) + '...' : p.text;
      try {
        window.MuseBridge.postMessage(JSON.stringify({ t: 'dom', kind: p.kind, title: p.title, body: body }));
      } catch (e) {}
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
    } catch (e) {}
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
    } catch (e) {}
    setInterval(scan, 1000);
    window.__museTick = scan;
  }

  if (document.documentElement) start();
  else document.addEventListener('DOMContentLoaded', start);
})();
""".trimIndent()

class Acc(val id: Int, var name: String, var bridgeUrl: String = "")

object Hub {
    private val lastActivityMap = ConcurrentHashMap<Int, Long>()
    private val browserBusyMap = ConcurrentHashMap<Int, Boolean>()
    private val sleepingSet = ConcurrentHashMap.newKeySet<Int>()
    private val bridgePollingSet = ConcurrentHashMap.newKeySet<Int>()
    private val browserCleanupRunnables = ConcurrentHashMap<Int, Runnable>()
    val accounts = mutableListOf<Acc>()
    var onProgress: ((Int, Int) -> Unit)? = null
    var onUnread: (() -> Unit)? = null
    var onBrowserUrlChanged: ((Int, String) -> Unit)? = null
    var onRequestOpenBrowser: ((Int, String?) -> Unit)? = null
    var onFileChooser: ((ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams?) -> Boolean)? = null
    var onPermissionRequest: ((PermissionRequest) -> Unit)? = null
    var visibleAccountId: Int = -1
        set(value) {
            if (field != value) {
                field = value
                applyVisibility()
            }
        }

    private val chatViews = mutableMapOf<Int, WebView>()
    private val browserViews = mutableMapOf<Int, WebView>()
    private val wrappers = mutableMapOf<Int, MutableContextWrapper>()
    private val activePopups = mutableMapOf<Int, MutableList<AlertDialog>>()
    private var activeCustomView: View? = null
    private var activeCustomViewCallback: WebChromeClient.CustomViewCallback? = null
    private var activeCustomViewDecor: FrameLayout? = null
    private val mainHandler = Handler(Looper.getMainLooper())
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
    private const val MESSAGE_COOLDOWN_MS = 12_000L

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("hub", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        if (loaded) return
        accounts.clear()
        val arr = JSONArray(prefs(ctx).getString("accounts", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            accounts.add(
                Acc(
                    o.getInt("id"),
                    o.getString("name"),
                    o.optString("bridgeUrl", "")
                )
            )
        }
        loaded = true
    }

    fun save(ctx: Context) {
        val arr = JSONArray()
        accounts.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("bridgeUrl", it.bridgeUrl)
            )
        }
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
        val bUrl = browserViews[id]?.url ?: "Belum dibuka"
        return "Penangkap notifikasi: $state" +
            "\nNotifikasi API web: ${apiCount[id] ?: 0} kali" +
            "\nTerbaca dari chat/approval: ${domCount[id] ?: 0} kali" +
            "\nURL Browser akun: $bUrl" +
            "\nJudul halaman terakhir: ${lastTitle[id] ?: "-"}"
    }

    private fun cookieManagerFor(w: WebView?): CookieManager {
        if (w != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                return WebViewCompat.getProfile(w).cookieManager
            } catch (_: Exception) { }
        }
        return CookieManager.getInstance()
    }

    fun executeBrowserCommand(app: Context, id: Int, cmd: JSONObject, onResult: (JSONObject) -> Unit) {
        mainHandler.post {
            browserBusyMap[id] = true
            touchActivity(id)
            val bw = ensureBrowser(app, id)
            var done = false
            fun finish(res: JSONObject) {
                if (done) return
                done = true
                browserBusyMap[id] = false
                touchActivity(id)
                onResult(res)
            }
            val action = cmd.optString("action", "open").lowercase()
            when (action) {
                "open" -> {
                    val rawUrl = cmd.optString("url").trim()
                    if (rawUrl.isEmpty()) {
                        finish(JSONObject().put("ok", false).put("error", "URL kosong"))
                        return@post
                    }
                    val target = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                    bw.loadUrl(target)
                    onRequestOpenBrowser?.invoke(id, target)
                    mainHandler.postDelayed({
                        if (browserViews[id] !== bw) {
                            finish(JSONObject().put("ok", false).put("error", "Browser ditutup"))
                            return@postDelayed
                        }
                        bw.evaluateJavascript("(document.body && document.body.innerText || '').slice(0, 3500)") { txt ->
                            finish(
                                JSONObject()
                                    .put("ok", true)
                                    .put("url", bw.url ?: target)
                                    .put("title", bw.title ?: "")
                                    .put("text", cleanJsString(txt))
                            )
                        }
                    }, 2500L)
                }
                "get_text" -> {
                    bw.evaluateJavascript("(document.body && document.body.innerText || '').slice(0, 6000)") { txt ->
                        finish(
                            JSONObject()
                                .put("ok", true)
                                .put("url", bw.url ?: "")
                                .put("title", bw.title ?: "")
                                .put("text", cleanJsString(txt))
                        )
                    }
                }
                "get_html" -> {
                    bw.evaluateJavascript("(document.documentElement && document.documentElement.outerHTML || '').slice(0, 12000)") { html ->
                        finish(
                            JSONObject()
                                .put("ok", true)
                                .put("url", bw.url ?: "")
                                .put("html", cleanJsString(html))
                        )
                    }
                }
                "eval_js" -> {
                    val script = cmd.optString("script")
                    bw.evaluateJavascript(script) { res ->
                        finish(
                            JSONObject()
                                .put("ok", true)
                                .put("url", bw.url ?: "")
                                .put("result", cleanJsString(res))
                        )
                    }
                }
                "get_cookies" -> {
                    val target = cmd.optString("url").ifEmpty { bw.url ?: "" }
                    val cookies = cookieManagerFor(bw).getCookie(target) ?: ""
                    finish(JSONObject().put("ok", true).put("url", target).put("cookies", cookies))
                }
                else -> {
                    finish(JSONObject().put("ok", false).put("error", "Action tidak dikenal: $action"))
                }
            }
        }
    }

    private fun cleanJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return try {
            JSONObject("{\"v\":$raw}").optString("v", raw)
        } catch (e: Exception) {
            raw.trim('"')
        }
    }

    private fun injectResultToMuseChat(id: Int, resultJson: JSONObject) {
        browserBusyMap[id] = false
        touchActivity(id)
        scheduleBrowserCleanup(id)
        val cw = chatViews[id] ?: return
        val summary = "[HASIL_BROWSER_HP]\n" + resultJson.toString(2).take(3800)
        val escaped = JSONObject.quote(summary)
        val js = """
            (function(){
              var box = document.querySelector('textarea, [contenteditable="true"]');
              if (!box) return;
              if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                var proto = box.tagName === 'INPUT' ? window.HTMLInputElement.prototype : window.HTMLTextAreaElement.prototype;
                var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                setter.call(box, $escaped);
                box.dispatchEvent(new Event('input', {bubbles: true}));
              } else {
                box.innerText = $escaped;
                box.dispatchEvent(new Event('input', {bubbles: true}));
              }
              setTimeout(function(){
                var sendBtn = document.querySelector('button[type="submit"], button[aria-label*="send" i], button[aria-label*="kirim" i], [data-testid*="send" i]');
                if (sendBtn && !sendBtn.disabled) {
                  sendBtn.click();
                } else {
                  box.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true}));
                }
              }, 400);
            })();
        """.trimIndent()
        cw.evaluateJavascript(js, null)
    }

    private fun handleMessage(app: Context, id: Int, data: String?) {
        if (data == null) return
        try {
            val o = JSONObject(data)
            when (o.optString("t")) {
                "browser_cmd" -> {
                    val reqId = o.optString("reqId")
                    executeBrowserCommand(app, id, o) { res ->
                        scheduleBrowserCleanup(id)
                        val cw = chatViews[id] ?: return@executeBrowserCommand
                        val quotedReqId = JSONObject.quote(reqId)
                        val quoted = JSONObject.quote(res.toString())
                        cw.evaluateJavascript("window.__mhBrowserReply && window.__mhBrowserReply($quotedReqId, $quoted)", null)
                    }
                }
                "browser_tag" -> {
                    executeBrowserCommand(app, id, o) { res ->
                        injectResultToMuseChat(id, res)
                    }
                }
                "n" -> {
                    apiCount[id] = (apiCount[id] ?: 0) + 1
                    if ((domCount[id] ?: 0) == 0) {
                        alert(app, id, o.optString("title"), o.optString("body"), "api", 1, false)
                    }
                }
                "dom" -> {
                    val approval = o.optString("kind") == "approval"
                    val body = o.optString("body").trim().take(300)
                    if (body.isNotEmpty()) {
                        domCount[id] = (domCount[id] ?: 0) + 1
                        alert(
                            app, id,
                            o.optString("title").take(80),
                            body,
                            if (approval) "approval" else "dom",
                            1,
                            approval
                        )
                    }
                }
                "title" -> {
                    lastTitle[id] = o.optString("title")
                    val n = o.optInt("n", 0)
                    val prev = titleCount[id] ?: 0
                    val first = titleSeen.add(id)
                    titleCount[id] = n
                    if (n > 0) titleEvents[id] = (titleEvents[id] ?: 0) + 1
                    if (!first && n > prev && (apiCount[id] ?: 0) == 0 && (domCount[id] ?: 0) == 0) {
                        alert(app, id, "Pembaruan baru", "Ada ${n - prev} pembaruan baru di Muse", "title", n - prev, false)
                    }
                }
            }
        } catch (e: Exception) { }
    }

    private fun alert(
        app: Context, id: Int, title: String, body: String, tag: String, add: Int,
        approval: Boolean = false
    ) {
        if (id == visibleAccountId && !approval) return

        val key = "$tag|${body.take(80)}"
        val now = System.currentTimeMillis()
        val last = lastKey[id]
        if (last != null && last.first == key && now - last.second < 6000) return
        lastKey[id] = Pair(key, now)

        if (id != visibleAccountId) {
            unread[id] = (unread[id] ?: 0) + add
            onUnread?.invoke()
        }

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

    private fun pushVisibility(w: WebView, id: Int) {
        try {
            w.evaluateJavascript("window.__mhSetVisible && window.__mhSetVisible(${id == visibleAccountId})", null)
        } catch (e: Exception) { }
    }

    private fun applyVisibility() {
        chatViews.forEach { (id, w) -> pushVisibility(w, id) }
    }

    fun chatView(id: Int): WebView? = chatViews[id]

    fun browserView(id: Int): WebView? = browserViews[id]

    fun ids(): List<Int> = (chatViews.keys + browserViews.keys).distinct()

    private fun configureWebViewSettings(w: WebView, id: Int, allowZoom: Boolean = false) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(w, "akun$id")
        }
        w.settings.userAgentString = (w.settings.userAgentString ?: "").replace("; wv", "").replace("Version/4.0 ", "")

        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.databaseEnabled = true
        w.settings.allowFileAccess = true
        w.settings.allowContentAccess = true
        w.settings.setSupportMultipleWindows(true)
        w.settings.javaScriptCanOpenWindowsAutomatically = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.useWideViewPort = true
        w.settings.loadWithOverviewMode = true
        w.settings.setSupportZoom(true)
        w.settings.builtInZoomControls = true
        w.settings.displayZoomControls = false
        val cm = cookieManagerFor(w)
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, true)
    }

    private fun getOrCreateWrapper(app: Context, id: Int): MutableContextWrapper {
        return wrappers.getOrPut(id) { MutableContextWrapper(app.applicationContext) }
    }

    fun ensure(ctx: Context, id: Int): WebView {
        chatViews[id]?.let { return it }
        lastActivityMap.putIfAbsent(id, System.currentTimeMillis())
        val app = ctx.applicationContext
        val wrapper = getOrCreateWrapper(app, id)
        val w = WebView(wrapper)
        configureWebViewSettings(w, id, allowZoom = true)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = true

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
                val isMuseHost = MUSE_HOSTS.any { host == it || host.endsWith(".$it") }
                if (!isMuseHost && req.hasGesture() && !req.isRedirect) {
                    touchActivity(id)
                    val bw = ensureBrowser(app, id)
                    bw.loadUrl(uri.toString())
                    onRequestOpenBrowser?.invoke(id, uri.toString())
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) {
                    pushVisibility(view, id)
                    view.evaluateJavascript(LAYOUT_FIX_JS, null)
                }
            }
        }

        w.webChromeClient = createChromeClient(id, isBrowser = false)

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
        chatViews[id] = w
        w.loadUrl(MUSE_URL)
        return w
    }

    fun ensureBrowser(ctx: Context, id: Int): WebView {
        browserViews[id]?.let { return it }
        val app = ctx.applicationContext
        val wrapper = getOrCreateWrapper(app, id)
        val w = WebView(wrapper)
        configureWebViewSettings(w, id, allowZoom = true)
        w.setBackgroundColor(Color.WHITE)

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme ?: return false
                if (scheme != "http" && scheme != "https") {
                    openExternal(app, uri)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) onBrowserUrlChanged?.invoke(id, url)
            }
        }

        w.webChromeClient = createChromeClient(id, isBrowser = true)
        browserViews[id] = w
        w.loadUrl(DEFAULT_BROWSER_URL)
        return w
    }

    private fun attachCustomView(activity: Activity, view: View?, callback: WebChromeClient.CustomViewCallback?) {
        if (view == null) {
            callback?.onCustomViewHidden()
            return
        }
        if (activeCustomView != null) {
            callback?.onCustomViewHidden()
            return
        }
        val decor = activity.window.decorView as? FrameLayout ?: run {
            callback?.onCustomViewHidden()
            return
        }
        activeCustomView = view
        activeCustomViewCallback = callback
        activeCustomViewDecor = decor
        decor.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun detachCustomView() {
        val view = activeCustomView
        val decor = activeCustomViewDecor
        val cb = activeCustomViewCallback
        activeCustomView = null
        activeCustomViewDecor = null
        activeCustomViewCallback = null
        if (view != null && decor != null) {
            try { decor.removeView(view) } catch (_: Exception) { }
        }
        try { cb?.onCustomViewHidden() } catch (_: Exception) { }
    }

    fun exitFullscreenIfActive(): Boolean {
        if (activeCustomView == null) return false
        detachCustomView()
        return true
    }

    private fun dismissPopupsFor(id: Int? = null) {
        val list = if (id != null) {
            activePopups.remove(id) ?: emptyList()
        } else {
            activePopups.values.flatten().also { activePopups.clear() }
        }
        list.forEach { dlg ->
            try { if (dlg.isShowing) dlg.dismiss() } catch (_: Exception) { }
        }
    }

    private fun createChromeClient(id: Int, isBrowser: Boolean): WebChromeClient {
        return object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgress?.invoke(id, newProgress)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val handler = onPermissionRequest
                if (handler != null) {
                    mainHandler.post { handler.invoke(request) }
                } else {
                    request.deny()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                return onFileChooser?.invoke(filePathCallback, fileChooserParams) ?: false
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                val rootActivity = (wrappers[id]?.baseContext as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
                if (rootActivity == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                attachCustomView(rootActivity, view, callback)
            }

            override fun onHideCustomView() {
                detachCustomView()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val activityCtx = (wrappers[id]?.baseContext as? Activity)
                    ?.takeIf { !it.isFinishing && !it.isDestroyed }
                    ?: (view?.context as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
                    ?: return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false

                cookieManagerFor(view).flush()

                val screenH = activityCtx.resources.displayMetrics.heightPixels
                val wrapperLayout = LinearLayout(activityCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }

                val popupBar = ProgressBar(activityCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (3 * activityCtx.resources.displayMetrics.density).toInt()
                    )
                }

                val popupWeb = WebView(activityCtx).apply {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        WebViewCompat.setProfile(this, "akun$id")
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.allowFileAccess = true
                    settings.allowContentAccess = true
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.userAgentString = (settings.userAgentString ?: "").replace("; wv", "").replace("Version/4.0 ", "")
                    val cm = cookieManagerFor(this)
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_DOWN && !v.hasFocus()) {
                            v.requestFocus()
                        }
                        false
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                }

                wrapperLayout.addView(popupBar)
                wrapperLayout.addView(popupWeb)

                val dialog = AlertDialog.Builder(activityCtx)
                    .setView(wrapperLayout)
                    .setNegativeButton("TUTUP") { d, _ -> d.dismiss() }
                    .create()

                activePopups.getOrPut(id) { mutableListOf() }.add(dialog)

                dialog.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        if (activeCustomView != null) {
                            detachCustomView()
                            true
                        } else if (popupWeb.canGoBack()) {
                            popupWeb.goBack()
                            true
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }

                dialog.setOnDismissListener {
                    activePopups[id]?.remove(dialog)
                    detachCustomView()
                    popupWeb.onPause()
                    popupWeb.stopLoading()
                    popupWeb.destroy()
                }

                popupWeb.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val uri = request?.url ?: return false
                        val scheme = uri.scheme ?: return false
                        if (scheme != "http" && scheme != "https") {
                            openExternal(activityCtx.applicationContext, uri)
                            return true
                        }
                        return false
                    }
                }
                popupWeb.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(v: WebView?, newProgress: Int) {
                        popupBar.progress = newProgress
                        popupBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    }

                    override fun onCloseWindow(window: WebView?) {
                        if (dialog.isShowing) dialog.dismiss()
                    }

                    override fun onPermissionRequest(request: PermissionRequest?) {
                        if (request == null) return
                        val handler = onPermissionRequest
                        if (handler != null) {
                            mainHandler.post { handler.invoke(request) }
                        } else {
                            request.deny()
                        }
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        return onFileChooser?.invoke(filePathCallback, fileChooserParams) ?: false
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        attachCustomView(activityCtx, view, callback)
                    }

                    override fun onHideCustomView() {
                        detachCustomView()
                    }
                }
                popupWeb.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                    try {
                        val req = android.app.DownloadManager.Request(Uri.parse(url))
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                        req.setMimeType(mimetype)
                        val cookies = cookieManagerFor(popupWeb).getCookie(url)
                        if (!cookies.isNullOrEmpty()) req.addRequestHeader("Cookie", cookies)
                        req.addRequestHeader("User-Agent", userAgent)
                        req.setTitle(fileName)
                        req.setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        req.setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fileName)
                        val dm = activityCtx.getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                        dm.enqueue(req)
                        Toast.makeText(activityCtx, "Mengunduh: $fileName", Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                        openExternal(activityCtx.applicationContext, Uri.parse(url))
                    }
                }

                dialog.show()
                // AlertDialog sets FLAG_ALT_FOCUSABLE_IM when its custom view has no EditText,
                // which blocks soft keyboard input in WebView popups (e.g. Google login).
                dialog.window?.let { win ->
                    win.clearFlags(
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                    )
                    win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    win.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (screenH * 0.85).toInt()
                    )
                }
                popupWeb.requestFocus()

                transport.webView = popupWeb
                resultMsg.sendToTarget()
                return true
            }
        }
    }
    fun attach(activity: Context, id: Int, parent: ViewGroup, browserMode: Boolean) {
        wrappers[id]?.setBaseContext(activity)
        val w = if (browserMode) browserViews[id] else chatViews[id]
        if (w != null && w.parent !== parent) {
            (w.parent as? ViewGroup)?.removeView(w)
            parent.addView(
                w,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
    }

    fun detachAll(app: Context) {
        detachCustomView()
        dismissPopupsFor(null)
        chatViews.values.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        browserViews.values.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        wrappers.values.forEach { it.setBaseContext(app.applicationContext) }
    }

    fun touchActivity(id: Int) {
        lastActivityMap[id] = System.currentTimeMillis()
        if (sleepingSet.remove(id)) {
            mainHandler.post {
                chatViews[id]?.onResume()
                chatViews[id]?.resumeTimers()
            }
        }
    }

    fun isAccountBusy(id: Int): Boolean {
        if (browserBusyMap[id] == true) return true
        val last = lastActivityMap[id] ?: return false
        return (System.currentTimeMillis() - last) < 15 * 60 * 1000L
    }

    fun scheduleBrowserCleanup(id: Int, delayMs: Long = 90_000L) {
        browserCleanupRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            if (browserBusyMap[id] != true) {
                browserViews.remove(id)?.let { bw ->
                    (bw.parent as? android.view.ViewGroup)?.removeView(bw)
                    bw.stopLoading()
                    bw.destroy()
                }
            }
        }
        browserCleanupRunnables[id] = task
        mainHandler.postDelayed(task, delayMs)
    }

    fun trimMemoryNow() {
        mainHandler.post {
            chatViews.values.forEach { it.clearCache(false) }
            browserViews.values.forEach { it.clearCache(false) }
            System.gc()
        }
    }

    fun checkAutoSleep(activeId: Int, keepAllActive: Boolean) {
        if (!keepAllActive) return
        val now = System.currentTimeMillis()
        chatViews.forEach { (id, wv) ->
            if (id != activeId && browserBusyMap[id] != true) {
                val last = lastActivityMap[id] ?: now
                if (now - last >= 15 * 60 * 1000L && sleepingSet.add(id)) {
                    mainHandler.post {
                        wv.clearCache(false)
                        wv.onPause()
                    }
                }
            }
        }
    }
    fun destroy(id: Int) {
        dismissPopupsFor(id)
        if (id == visibleAccountId) detachCustomView()
        wrappers.remove(id)
        titleSeen.remove(id)
        lastActivityMap.remove(id)
        browserBusyMap.remove(id)
        sleepingSet.remove(id)
        browserCleanupRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        chatViews.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        browserViews.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }

    fun tickAll(app: Context) {
        chatViews.forEach { (id, wv) ->
            if (id !in sleepingSet) {
                wv.evaluateJavascript("window.__museTick && window.__museTick()", null)
            }
        }
        accounts.filter { it.bridgeUrl.isNotBlank() }.forEach { acc ->
            pollRemoteBridge(app, acc)
        }
    }

    private fun pollRemoteBridge(app: Context, acc: Acc) {
        if (!bridgePollingSet.add(acc.id)) return
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val base = acc.bridgeUrl.trimEnd('/')
                conn = (URL("$base/poll?account=${acc.id}").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().readText().trim()
                    if (body.startsWith("{")) {
                        val cmd = JSONObject(body)
                        if (cmd.has("action")) {
                            executeBrowserCommand(app, acc.id, cmd) { res ->
                                scheduleBrowserCleanup(acc.id)
                                Thread {
                                    var post: HttpURLConnection? = null
                                    try {
                                        post = (URL("$base/result?account=${acc.id}").openConnection() as HttpURLConnection).apply {
                                            requestMethod = "POST"
                                            doOutput = true
                                            connectTimeout = 5000
                                            readTimeout = 5000
                                            setRequestProperty("Content-Type", "application/json")
                                        }
                                        post.outputStream.use { it.write(res.toString().toByteArray()) }
                                        post.responseCode
                                    } catch (_: Exception) { } finally {
                                        post?.disconnect()
                                    }
                                }.start()
                            }
                        }
                    }
                }
            } catch (_: Exception) { } finally {
                conn?.disconnect()
                bridgePollingSet.remove(acc.id)
            }
        }.start()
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
