package com.example.musehub

import android.app.Activity
import android.app.DownloadManager
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

const val MUSE_URL = "https://muse.ai"
const val MUSE_BRAIN_URL = "https://muse.ai/thread/new"

private val INTERNAL_SCHEMES = setOf("http", "https", "data", "blob", "about", "javascript", "file", "content")

private val MUSE_HOSTS = listOf(
    "muse.ai", "firebaseapp.com", "googleapis.com", "accounts.google.com", "gstatic.com"
)

private val FOCUS_GUARD_JS = """
(function(){
  if (window.__mhFocusGuard) return;
  window.__mhFocusGuard = true;
  var allowFocusUntil = 0;
  var EDITABLE_SEL = 'input, textarea, select, [contenteditable="true"], [contenteditable=""], [role="textbox"]';

  function isEditableNode(el) {
    if (!el || el.nodeType !== 1) return false;
    var tag = el.tagName;
    if (tag === 'INPUT') {
      var t = (el.type || '').toLowerCase();
      return t !== 'button' && t !== 'submit' && t !== 'reset' && t !== 'checkbox' && t !== 'radio' && t !== 'file';
    }
    return tag === 'TEXTAREA' || tag === 'SELECT' || !!el.isContentEditable || el.getAttribute('role') === 'textbox';
  }

  function isInputArea(el) {
    if (!el || el.nodeType !== 1) return false;
    if (el.closest && el.closest(EDITABLE_SEL + ', label')) return true;
    try {
      if (getComputedStyle(el).cursor === 'text') return true;
      var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
      if (r && r.height > 0 && r.height <= 180 && el.querySelector && el.querySelector(EDITABLE_SEL)) return true;
    } catch (e) {}
    return false;
  }

  function isControl(el) {
    return !!(el && el.closest && el.closest('button, [role="button"], a'));
  }

  function blurIfEditable() {
    var ae = document.activeElement;
    if (isEditableNode(ae)) {
      try { ae.blur(); } catch (e) {}
    }
  }

  try {
    var origFocus = HTMLElement.prototype.focus;
    HTMLElement.prototype.focus = function() {
      if (isEditableNode(this) && Date.now() > allowFocusUntil) {
        return;
      }
      return origFocus.apply(this, arguments);
    };
  } catch (e) {}

  document.addEventListener('focusin', function(e) {
    var t = e.target;
    if (isEditableNode(t) && Date.now() > allowFocusUntil) {
      try { t.blur(); } catch (err) {}
    }
  }, true);

  function onTapStart(e) {
    var t = e.target;
    if (isInputArea(t)) {
      allowFocusUntil = Date.now() + 1200;
    } else if (isControl(t)) {
      allowFocusUntil = Date.now() + 800;
      var ae = document.activeElement;
      if (isEditableNode(ae) && (!t.contains || !t.contains(ae))) blurIfEditable();
    } else {
      allowFocusUntil = 0;
      blurIfEditable();
    }
  }

  // Ketikan pertama (TYPE_TO_FOCUS_JS) boleh mengaktifkan fokus composer.
  window.__mhAllowFocus = function(ms) {
    allowFocusUntil = Date.now() + (ms || 1200);
  };

  document.addEventListener('touchstart', onTapStart, { capture: true, passive: true });
  document.addEventListener('pointerdown', onTapStart, { capture: true, passive: true });
  document.addEventListener('click', function(e) {
    var t = e.target;
    if (!isInputArea(t) && !isControl(t)) {
      allowFocusUntil = 0;
      blurIfEditable();
    }
  }, true);
})();
""".trimIndent()

/**
 * Ketik-untuk-fokus: kursor kotak ketik chat memang tidak aktif sendiri
 * (focus guard mem-blur, keyboard tidak dimunculkan saat buka/pindah
 * slot), tetapi begitu user mulai mengetik, ketikan pertama ditangkap,
 * composer diaktifkan, dan karakternya dimasukkan tanpa hilang.
 * Ketikan berikutnya normal karena composer sudah fokus.
 *
 * Tidak mencuri ketikan bila: elemen input lain sedang fokus (pencarian,
 * form, dialog), dialog modal terbuka, atau tombolnya bukan karakter
 * tercetak (Ctrl/Meta/Alt, tombol fungsi, komposisi IME).
 */
private val TYPE_TO_FOCUS_JS = """
(function(){
  try {
    if (!/(^|\.)muse\.ai$/.test(location.hostname)) return;
    if (window.__mhTypeToFocus) return;
    window.__mhTypeToFocus = true;

    function isEditable(el) {
      if (!el || el.nodeType !== 1) return false;
      var tag = el.tagName;
      if (tag === 'INPUT') {
        var t = (el.type || '').toLowerCase();
        return t !== 'button' && t !== 'submit' && t !== 'reset' &&
          t !== 'checkbox' && t !== 'radio' && t !== 'file' && t !== 'hidden';
      }
      return tag === 'TEXTAREA' || tag === 'SELECT' || !!el.isContentEditable ||
        el.getAttribute('role') === 'textbox';
    }

    function modalOpen() {
      var ds = document.querySelectorAll('[role="dialog"][aria-modal="true"], dialog[open]');
      for (var i = 0; i < ds.length; i++) {
        var r = ds[i].getBoundingClientRect();
        if (r.width > 0 && r.height > 0) return true;
      }
      return false;
    }

    function findComposer() {
      var els = document.querySelectorAll(
        'textarea, [contenteditable="true"], [contenteditable=""], [role="textbox"]');
      var best = null, bestBottom = -1;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        if (el.disabled || el.readOnly) continue;
        var r = el.getBoundingClientRect();
        if (r.width <= 120 || r.height <= 0 || r.height >= 220) continue;
        if (r.bottom > bestBottom) { best = el; bestBottom = r.bottom; }
      }
      return best;
    }

    function shouldCapture(e) {
      if (!e || e.ctrlKey || e.metaKey || e.altKey || e.isComposing) return false;
      if (!e.key || e.key.length !== 1) return false;
      if (isEditable(document.activeElement)) return false;
      if (modalOpen()) return false;
      return true;
    }

    function insertText(el, text) {
      try {
        if (document.execCommand && document.execCommand('insertText', false, text)) return true;
      } catch (e) {}
      try {
        if (typeof el.value === 'string') {
          var start = (typeof el.selectionStart === 'number') ? el.selectionStart : el.value.length;
          var end = (typeof el.selectionEnd === 'number') ? el.selectionEnd : el.value.length;
          el.value = el.value.slice(0, start) + text + el.value.slice(end);
          try { el.setSelectionRange(start + text.length, start + text.length); } catch (e) {}
          el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
          return true;
        }
        el.textContent = (el.textContent || '') + text;
        el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
        return true;
      } catch (e) { return false; }
    }

    function typeFirst(text) {
      if (!text || isEditable(document.activeElement) || modalOpen()) return 'skip';
      var el = findComposer();
      if (!el) return 'no_composer';
      if (window.__mhAllowFocus) window.__mhAllowFocus(2000);
      try { el.focus(); } catch (e) {}
      if (document.activeElement !== el) {
        // Focus guard lama tanpa __mhAllowFocus: coba sekali lagi.
        try { el.focus(); } catch (e) {}
      }
      return insertText(el, text) ? 'ok' : 'insert_failed';
    }
    window.__mhTypeFirst = typeFirst;

    // Balik ke slot ini saat keyboard layar masih terbuka: composer
    // kehilangan fokus karena pindah slot (focus guard mem-blur), dan
    // ketikan keyboard layar tidak lewat listener keydown halaman
    // selama tidak ada elemen fokus. Native memanggil ini hanya bila
    // keyboard memang sudah terbuka, jadi tidak memunculkan keyboard
    // sendiri dan tidak fokus otomatis saat buka chat biasa.
    window.__mhRefocusComposer = function() {
      if (isEditable(document.activeElement) || modalOpen()) return 'skip';
      var el = findComposer();
      if (!el) return 'no_composer';
      if (window.__mhAllowFocus) window.__mhAllowFocus(2000);
      try { el.focus(); } catch (e) {}
      return document.activeElement === el ? 'ok' : 'focus_failed';
    };

    window.addEventListener('keydown', function(e) {
      if (!shouldCapture(e)) return;
      if (typeFirst(e.key) === 'ok') {
        e.preventDefault();
        e.stopPropagation();
      }
    }, true);

    window.__mhTypeTest = {
      shouldCapture: shouldCapture, findComposer: findComposer,
      typeFirst: typeFirst, isEditable: isEditable, modalOpen: modalOpen,
      refocusComposer: window.__mhRefocusComposer
    };
  } catch (e) {}
})();
""".trimIndent()

private val LAYOUT_FIX_JS = """
(function(){
  try {
    var noCqw = !(window.CSS && CSS.supports && CSS.supports('width', '100cqw'));
    var noDvh = !(window.CSS && CSS.supports && CSS.supports('height', '100dvh'));
    if (!noCqw && !noDvh) return;
    if (!document.getElementById('__mh_compat_css')) {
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
      // WebView lama (mis. Oppo A51/ColorOS) tidak kenal satuan dvh/svh/lvh:
      // deklarasi height:100dvh dari muse.ai dibuang, rantai tinggi area
      // chat runtuh jadi setinggi isi, dan chat tidak bisa di-scroll sama
      // sekali (body overflow hidden). Class Tailwind-nya h-dvh/min-h-dvh/
      // max-h-dvh, bukan "100dvh", jadi selector lama tidak pernah kena.
      // Cabang ini hanya jalan di WebView tanpa dvh; HP lain tidak berubah.
      css += 'html, body { height: 100% !important; max-height: 100% !important; }' +
        '.h-dvh, .h-svh, .h-lvh, [class*="100dvh"], [class*="100svh"], [class*="100lvh"] { height: 100vh !important; }' +
        '.min-h-dvh, .min-h-svh, .min-h-lvh { min-height: 100vh !important; }' +
        '.max-h-dvh, .max-h-svh, .max-h-lvh { max-height: 100vh !important; }' +
        '#__next, main { height: 100% !important; max-height: 100% !important; min-height: 0 !important; }' +
        '[class*="chat-feed"] { overflow-y: auto !important; -webkit-overflow-scrolling: touch !important; touch-action: pan-y !important; min-height: 0 !important; max-height: 100% !important; }' +
        '[data-message-item] { touch-action: pan-y !important; }';
    }
    s.textContent = css;
    (document.head || document.documentElement).appendChild(s);
    }
    if (!noDvh) return;
    // CSS class di atas saja tidak cukup bila muse.ai mengganti nama
    // class/struktur: rantai tinggi tetap runtuh dan chat tidak bisa
    // di-scroll ke atas. Perbaikan runtime ini tidak bergantung nama
    // class: cari kontainer scroll chat dari pesan yang tampil, paksa
    // kontainer itu bisa menyusut + overflow-y auto + pan-y, dan semua
    // ancestor-nya min-height:0/max-height:100% agar flex lama mau
    // menyusut (min-height:auto flex item adalah penyebab klasik
    // kontainer tumbuh setinggi isi di Chrome/WebView lama).
    // Hanya cabang noDvh; WebView modern tidak disentuh sama sekali.
    function styleOf(el) {
      try { return getComputedStyle(el); } catch (e) { return {}; }
    }
    function setImp(el, prop, val) {
      try { el.style.setProperty(prop, val, 'important'); }
      catch (e) { try { el.style[prop] = val; } catch (e2) {} }
    }
    function findFeed() {
      var byClass = document.querySelector('[class*="chat-feed"]');
      if (byClass) return byClass;
      var msg = document.querySelector('[data-message-item]');
      var n = msg;
      while (n && n !== document.body) {
        var cs = styleOf(n);
        if ((cs.overflowY === 'auto' || cs.overflowY === 'scroll') &&
            n.clientHeight > 120) return n;
        n = n.parentElement;
      }
      n = msg;
      var best = null;
      while (n && n !== document.body) {
        if (n.clientHeight > 200 && n.scrollHeight > n.clientHeight + 50) best = n;
        n = n.parentElement;
      }
      return best;
    }
    function repair() {
      try {
        var feed = findFeed();
        if (!feed) return 'no_feed';
        setImp(feed, 'overflow-y', 'auto');
        setImp(feed, '-webkit-overflow-scrolling', 'touch');
        setImp(feed, 'touch-action', 'pan-y');
        setImp(feed, 'min-height', '0');
        setImp(feed, 'max-height', '100%');
        setImp(feed, 'overscroll-behavior', 'contain');
        var parent = feed.parentElement;
        if (parent && styleOf(parent).display === 'flex') {
          setImp(feed, 'flex-grow', '1');
          setImp(feed, 'flex-shrink', '1');
          setImp(feed, 'flex-basis', 'auto');
        }
        var n = parent;
        while (n && n !== document.documentElement) {
          setImp(n, 'min-height', '0');
          setImp(n, 'max-height', '100%');
          n = n.parentElement;
        }
        return 'ok';
      } catch (e) { return 'error'; }
    }
    window.__mhScrollRepair = repair;
    repair();
    if (window.__mhScrollFix) return;
    window.__mhScrollFix = true;
    // SPA mengganti kontainer chat tanpa reload: pasang ulang perbaikan
    // saat DOM berubah (debounce), resize, dan load. Observer hanya di
    // WebView lama ini.
    var pending = false;
    function schedule() {
      if (pending) return;
      pending = true;
      setTimeout(function() { pending = false; repair(); }, 400);
    }
    document.addEventListener('DOMContentLoaded', schedule);
    window.addEventListener('load', schedule);
    window.addEventListener('resize', schedule);
    try {
      new MutationObserver(schedule).observe(
        document.documentElement, { childList: true, subtree: true });
    } catch (e) {}
  } catch(e) {}
})();
""".trimIndent()

/**
 * Anti-jitter kotak chat muse.ai, composer TETAP 1 baris dari awal.
 * Jitter asli: teks memenuhi baris pertama dan wrap ke baris ke-2,
 * composer auto-grow menaikkan tingginya, area chat menyusut, teks
 * ter-wrap ulang jadi 1 baris, composer menyusut lagi — loop naik-turun
 * di huruf terakhir baris pertama.
 *
 * Solusi hysteresis, bukan min-height permanen:
 * - Kosong/pendek: tidak ada min-height dari kita, composer 1 baris asli.
 * - Begitu teks terbukti wrap ke baris ke-2 (diukur mirror tersembunyi
 *   selebar composer, jadi tidak tergantung tinggi composer saat itu),
 *   tahan min-height setara 2 baris. Composer tumbuh sekali lalu diam;
 *   loop putus karena menyusut kembali tidak bisa.
 * - Tahanan baru lepas bila teks kosong (termasuk habis terkirim), atau
 *   panjang teks sudah turun >=12 karakter dari titik wrap pertama DAN
 *   mirror membuktikan teks muat 1 baris lagi. Di sekitar ambang wrap
 *   tidak ada bolak-balik, dan hapus teks sampai pendek kembali 1 baris.
 * Scroll anchoring dimatikan supaya tidak ikut menggeser halaman.
 */
private val COMPOSER_FIX_JS = """
(function(){
  try {
    if (!/(^|\.)muse\.ai$/.test(location.hostname)) return;
    if (window.__mhComposerFix) { if (window.__mhComposerScan) window.__mhComposerScan(); return; }
    window.__mhComposerFix = true;
    var st = document.createElement('style');
    st.textContent = 'html, body { overflow-anchor: none !important; }';
    (document.head || document.documentElement).appendChild(st);
    var RELEASE_CHARS = 12;
    var tracked = [];
    var mirror = null;
    function textOf(el) {
      if (typeof el.value === 'string') return el.value;
      return el.innerText || el.textContent || '';
    }
    function metrics(el) {
      var cs = getComputedStyle(el);
      var lh = parseFloat(cs.lineHeight);
      if (!lh || isNaN(lh)) lh = (parseFloat(cs.fontSize) || 16) * 1.4;
      var pad = (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0);
      return { cs: cs, lh: lh, pad: pad, twoH: Math.ceil(lh * 2 + pad) };
    }
    function mirrorLines(el, m, text) {
      try {
        if (!mirror) {
          mirror = document.createElement('div');
          mirror.setAttribute('aria-hidden', 'true');
          mirror.style.cssText = 'position:fixed;left:-9999px;top:0;visibility:hidden;pointer-events:none;white-space:pre-wrap;overflow-wrap:break-word;word-break:break-word;box-sizing:border-box;';
          document.body.appendChild(mirror);
        }
        var cs = m.cs;
        mirror.style.width = el.clientWidth + 'px';
        mirror.style.fontFamily = cs.fontFamily;
        mirror.style.fontSize = cs.fontSize;
        mirror.style.fontWeight = cs.fontWeight;
        mirror.style.letterSpacing = cs.letterSpacing;
        mirror.style.lineHeight = cs.lineHeight;
        mirror.style.paddingTop = cs.paddingTop;
        mirror.style.paddingBottom = cs.paddingBottom;
        mirror.style.paddingLeft = cs.paddingLeft;
        mirror.style.paddingRight = cs.paddingRight;
        mirror.textContent = text.length ? text : 'x';
        var h = mirror.getBoundingClientRect().height;
        return Math.max(1, Math.round((h - m.pad) / m.lh));
      } catch (e) { return 1; }
    }
    function stateOf(el) {
      for (var i = 0; i < tracked.length; i++) if (tracked[i].el === el) return tracked[i];
      var s = { el: el, held: false, wrapLen: 0 };
      tracked.push(s);
      return s;
    }
    function release(el, s) {
      s.held = false;
      s.wrapLen = 0;
      try { el.style.removeProperty('min-height'); } catch (e) {}
    }
    function evaluate(el) {
      try {
        var r = el.getBoundingClientRect();
        if (r.width <= 120) return;
        var s = stateOf(el);
        var text = textOf(el);
        var len = text.length;
        if (len === 0) { if (s.held) release(el, s); return; }
        var m = metrics(el);
        var lines = mirrorLines(el, m, text);
        if (!s.held) {
          if (lines >= 2) {
            s.held = true;
            s.wrapLen = len;
            el.style.setProperty('min-height', m.twoH + 'px', 'important');
          }
          return;
        }
        // Sedang ditahan 2 baris: jaga min-height tetap, lepas hanya
        // bila teks sudah jauh di bawah titik wrap dan muat 1 baris.
        var cur = parseFloat(el.style.getPropertyValue('min-height')) || 0;
        if (Math.abs(cur - m.twoH) > 1) el.style.setProperty('min-height', m.twoH + 'px', 'important');
        if (lines <= 1 && len <= s.wrapLen - RELEASE_CHARS) release(el, s);
      } catch (e) {}
    }
    function scan() {
      try {
        var els = document.querySelectorAll('textarea, [contenteditable="true"], [contenteditable=""], [role="textbox"]');
        for (var i = 0; i < els.length; i++) {
          var r = els[i].getBoundingClientRect();
          if (r.width > 120 && r.height > 0 && r.height < 220) evaluate(els[i]);
        }
        for (var j = tracked.length - 1; j >= 0; j--) {
          if (!document.contains(tracked[j].el)) tracked.splice(j, 1);
          else evaluate(tracked[j].el);
        }
      } catch (e) {}
    }
    window.__mhComposerScan = scan;
    var pending = false;
    function schedule() {
      if (pending) return;
      pending = true;
      setTimeout(function(){ pending = false; scan(); }, 120);
    }
    document.addEventListener('input', function(ev){
      var t = ev.target;
      if (t && (t.tagName === 'TEXTAREA' || t.isContentEditable || t.getAttribute && t.getAttribute('role') === 'textbox')) {
        evaluate(t);
        schedule();
      }
    }, true);
    scan();
    document.addEventListener('DOMContentLoaded', scan);
    window.addEventListener('load', scan);
    try {
      new MutationObserver(schedule).observe(document.documentElement, { childList: true, subtree: true });
    } catch (e) {}
    setInterval(scan, 2000);
  } catch (e) {}
})();
""".trimIndent()

// Crop gambar ringan: BUKAN setelah pilih gambar. User pilih gambar ->
// thumbnail masuk typing box -> klik thumbnail -> crop native -> hasil
// mengganti lampiran. Thumbnail tidak diklik = alur kirim biasa utuh.
// Pendeteksi ini rapuh terhadap perubahan layout chat muse.ai: bila
// thumbnail/composer tidak dikenali, klik dibiarkan apa adanya (gagal
// diam-diam), tidak ada yang dirusak.
private val CROP_JS = """
(function(){
  try {
    if (!/(^|\.)muse\.ai$/.test(location.hostname)) return;
    if (window.__mhCrop) return;
    window.__mhCrop = true;
    var lastGestureAt = 0;
    ['pointerdown','touchstart'].forEach(function(ev){
      document.addEventListener(ev, function(e){ if (e.isTrusted) lastGestureAt = Date.now(); }, true);
    });
    function send(o){
      o.g = Date.now() - lastGestureAt < 10000;
      try { MuseToolsNative.postMessage(JSON.stringify(o)); return true; } catch(e){}
      try { MuseToolsBridge.postMessage(JSON.stringify(o)); return true; } catch(e){}
      return false;
    }
    function composerOf(el){
      var n = el;
      for (var i = 0; i < 20 && n; i++, n = n.parentElement) {
        if (n.querySelector && n.querySelector(
          'textarea,[contenteditable="true"],[contenteditable=""],[role="textbox"],input[type="text"]')) return n;
      }
      return null;
    }
    function srcOf(el){
      if (!el) return '';
      if (el.tagName === 'IMG') return el.currentSrc || el.src || '';
      try {
        var bg = (window.getComputedStyle ? getComputedStyle(el).backgroundImage : '') || '';
        var m = bg.match(/url\(["']?((?:blob:|data:image\/|https?:)[^"')]+)["']?\)/);
        return m ? m[1] : '';
      } catch(e) { return ''; }
    }
    function isThumb(img){
      if (!img || !img.getBoundingClientRect) return false;
      var r = img.getBoundingClientRect();
      if (r.width < 24 || r.width > 240 || r.height < 24 || r.height > 240) return false;
      // Thumbnail lampiran ada di typing box bawah, bukan avatar/header/chat.
      if (r.top < window.innerHeight - 620) return false;
      if (!composerOf(img)) return false;
      return /^(blob:|data:image\/|https?:)/.test(srcOf(img));
    }
    function thumbs(){
      var imgs = Array.prototype.filter.call(document.querySelectorAll('img'), isThumb);
      if (imgs.length) return imgs;
      // Fallback: thumbnail dirender sebagai background-image, bukan <img>.
      return Array.prototype.filter.call(
        document.querySelectorAll('div,span,button,[role="button"]'), isThumb);
    }
    // Struktur nyata chat muse.ai (diinspeksi 2026-12-24): composer
    // adalah div role="button" besar yang MEMUAT thumbnail, textarea,
    // dan tombol "Remove attachment". Tap thumbnail mengenai div
    // composer itu sendiri. Versi lama membaca textContent ancestor
    // role="button" itu, menemukan kata "remove" dari tombol hapus di
    // dalamnya, lalu menganggap SEMUA tap thumbnail sebagai tap hapus
    // -> crop tidak pernah muncul. Jadi: label hanya dari aria-label/
    // title elemen tombol itu sendiri, textContent hanya untuk tombol
    // kecil berteks pendek, dan kontainer composer tidak pernah
    // dianggap tombol hapus.
    function isRemoveTarget(el, x, y){
      var n = el;
      for (var i = 0; i < 4 && n; i++, n = n.parentElement) {
        var isBtn = n.tagName === 'BUTTON' ||
          (n.getAttribute && n.getAttribute('role') === 'button');
        if (!isBtn) continue;
        var r = n.getBoundingClientRect ? n.getBoundingClientRect() : null;
        // Kontainer besar (composer) bukan tombol hapus, apa pun isinya.
        if (r && (r.width > 64 || r.height > 64)) continue;
        if (n.querySelector && n.querySelector('textarea,[contenteditable="true"]')) continue;
        var label = ((n.getAttribute && (n.getAttribute('aria-label') || '')) + ' ' +
          (n.getAttribute && (n.getAttribute('title') || ''))).toLowerCase();
        if (/remove|delete|hapus|close|tutup|×|✕/.test(label)) return true;
        var text = (n.textContent || '').trim().toLowerCase();
        if (text.length <= 24 && /remove|delete|hapus|close|tutup|×|✕/.test(text)) return true;
        // Tombol kecil tanpa label di titik tap = hapus; jangan rebut.
        if (r && r.width <= 44 && r.height <= 44 &&
            (x === undefined || (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom))) return true;
      }
      return false;
    }
    // Tombol hapus nyata: button aria-label "Remove attachment" 20x20
    // di pojok kanan atas thumbnail. Tap di rect-nya = hapus, bukan crop.
    function pointOnRemove(x, y){
      var btns = document.querySelectorAll('button,[role="button"]');
      for (var i = 0; i < btns.length; i++) {
        var label = ((btns[i].getAttribute('aria-label') || '') + ' ' +
          (btns[i].getAttribute('title') || '')).toLowerCase();
        if (!/remove|delete|hapus/.test(label)) continue;
        var r = btns[i].getBoundingClientRect();
        if (r.width <= 64 && r.height <= 64 &&
            x >= r.left - 4 && x <= r.right + 4 && y >= r.top - 4 && y <= r.bottom + 4) return true;
      }
      return false;
    }
    // Klik nyata mengenai div composer di atas <img>, jadi
    // e.target.closest('img') kosong. Cari thumbnail dari titik klik.
    function thumbAtPoint(x, y, target){
      if (pointOnRemove(x, y)) return null;
      if (isRemoveTarget(target, x, y)) return null;
      var list = thumbs();
      for (var i = 0; i < list.length; i++) {
        var r = list[i].getBoundingClientRect();
        if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return list[i];
      }
      var img = target && target.closest ? target.closest('img') : null;
      return isThumb(img) ? img : null;
    }
    function b64(buf){
      var bytes = new Uint8Array(buf), out = '', chunk = 0x8000;
      for (var i = 0; i < bytes.length; i += chunk) {
        out += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
      }
      return btoa(out);
    }
    var lastCropAt = 0, downAt = null;
    function openCrop(img, index){
      var now = Date.now();
      if (now - lastCropAt < 1200) return;
      lastCropAt = now;
      // Perkecil dulu lewat canvas (maks sisi 2048, sama dengan batas
      // hasil crop): screenshot PNG asli bisa beberapa MB dan payload
      // base64 sebesar itu bisa gagal diam-diam lewat bridge native,
      // sehingga dialog crop tidak pernah muncul.
      try {
        if (img.tagName === 'IMG' && (img.naturalWidth || img.width)) {
          var nw = img.naturalWidth || img.width, nh = img.naturalHeight || img.height;
          var scale = Math.min(1, 2048 / Math.max(nw, nh));
          var c = document.createElement('canvas');
          c.width = Math.max(1, Math.round(nw * scale));
          c.height = Math.max(1, Math.round(nh * scale));
          c.getContext('2d').drawImage(img, 0, 0, c.width, c.height);
          var data = c.toDataURL('image/jpeg', 0.92).split(',')[1];
          if (data && send({t:'cropImage', index:index, mime:'image/jpeg', data:data})) return;
        }
      } catch(e) {}
      var src = srcOf(img);
      fetch(src).then(function(r){ return r.blob(); }).then(function(blob){
        if (!blob || (blob.type && blob.type.indexOf('image/') !== 0)) throw new Error('bukan gambar');
        return blob.arrayBuffer().then(function(buf){
          send({t:'cropImage', index:index, mime:blob.type || 'image/jpeg', data:b64(buf)});
        });
      }).catch(function(){ send({t:'toast', text:'Gagal membaca gambar untuk crop.'}); });
    }
    // Dipanggil native dari sentuhan asli di WebView (chat utama maupun
    // browser kerja). Jalur ini tidak bergantung listener halaman yang
    // mungkin tidak terpasang/tertelan SPA: native menyuntik ulang
    // pendeteksi bila hook ini belum ada, lalu memanggilnya langsung.
    window.__mhCropTapAt = function(x, y){
      try {
        lastGestureAt = Date.now();
        var target = document.elementFromPoint ? document.elementFromPoint(x, y) : null;
        var img = thumbAtPoint(x, y, target);
        if (!img) return 'no_thumb';
        var index = thumbs().indexOf(img);
        if (index < 0) return 'no_thumb';
        openCrop(img, index);
        return 'opened';
      } catch(e) { return 'error'; }
    };
    function handleTap(e){
      try {
        if (!e.isTrusted) return;
        var img = thumbAtPoint(e.clientX, e.clientY, e.target);
        if (!img) return;
        var index = thumbs().indexOf(img);
        if (index < 0) return;
        e.preventDefault(); e.stopPropagation();
        openCrop(img, index);
      } catch(err) {}
    }
    document.addEventListener('click', handleTap, true);
    // Halaman bisa menelan click pada composer; pointerup tap singkat
    // tanpa geser tetap membuka crop (dedupe di openCrop).
    document.addEventListener('pointerdown', function(e){
      if (e.isTrusted) downAt = { x: e.clientX, y: e.clientY, t: Date.now() };
    }, true);
    document.addEventListener('pointerup', function(e){
      if (!e.isTrusted || !downAt) return;
      var moved = Math.abs(e.clientX - downAt.x) + Math.abs(e.clientY - downAt.y);
      var held = Date.now() - downAt.t;
      downAt = null;
      if (moved > 24 || held > 800) return;
      handleTap(e);
    }, true);
    function findFileInput(){
      var inputs = Array.prototype.slice.call(document.querySelectorAll('input[type="file"]'));
      for (var i = 0; i < inputs.length; i++) {
        var acc = (inputs[i].getAttribute('accept') || '').toLowerCase();
        if (!acc || acc.indexOf('image') >= 0 || acc.indexOf('*/*') >= 0) return inputs[i];
      }
      return inputs[0] || null;
    }
    function findRemove(img){
      var n = img;
      for (var i = 0; i < 6 && n; i++, n = n.parentElement) {
        if (!n.querySelectorAll) continue;
        var btns = n.querySelectorAll('button,[role="button"]');
        for (var j = 0; j < btns.length; j++) {
          var label = ((btns[j].getAttribute('aria-label') || '') + ' ' +
            (btns[j].getAttribute('title') || '') + ' ' + (btns[j].textContent || '')).toLowerCase();
          if (/remove|delete|hapus|close|tutup|×|✕/.test(label)) return btns[j];
        }
        // Jangan naik sampai composer utuh: tombol kirim bukan tombol hapus.
        if (n.querySelector && n.querySelector('textarea,[contenteditable="true"]')) break;
      }
      return null;
    }
    // Dipanggil native setelah crop selesai. Gagal aman: input file dan
    // tombol hapus dicek DULU sebelum lampiran asli disentuh, jadi bila
    // layout berubah lampiran asli tetap utuh dan tidak ada duplikat.
    window.__mhReplaceAttachment = function(index, dataB64, mime, name){
      try {
        var list = thumbs();
        var img = list[index] || list[0];
        if (!img) return 'no_thumb';
        var input = findFileInput();
        if (!input) return 'no_input';
        var remove = findRemove(img);
        if (!remove) return 'no_remove';
        var bin = atob(dataB64), bytes = new Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        var file = new File([bytes], name || 'crop.jpg', {type: mime || 'image/jpeg'});
        remove.click();
        setTimeout(function(){
          try {
            var dt = new DataTransfer();
            dt.items.add(file);
            input.files = dt.files;
            input.dispatchEvent(new Event('input', {bubbles:true}));
            input.dispatchEvent(new Event('change', {bubbles:true}));
          } catch(e) { send({t:'toast', text:'Gagal memasang hasil crop.'}); }
        }, 350);
        return 'ok';
      } catch(e) { return 'error'; }
    };
    // --- Jalur utama crop (deep research 2026-12-24): chip native ---
    // Tap di dalam halaman terbukti tidak andal di HP (listener SPA,
    // overlay composer, payload). Jalur utama sekarang: native menangkap
    // gambar dari onShowFileChooser, menyimpan salinan cache, menampilkan
    // chip crop native di atas WebView. JS di sini hanya: (1) menghitung
    // lampiran thumbnail untuk lifecycle chip, (2) mengganti lampiran
    // dengan urutan terverifikasi 1 -> 0 -> 1 dan memulihkan gambar asli
    // bila pemasangan hasil crop gagal.
    window.__mhAttachmentCount = function(){
      try { return thumbs().length; } catch(e) { return -1; }
    };
    var cropChunks = null;
    window.__mhCropBegin = function(token){
      cropChunks = { token: String(token || ''), parts: [] };
      return 'ok';
    };
    window.__mhCropChunk = function(i, b64){
      if (!cropChunks) return 'no_begin';
      cropChunks.parts[i] = b64;
      return 'ok';
    };
    function fileFromB64(b64, mime, name){
      var bin = atob(b64), bytes = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      return new File([bytes], name || 'crop.jpg', {type: mime || 'image/jpeg'});
    }
    function addFileToInput(input, file){
      var dt = new DataTransfer();
      dt.items.add(file);
      input.files = dt.files;
      input.dispatchEvent(new Event('input', {bubbles:true}));
      input.dispatchEvent(new Event('change', {bubbles:true}));
    }
    function waitThumbCount(target, timeoutMs, cb){
      var started = Date.now();
      (function poll(){
        var n = -1;
        try { n = thumbs().length; } catch(e) {}
        if (n === target) return cb(true);
        if (Date.now() - started > timeoutMs) return cb(false);
        setTimeout(poll, 150);
      })();
    }
    // Urutan terverifikasi: hitung sebelum -> ambil blob asli (untuk
    // pulihkan) -> klik Remove -> tunggu berkurang -> pasang hasil crop
    // (bytes chunked dari native) -> tunggu kembali. Gagal pasang =
    // pasang ulang gambar asli. Hasil dilaporkan ke native via bridge
    // dengan token sekali pakai: ok | restored | failed | intact.
    window.__mhCropRun = function(token, mime, name){
      function report(status){
        try { send({t:'cropReplaceResult', token:String(token || ''), status:status}); } catch(e) {}
      }
      try {
        if (!cropChunks || cropChunks.token !== String(token || '')) { report('failed'); return 'no_chunks'; }
        var b64 = cropChunks.parts.join('');
        cropChunks = null;
        var list = thumbs();
        var img = list[0];
        if (!img) { report('intact'); return 'no_thumb'; }
        var before = list.length;
        var input = findFileInput();
        var remove = findRemove(img);
        if (!input || !remove) { report('intact'); return 'no_input'; }
        var cropFile = fileFromB64(b64, mime, name);
        var src = srcOf(img);
        fetch(src).then(function(r){ return r.blob(); }).then(function(blob){
          var origFile = new File([blob], 'original.jpg',
            {type: (blob && blob.type) || 'image/jpeg'});
          remove.click();
          waitThumbCount(before - 1, 3000, function(removed){
            if (!removed) { report('intact'); return; }
            var added = false;
            try { addFileToInput(input, cropFile); added = true; } catch(e) {}
            waitThumbCount(before, 3000, function(back){
              if (added && back) { report('ok'); return; }
              // Hasil crop gagal terpasang: pulihkan gambar asli agar
              // lampiran tidak hilang.
              try { addFileToInput(input, origFile); } catch(e) {}
              waitThumbCount(before, 3000, function(restored){
                report(restored ? 'restored' : 'failed');
              });
            });
          });
        }).catch(function(){ report('intact'); });
        return 'running';
      } catch(e) { report('failed'); return 'error'; }
    };
    window.__mhCropTest = { isThumb: isThumb, composerOf: composerOf, thumbAtPoint: thumbAtPoint, isRemoveTarget: isRemoveTarget, thumbs: thumbs };
  } catch(e) {}
})();
""".trimIndent()


// Tema mengikuti chat Muse: deteksi terang/gelap dari halaman chat slot
// ini (kelas dark, color-scheme, luminansi latar). Gagal deteksi =
// tidak kirim apa-apa, native fallback tema sistem.
private val THEME_JS = """
(function(){
  try {
    if (window.__mhTheme) { if (window.__mhThemeCheck) window.__mhThemeCheck(); return; }
    window.__mhTheme = true;
    var last = null;
    function lum(rgb){
      var m = /rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/.exec(rgb || '');
      if (!m) return null;
      if (m[4] !== undefined && parseFloat(m[4]) < 0.5) return null;
      return (0.2126*m[1] + 0.7152*m[2] + 0.0722*m[3]) / 255;
    }
    function bgLum(el){
      for (var j = 0; j < 8 && el; j++, el = el.parentElement) {
        try { var l = lum(getComputedStyle(el).backgroundColor); if (l !== null) return l; } catch(e) {}
      }
      return null;
    }
    function detect(){
      try {
        var html = document.documentElement;
        var attr = ((html.getAttribute && (html.getAttribute('data-theme') || html.getAttribute('data-mode') || '')) + ' ' +
          (document.body && document.body.getAttribute ? (document.body.getAttribute('data-theme') || '') : '')).toLowerCase();
        if (/dark/.test(attr)) return true;
        if (/light/.test(attr)) return false;
        var cls = ((html.className || '') + ' ' + (document.body ? document.body.className : '')).toLowerCase();
        if (/(^|\s|-)dark(\s|-|$)/.test(cls)) return true;
        if (/(^|\s|-)light(\s|-|$)/.test(cls)) return false;
        var meta = document.querySelector('meta[name="theme-color"]');
        if (meta) {
          var c = (meta.getAttribute('content') || '').trim();
          var hm = /^#([0-9a-f]{6})$/i.exec(c);
          if (hm) {
            var n = parseInt(hm[1], 16);
            return (0.2126*((n>>16)&255) + 0.7152*((n>>8)&255) + 0.0722*(n&255)) / 255 < 0.5;
          }
        }
        // Sampling latar di banyak titik tepi/tengah: mayoritas menentukan,
        // jadi bubble pesan terang di chat gelap tidak menipu deteksi.
        var votes = 0, total = 0;
        var pts = [[8,8],[window.innerWidth-8,8],[8,window.innerHeight-8],
          [window.innerWidth-8,window.innerHeight-8],[window.innerWidth/2,8],
          [window.innerWidth/2,window.innerHeight-8],[8,window.innerHeight/2],
          [window.innerWidth-8,window.innerHeight/2]];
        for (var i = 0; i < pts.length; i++) {
          var l = bgLum(document.elementFromPoint(pts[i][0], pts[i][1]));
          if (l !== null) { total++; if (l < 0.5) votes++; }
        }
        if (total >= 3) return votes * 2 > total;
        var els = [document.body, html];
        for (var k = 0; k < els.length; k++) {
          if (!els[k]) continue;
          var l2 = lum(getComputedStyle(els[k]).backgroundColor);
          if (l2 !== null) return l2 < 0.5;
        }
        var cs = getComputedStyle(html).colorScheme || '';
        if (cs.indexOf('dark') >= 0 && cs.indexOf('light') < 0) return true;
        if (cs.indexOf('light') >= 0 && cs.indexOf('dark') < 0) return false;
      } catch(e) {}
      return null;
    }
    function check(){
      var d = detect();
      if (d === null) return;
      // Selalu kirim: native yang memutuskan berubah atau tidak, jadi
      // pindah slot/re-inject tidak kehilangan tema.
      last = d;
      try { MuseToolsNative.postMessage(JSON.stringify({t:'chatTheme', dark:d})); } catch(e){}
      try { MuseToolsBridge.postMessage(JSON.stringify({t:'chatTheme', dark:d})); } catch(e){}
    }
    window.__mhThemeCheck = check;
    window.__mhThemeTest = { detect: detect };
    check();
    setTimeout(check, 800);
    setTimeout(check, 2500);
    setInterval(check, 3000);
    try {
      new MutationObserver(check).observe(document.documentElement,
        { attributes:true, attributeFilter:['class','style','data-theme','data-mode'] });
    } catch(e) {}
  } catch(e) {}
})();
""".trimIndent()

private val BRIDGE_JS = """
(function(){
  if (window.__museHub) return;
  window.__museHub = true;
  function send(o){ try { MuseBridge.postMessage(JSON.stringify(o)); } catch(e){} }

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
  function injectFocusGuard(){ $FOCUS_GUARD_JS }
  injectFocusGuard();
  if (document.head || document.documentElement) injectLayoutFix();
  document.addEventListener('DOMContentLoaded', injectLayoutFix);
  window.addEventListener('load', injectLayoutFix);
})();
""".trimIndent()


private val TOOLS_JS = """
(function(){
  if (window.__museHubTools) return;
  window.__museHubTools = true;
  var lastGestureAt = 0;
  ['pointerdown','touchstart','keydown'].forEach(function(ev){
    document.addEventListener(ev, function(e){ if (e.isTrusted) lastGestureAt = Date.now(); }, true);
  });
  var hasBridge = typeof MuseToolsBridge !== 'undefined' &&
    typeof MuseToolsBridge.postMessage === 'function';
  var hasNative = typeof MuseToolsNative !== 'undefined' &&
    typeof MuseToolsNative.postMessage === 'function';
  function send(o, gesture){
    o.g = gesture === true || (Date.now() - lastGestureAt < 10000);
    // WebMessageListener bisa tidak terdeliver ke iframe sandbox blob:
    // (origin opaque); JavascriptInterface terdeliver ke semua frame.
    // Native tetap memvalidasi origin/gesture sentuhan asli/allowlist.
    if (hasNative) {
      try { MuseToolsNative.postMessage(JSON.stringify(o)); return true; } catch(e){}
    }
    if (!hasBridge) return false;
    try { MuseToolsBridge.postMessage(JSON.stringify(o)); return true; } catch(e){ return false; }
  }
  function b64(buf){
    var bytes = new Uint8Array(buf), out = '', chunk = 0x8000;
    for (var i = 0; i < bytes.length; i += chunk) {
      out += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(out);
  }
  function sendFile(kind, file, title, text, gesture){
    var g = gesture === true || (Date.now() - lastGestureAt < 10000);
    return file.arrayBuffer().then(function(buf){
      send({t:kind, name:file.name || 'file', mime:file.type || 'application/octet-stream',
            data:b64(buf), title:title || '', text:text || ''}, g);
    });
  }
  window.MuseHubTools = {
    openExternal: function(url){
      if (!send({t:'openExternal', url:String(url || '')})) {
        try { window.top.location.href = String(url || ''); }
        catch(e){ location.href = String(url || ''); }
      }
    },
    shareText: function(title, text, url){ send({t:'shareText', title:title || '', text:text || '', url:url || ''}); },
    print: function(){ send({t:'print'}); }
  };
  try {
    if (!hasBridge && !hasNative) throw new Error('no bridge');
    navigator.canShare = function(){ return true; };
    navigator.share = function(data){
      data = data || {};
      if (data.files && data.files.length) return sendFile('shareFile', data.files[0], data.title, data.text);
      send({t:'shareText', title:data.title || '', text:data.text || '', url:data.url || ''});
      return Promise.resolve();
    };
  } catch(e) {}
  try { if (hasBridge || hasNative) window.print = function(){ send({t:'print'}); }; } catch(e) {}
  document.addEventListener('click', function(e){
    var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (!a) return;
    var href = a.href || '';
    var scheme = (href.split(':')[0] || '').toLowerCase();
    if (a.hasAttribute('download') && (scheme === 'blob' || scheme === 'data')) {
      if (!hasBridge && !hasNative) return; // biarkan download listener native menangani
      e.preventDefault();
      fetch(href).then(function(r){ return r.blob(); }).then(function(blob){
        var name = a.getAttribute('download') || 'download';
        return sendFile('saveFile', new File([blob], name, {type:blob.type || 'application/octet-stream'}), '', '', e.isTrusted);
      }).catch(function(){ send({t:'toast', text:'Gagal membaca file untuk diunduh.'}); });
      return;
    }
    if (scheme && ['http','https','blob','data','about','javascript','file','content'].indexOf(scheme) === -1) {
      if (!hasBridge && !hasNative) return; // anchor target=_top -> shouldOverrideUrlLoading
      e.preventDefault();
      send({t:'openExternal', url:href}, e.isTrusted);
    }
  }, true);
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
      else { seen.add(el); }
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

class Acc(val id: Int, var name: String)

object Hub {
    private val lastActivityMap = ConcurrentHashMap<Int, Long>()
    private val sleepingSet = ConcurrentHashMap.newKeySet<Int>()
    val accounts = mutableListOf<Acc>()
    var onProgress: ((Int, Int) -> Unit)? = null
    var onUnread: (() -> Unit)? = null
    var onFileChooser: ((Int, Boolean, ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams?) -> Boolean)? = null
    var onPermissionRequest: ((PermissionRequest) -> Unit)? = null
    var onGeolocationRequest: ((String, GeolocationPermissions.Callback) -> Unit)? = null
    /** URL slot berubah / popup buka-tutup: UI memperbarui tombol "← Chat". */
    var onUrlChanged: ((Int) -> Unit)? = null
    /** User menyentuh halaman browser KERJA agent slot ini (klik/scroll manual). */
    var onUserPageInteraction: ((Int) -> Unit)? = null
    /** Popup browser kerja tap "← Chat": UI kembali ke chat, halaman agent tetap hidup. */
    var onWorkPopupBackToChat: ((Int) -> Unit)? = null
    /** User klik thumbnail gambar di typing box chat: buka crop native.
     *  (accountId, webView chat, bytes gambar, mime, index thumbnail) */
    var onCropImageRequest: ((Int, WebView, ByteArray, String, Int) -> Unit)? = null
    /** Tema chat slot terdeteksi berubah: (accountId, dark). */
    var onChatTheme: ((Int, Boolean) -> Unit)? = null

    /** Suntik ulang pendeteksi tema+crop ke chat slot ini (mis. setelah
     *  pindah slot / halaman selesai dimuat) dan minta cek tema sekarang. */
    fun refreshChatHelpers(accountId: Int) {
        val view = chatViews[accountId]
        val work = workViews[accountId]
        if (view == null && work == null) return
        mainHandler.post {
            try {
                view?.evaluateJavascript(FOCUS_GUARD_JS, null)
                view?.evaluateJavascript(TYPE_TO_FOCUS_JS, null)
                view?.evaluateJavascript(CROP_JS, null)
                view?.evaluateJavascript(THEME_JS, null)
                view?.evaluateJavascript(
                    "window.__mhThemeCheck && window.__mhThemeCheck()", null)
                // Browser kerja yang membuka chat muse.ai juga dapat
                // pendeteksi crop yang sama seperti chat utama.
                work?.evaluateJavascript(CROP_JS, null)
            } catch (_: Exception) { }
        }
    }

    /** Tap asli user di WebView chat/browser kerja: tanya pendeteksi crop
     *  di titik itu. Bila hook belum terpasang di dokumen ini (document-
     *  start terlewat, SPA mengganti dokumen, restore), suntik ulang
     *  lalu coba sekali lagi. Koordinat CSS px. */
    fun handleCropTap(view: WebView, xCss: Float, yCss: Float) {
        val host = try { Uri.parse(view.url ?: "").host?.lowercase() } catch (_: Exception) { null }
        if (!(host == "muse.ai" || host?.endsWith(".muse.ai") == true)) return
        val x = String.format(java.util.Locale.US, "%.1f", xCss)
        val y = String.format(java.util.Locale.US, "%.1f", yCss)
        val call = "window.__mhCropTapAt ? window.__mhCropTapAt($x, $y) : 'no_hook'"
        mainHandler.post {
            try {
                view.evaluateJavascript(call) { v ->
                    if (v?.contains("no_hook") == true) {
                        try {
                            view.evaluateJavascript(CROP_JS) {
                                try { view.evaluateJavascript(call, null) } catch (_: Exception) { }
                            }
                        } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { }
        }
    }
    /** Ketikan pertama dari keyboard fisik saat WebView chat belum fokus
     *  native: teruskan ke composer chat slot ini. Keyboard layar yang
     *  sudah terbuka ditangani listener keydown di halaman. */
    fun typeFirstChar(accountId: Int, text: String) {
        val view = chatViews[accountId] ?: return
        val host = try { Uri.parse(view.url ?: "").host?.lowercase() } catch (_: Exception) { null }
        if (!(host == "muse.ai" || host?.endsWith(".muse.ai") == true)) return
        val quoted = JSONObject.quote(text)
        val call = "window.__mhTypeFirst ? window.__mhTypeFirst($quoted) : 'no_hook'"
        mainHandler.post {
            try {
                view.requestFocus()
                view.evaluateJavascript(call) { v ->
                    if (v?.contains("no_hook") == true) {
                        try {
                            view.evaluateJavascript(FOCUS_GUARD_JS, null)
                            view.evaluateJavascript(TYPE_TO_FOCUS_JS) {
                                try { view.evaluateJavascript(call, null) } catch (_: Exception) { }
                            }
                        } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { }
        }
    }

    /** User kembali ke slot ini sementara keyboard layar masih terbuka:
     *  pulihkan fokus composer agar kursor aktif dan ketikan langsung
     *  masuk, tanpa klik box dulu. Hanya dipanggil native bila keyboard
     *  memang sudah terbuka, jadi tidak memunculkan keyboard sendiri. */
    fun refocusComposer(accountId: Int) {
        val view = chatViews[accountId] ?: return
        val host = try { Uri.parse(view.url ?: "").host?.lowercase() } catch (_: Exception) { null }
        if (!(host == "muse.ai" || host?.endsWith(".muse.ai") == true)) return
        val call = "window.__mhRefocusComposer ? window.__mhRefocusComposer() : 'no_hook'"
        mainHandler.postDelayed({
            try {
                if (view.visibility != View.VISIBLE) return@postDelayed
                view.requestFocus()
                view.evaluateJavascript(call) { v ->
                    if (v?.contains("no_hook") == true) {
                        try {
                            view.evaluateJavascript(FOCUS_GUARD_JS, null)
                            view.evaluateJavascript(TYPE_TO_FOCUS_JS) {
                                try { view.evaluateJavascript(call, null) } catch (_: Exception) { }
                            }
                        } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { }
        }, 120)
    }

    /** Tema chat terakhir per slot (null = belum terdeteksi, fallback sistem). */
    val chatThemes = ConcurrentHashMap<Int, Boolean>()
    /** Akun yang browser kerjanya sedang dilihat user (-1 = sedang di chat). */
    @Volatile var workBrowserVisibleAccountId: Int = -1
    var visibleAccountId: Int = -1
        set(value) {
            if (field != value) {
                field = value
                applyVisibility()
            }
        }

    private val chatViews = mutableMapOf<Int, WebView>()
    // Browser KERJA agent per akun: WebView TERPISAH dari chat, profil
    // WebView yang sama ("akun<id>") supaya sesi/cookies login tetap sama.
    // Halaman agent tetap hidup saat user balik ke chat; perintah agent
    // tidak pernah menavigasi WebView chat pergi.
    private val workViews = mutableMapOf<Int, WebView>()
    // WebView OTAK agen kecil per akun: side-chat muse.ai khusus tugas
    // di profil slot yang sama. Terpisah dari chat utama induk (konteks
    // kecil, chat utama tidak kotor snapshot) dan dari browser kerja
    // (badan). Tidak pernah ditampilkan; jembatan lokal app yang
    // menyerahkan snapshot dan membaca keputusan JSON-nya.
    private val brainViews = mutableMapOf<Int, WebView>()
    private val wrappers = mutableMapOf<Int, MutableContextWrapper>()
    private val activePopups = mutableMapOf<Int, MutableList<Dialog>>()
    // WebView popup chat per akun, urutan sama dengan activePopups.
    private val popupViews = mutableMapOf<Int, MutableList<WebView>>()
    // Popup yang lahir dari browser kerja agent (target popup remote-control).
    private val workPopups = mutableMapOf<Int, MutableList<Dialog>>()
    private val workPopupViews = mutableMapOf<Int, MutableList<WebView>>()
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
    /** Browser kerja Milo (slot 1) memakai UA desktop supaya dashboard
     *  web seperti Shopee Affiliate tidak memaksa pindah ke aplikasi
     *  Android/Play Store. Chat dan slot agent lain tetap UA mobile. */
    private const val WORK_DESKTOP_ACCOUNT_ID = 1
    private const val WORK_DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("hub", Context.MODE_PRIVATE)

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
        accounts.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name))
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
        return "Penangkap notifikasi: $state" +
            "\nNotifikasi API web: ${apiCount[id] ?: 0} kali" +
            "\nTerbaca dari chat/approval: ${domCount[id] ?: 0} kali" +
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

    private fun handleMessage(app: Context, id: Int, data: String?) {
        if (data == null) return
        try {
            val o = JSONObject(data)
            when (o.optString("t")) {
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

    /** True hanya untuk chat muse.ai (bukan halaman login/host lain). */
    fun isMuseChatUrl(url: String?): Boolean {
        val host = try { Uri.parse(url ?: "").host?.lowercase() } catch (e: Exception) { null }
        return host == "muse.ai" || (host?.endsWith(".muse.ai") == true)
    }

    fun currentUrl(id: Int): String? = chatViews[id]?.url

    fun hasPopup(id: Int): Boolean =
        activePopups[id]?.any { it.isShowing } == true ||
            workPopups[id]?.any { it.isShowing } == true

    /**
     * Kembali ke chat muse.ai di slot ini: tutup popup CHAT slot ini dan
     * muat muse.ai bila WebView chat bukan chat. Browser kerja agent dan
     * popup-nya TIDAK disentuh: halaman agent tetap hidup. Sesi login tidak
     * disentuh (cookie/profile tetap), pause agent tidak dilepas di sini.
     */
    fun backToChat(id: Int) {
        dismissPopupsFor(id)
        val w = chatViews[id] ?: return
        if (!isMuseChatUrl(w.url)) w.loadUrl(MUSE_URL)
        onUrlChanged?.invoke(id)
    }

    /** Salinan daftar WebView popup browser kerja akun ini (index 0 = paling lama). */
    fun popupWebViews(id: Int): List<WebView> = workPopupViews[id]?.toList() ?: emptyList()

    /** Tutup popup browser kerja ke-[index] akun ini. False bila index tidak ada. */
    fun closePopup(id: Int, index: Int): Boolean {
        val dialog = workPopups[id]?.getOrNull(index) ?: return false
        return try {
            if (dialog.isShowing) dialog.dismiss()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun workView(id: Int): WebView? = workViews[id]
    fun hasWorkView(id: Int): Boolean = workViews.containsKey(id)

    /**
     * Tutup jendela browser kerja akun [id] saja (chat tetap hidup):
     * popup kerja ditutup, WebView kerja dihancurkan. Perintah agent
     * berikutnya membuatnya ulang lewat ensureWork. Harus di main thread.
     * Mengembalikan false bila memang tidak ada jendela kerja.
     */
    fun closeWorkView(id: Int): Boolean {
        val w = workViews.remove(id) ?: return false
        dismissPopupsFor(id, includeWork = true)
        if (id == workBrowserVisibleAccountId) workBrowserVisibleAccountId = -1
        (w.parent as? ViewGroup)?.removeView(w)
        try { w.stopLoading() } catch (_: Exception) { }
        w.destroy()
        onUrlChanged?.invoke(id)
        return true
    }
    fun workUrl(id: Int): String? = workViews[id]?.url
    fun workTitle(id: Int): String? = workViews[id]?.title

    fun ids(): List<Int> = (chatViews.keys + workViews.keys + brainViews.keys).distinct()

    private fun configureWebViewSettings(w: WebView, id: Int, isWork: Boolean = false) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(w, "akun$id")
        }
        w.settings.userAgentString = if (isWork && id == WORK_DESKTOP_ACCOUNT_ID) {
            WORK_DESKTOP_UA
        } else {
            (w.settings.userAgentString ?: "").replace("; wv", "").replace("Version/4.0 ", "")
        }

        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.databaseEnabled = true
        w.settings.allowFileAccess = false
        w.settings.allowContentAccess = false
        w.settings.setSupportMultipleWindows(true)
        w.settings.javaScriptCanOpenWindowsAutomatically = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.setGeolocationEnabled(true)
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
        configureWebViewSettings(w, id)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = true

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return false
                val uri = req.url
                val scheme = uri.scheme ?: return false
                if (scheme !in INTERNAL_SCHEMES) {
                    openExternal(app, uri, allowAnyIntent = req.hasGesture())
                    return true
                }
                if (scheme != "http" && scheme != "https") return false
                val host = uri.host ?: return false
                val isMuseHost = MUSE_HOSTS.any { host == it || host.endsWith(".$it") }
                if (!isMuseHost && req.hasGesture() && !req.isRedirect) {
                    openExternal(app, uri, allowAnyIntent = true)
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                onUrlChanged?.invoke(id)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                onUrlChanged?.invoke(id)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onUrlChanged?.invoke(id)
                if (view != null) {
                    pushVisibility(view, id)
                    view.evaluateJavascript(LAYOUT_FIX_JS, null)
                    view.evaluateJavascript(FOCUS_GUARD_JS, null)
                    view.evaluateJavascript(TYPE_TO_FOCUS_JS, null)
                    view.evaluateJavascript(COMPOSER_FIX_JS, null)
                    view.evaluateJavascript(CROP_JS, null)
                    view.evaluateJavascript(THEME_JS, null)
                }
            }
        }

        w.webChromeClient = createChromeClient(id, isWork = false)
        attachDownloadListener(w, app, id, isWork = false)
        var chatTapDown: Triple<Float, Float, Long>? = null
        w.setOnTouchListener { view, event ->
            // Sentuhan di CHAT bukan ambil alih browser agent: tidak mem-pause.
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    noteUserGesture()
                    chatTapDown = Triple(event.x, event.y, System.currentTimeMillis())
                }
                MotionEvent.ACTION_UP -> {
                    noteUserGesture()
                    val d = chatTapDown; chatTapDown = null
                    val density = view.resources.displayMetrics.density
                    if (d != null && System.currentTimeMillis() - d.third < 800 &&
                        kotlin.math.abs(event.x - d.first) + kotlin.math.abs(event.y - d.second) < 24 * density &&
                        event.y > view.height - 620 * density
                    ) handleCropTap(w, event.x / density, event.y / density)
                }
                MotionEvent.ACTION_CANCEL -> chatTapDown = null
            }
            false
        }
        try {
            w.addJavascriptInterface(ToolsNativeBridge(app, w), "MuseToolsNative")
        } catch (e: Exception) { }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            try {
                // Tools bridge runs in every frame (including artifact iframes) so
                // external-app links, share, print and blob downloads work anywhere.
                WebViewCompat.addWebMessageListener(w, "MuseToolsBridge", setOf("*", "https://muse.ai", "https://*.muse.ai")) { view, message, sourceOrigin, _, _ ->
                    handleToolsMessage(app, view, message.data, sourceOrigin)
                }
                WebViewCompat.addDocumentStartJavaScript(w, TOOLS_JS, setOf("*", "https://muse.ai", "https://*.muse.ai"))
                // Pendeteksi crop thumbnail sejak document-start agar pasti
                // terpasang walau onPageFinished terlewat (restore SPA);
                // guard __mhCrop mencegah listener ganda.
                WebViewCompat.addDocumentStartJavaScript(
                    w, CROP_JS, setOf("https://muse.ai", "https://*.muse.ai"))
                WebViewCompat.addDocumentStartJavaScript(
                    w, FOCUS_GUARD_JS, setOf("https://muse.ai", "https://*.muse.ai"))
                WebViewCompat.addDocumentStartJavaScript(
                    w, TYPE_TO_FOCUS_JS, setOf("https://muse.ai", "https://*.muse.ai"))
            } catch (e: Exception) { }
            if (captureEnabled(app)) {
                try {
                    val origins = setOf("https://muse.ai", "https://*.muse.ai")
                    WebViewCompat.addWebMessageListener(w, "MuseBridge", origins) { _, message, _, _, _ ->
                        handleMessage(app, id, message.data)
                    }
                    WebViewCompat.addDocumentStartJavaScript(w, BRIDGE_JS, origins)
                    WebViewCompat.addDocumentStartJavaScript(w, DOM_JS, origins)
                } catch (e: Exception) { }
            }
        }
        chatViews[id] = w
        w.loadUrl(MUSE_URL)
        return w
    }

    /**
     * Browser kerja agent untuk akun [id]: WebView terpisah dari chat,
     * profil sama ("akun<id>") jadi sesi/cookies login slot ini berlaku.
     * Dibuat malas saat agent memilih slot kerja; halaman terakhirnya
     * tetap hidup saat user bolak-balik chat <-> browser.
     */
    fun ensureWork(ctx: Context, id: Int): WebView {
        workViews[id]?.let { return it }
        val app = ctx.applicationContext
        val wrapper = getOrCreateWrapper(app, id)
        val w = WebView(wrapper)
        configureWebViewSettings(w, id, isWork = true)
        w.setBackgroundColor(Color.WHITE)
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = true
        w.isFocusable = true
        w.isFocusableInTouchMode = true
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return false
                val uri = req.url
                val scheme = uri.scheme ?: return false
                if (scheme !in INTERNAL_SCHEMES) {
                    openExternal(app, uri, allowAnyIntent = req.hasGesture())
                    return true
                }
                // http/https tetap di browser kerja, termasuk klik user saat
                // menonton: halaman agent tidak kabur ke aplikasi luar.
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                onUrlChanged?.invoke(id)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                onUrlChanged?.invoke(id)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onUrlChanged?.invoke(id)
                // Chat muse.ai di browser kerja: pendeteksi crop sama
                // seperti chat utama (hostname dijaga di dalam CROP_JS).
                view?.evaluateJavascript(CROP_JS, null)
            }
        }
        w.webChromeClient = createChromeClient(id, isWork = true)
        attachDownloadListener(w, app, id, isWork = true)
        var workTapDown: Triple<Float, Float, Long>? = null
        w.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    noteUserGesture()
                    workTapDown = Triple(event.x, event.y, System.currentTimeMillis())
                    // Klik/scroll user di halaman agent = ambil alih = pause.
                    // Hanya saat browser kerja memang sedang dilihat user.
                    if (workBrowserVisibleAccountId == id) onUserPageInteraction?.invoke(id)
                }
                MotionEvent.ACTION_UP -> {
                    noteUserGesture()
                    val d = workTapDown; workTapDown = null
                    val density = view.resources.displayMetrics.density
                    if (workBrowserVisibleAccountId == id && d != null &&
                        System.currentTimeMillis() - d.third < 800 &&
                        kotlin.math.abs(event.x - d.first) + kotlin.math.abs(event.y - d.second) < 24 * density &&
                        event.y > view.height - 620 * density
                    ) handleCropTap(w, event.x / density, event.y / density)
                }
                MotionEvent.ACTION_CANCEL -> workTapDown = null
            }
            false
        }
        w.setOnKeyListener { _, _, event ->
            if (event.action == KeyEvent.ACTION_DOWN && workBrowserVisibleAccountId == id) {
                onUserPageInteraction?.invoke(id)
            }
            false
        }
        try {
            w.addJavascriptInterface(ToolsNativeBridge(app, w), "MuseToolsNative")
        } catch (e: Exception) { }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            try {
                WebViewCompat.addWebMessageListener(w, "MuseToolsBridge", setOf("*", "https://muse.ai", "https://*.muse.ai")) { view, message, sourceOrigin, _, _ ->
                    handleToolsMessage(app, view, message.data, sourceOrigin)
                }
                WebViewCompat.addDocumentStartJavaScript(w, TOOLS_JS, setOf("*", "https://muse.ai", "https://*.muse.ai"))
                WebViewCompat.addDocumentStartJavaScript(
                    w, CROP_JS, setOf("https://muse.ai", "https://*.muse.ai"))
            } catch (e: Exception) { }
        }
        w.visibility = View.GONE
        workViews[id] = w
        w.loadUrl("about:blank")
        return w
    }

    fun brainView(id: Int): WebView? = brainViews[id]
    fun hasBrainView(id: Int): Boolean = brainViews.containsKey(id)

    /**
     * WebView otak agen kecil akun [id]: profil sama ("akun<id>") agar
     * sesi login Muse slot ini berlaku, membuka side-chat baru
     * (/thread/new) khusus tugas. Tidak ditempel ke UI; diukur manual
     * seukuran layar agar DOM/composer muse.ai punya layout nyata.
     * Navigasi keluar host Muse diblokir: otak tidak boleh kabur ke
     * situs lain. Harus di main thread.
     */
    fun ensureBrain(ctx: Context, id: Int): WebView {
        brainViews[id]?.let { return it }
        val app = ctx.applicationContext
        val wrapper = getOrCreateWrapper(app, id)
        val w = WebView(wrapper)
        configureWebViewSettings(w, id)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = false
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return true
                val scheme = uri.scheme ?: return true
                if (scheme != "http" && scheme != "https") return true
                val host = uri.host ?: return true
                val isMuseHost = MUSE_HOSTS.any {
                    host == it || host.endsWith(".$it")
                }
                // Otak hanya boleh di host Muse; tautan luar diblokir,
                // tidak dibuka ke aplikasi lain dari WebView tersembunyi.
                return !isMuseHost
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Tanpa focus guard/type-to-focus/crop/notifikasi chat
                // utama: jembatan otak mengendalikan composer sendiri.
                view?.evaluateJavascript(LAYOUT_FIX_JS, null)
            }
        }
        w.webChromeClient = createChromeClient(id, isWork = false)
        val dm = app.resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(720)
        val height = dm.heightPixels.coerceAtLeast(1280)
        w.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        w.layout(0, 0, width, height)
        w.visibility = View.INVISIBLE
        brainViews[id] = w
        w.loadUrl(MUSE_BRAIN_URL)
        return w
    }

    /** Tempel browser kerja akun [id] ke container UI (di atas chat). */
    fun attachWork(activity: Context, id: Int, parent: ViewGroup): WebView {
        wrappers[id]?.setBaseContext(activity)
        val w = ensureWork(activity, id)
        if (w.parent !== parent) {
            (w.parent as? ViewGroup)?.removeView(w)
            parent.addView(
                w,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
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

    /** Tutup popup chat akun [id]; popup browser kerja hanya bila [includeWork]. */
    private fun dismissPopupsFor(id: Int? = null, includeWork: Boolean = false) {
        val list = if (id != null) {
            popupViews.remove(id)
            val chat = activePopups.remove(id) ?: emptyList()
            if (includeWork) {
                workPopupViews.remove(id)
                chat + (workPopups.remove(id) ?: emptyList())
            } else chat
        } else {
            popupViews.clear(); workPopupViews.clear()
            val all = activePopups.values.flatten() + workPopups.values.flatten()
            activePopups.clear(); workPopups.clear()
            all
        }
        list.forEach { dlg ->
            try { if (dlg.isShowing) dlg.dismiss() } catch (_: Exception) { }
        }
    }

    // Dialog JS native ditangani seketika agar halaman tidak hang:
    // alert dikonfirmasi, confirm/prompt dibatalkan (pilihan aman),
    // beforeunload diizinkan pergi. Pesan browser kerja diteruskan
    // ke snapshot agen kecil berikutnya lewat RemoteControl.
    private fun handleJsDialog(
        id: Int, isWork: Boolean, kind: String,
        message: String?, result: JsResult?
    ): Boolean {
        if (isWork) {
            RemoteControl.onJsDialog(id, kind, message ?: "")
        }
        when (kind) {
            "alert", "beforeunload" -> result?.confirm()
            else -> result?.cancel()
        }
        return true
    }

    private fun createChromeClient(id: Int, isWork: Boolean): WebChromeClient {
        return object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgress?.invoke(id, newProgress)
            }

            override fun onJsAlert(
                view: WebView?, url: String?, message: String?,
                result: JsResult?
            ): Boolean = handleJsDialog(id, isWork, "alert", message, result)

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?,
                result: JsResult?
            ): Boolean =
                handleJsDialog(id, isWork, "confirm", message, result)

            override fun onJsPrompt(
                view: WebView?, url: String?, message: String?,
                defaultValue: String?, result: JsPromptResult?
            ): Boolean =
                handleJsDialog(id, isWork, "prompt", message, result)

            override fun onJsBeforeUnload(
                view: WebView?, url: String?, message: String?,
                result: JsResult?
            ): Boolean = handleJsDialog(
                id, isWork, "beforeunload", message, result)

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val handler = onPermissionRequest
                if (handler != null) {
                    mainHandler.post { handler.invoke(request) }
                } else {
                    request.deny()
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                if (origin == null || callback == null) return
                val handler = onGeolocationRequest
                if (handler != null) mainHandler.post { handler.invoke(origin, callback) }
                else callback.invoke(origin, false, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                return onFileChooser?.invoke(id, isWork, filePathCallback, fileChooserParams) ?: false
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

                val dm = activityCtx.resources.displayMetrics
                val screenH = dm.heightPixels
                val dp = dm.density
                val isDark = (activityCtx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                val barBg = if (isDark) Color.parseColor("#1B1E25") else Color.parseColor("#F3F4F7")
                val barFg = if (isDark) Color.parseColor("#F1F2F4") else Color.parseColor("#14161A")

                val wrapperLayout = LinearLayout(activityCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.WHITE)
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }

                val topBar = LinearLayout(activityCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(barBg)
                    setPadding((12 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
                }
                val popupTitle = TextView(activityCtx).apply {
                    text = "Memuat..."
                    textSize = 13f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(barFg)
                }
                // Host selalu ditampilkan (anti-phishing): judul halaman bisa
                // dipalsukan situs, domain tidak.
                val popupHost = TextView(activityCtx).apply {
                    text = ""
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(barFg)
                    alpha = 0.75f
                }
                fun updatePopupHost(url: String?) {
                    val u = try { Uri.parse(url ?: "") } catch (e: Exception) { null }
                    val host = u?.host
                    popupHost.text = when {
                        host.isNullOrEmpty() -> ""
                        u.scheme == "https" -> "\uD83D\uDD12 $host"
                        else -> "\u26A0 $host"
                    }
                }
                val closeBtn = TextView(activityCtx).apply {
                    text = "\u2190 Chat"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#5B5BD6"))
                    setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                }
                val titleCol = LinearLayout(activityCtx).apply {
                    orientation = LinearLayout.VERTICAL
                }
                titleCol.addView(popupTitle)
                titleCol.addView(popupHost)
                topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                topBar.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                val popupBar = ProgressBar(activityCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (3 * dp).toInt()
                    )
                }

                val popupWeb = WebView(activityCtx).apply {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        WebViewCompat.setProfile(this, "akun$id")
                    }
                    setBackgroundColor(Color.WHITE)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.setGeolocationEnabled(true)
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.userAgentString = if (isWork && id == WORK_DESKTOP_ACCOUNT_ID) {
                        WORK_DESKTOP_UA
                    } else {
                        (settings.userAgentString ?: "").replace("; wv", "").replace("Version/4.0 ", "")
                    }
                    val cm = cookieManagerFor(this)
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_DOWN) {
                            if (!v.hasFocus()) v.requestFocus()
                            // Interaksi di popup browser KERJA = pause agent;
                            // popup chat tidak.
                            if (isWork) onUserPageInteraction?.invoke(id)
                        }
                        false
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                }

                wrapperLayout.addView(topBar)
                wrapperLayout.addView(popupBar)
                wrapperLayout.addView(popupWeb)

                val dialog = Dialog(activityCtx).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    setContentView(wrapperLayout)
                    setCanceledOnTouchOutside(true)
                }
                closeBtn.contentDescription = "Kembali ke chat"
                closeBtn.setOnClickListener {
                    dialog.dismiss()
                    // Popup browser kerja: pulang ke chat, halaman agent
                    // di browser kerja tetap hidup di belakang.
                    if (isWork) onWorkPopupBackToChat?.invoke(id)
                }

                if (isWork) {
                    workPopups.getOrPut(id) { mutableListOf() }.add(dialog)
                    workPopupViews.getOrPut(id) { mutableListOf() }.add(popupWeb)
                } else {
                    activePopups.getOrPut(id) { mutableListOf() }.add(dialog)
                    popupViews.getOrPut(id) { mutableListOf() }.add(popupWeb)
                }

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
                    popupViews[id]?.remove(popupWeb)
                    workPopups[id]?.remove(dialog)
                    workPopupViews[id]?.remove(popupWeb)
                    detachCustomView()
                    popupWeb.onPause()
                    popupWeb.stopLoading()
                    popupWeb.destroy()
                    onUrlChanged?.invoke(id)
                }

                popupWeb.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        val uri = request?.url ?: return false
                        val scheme = uri.scheme?.lowercase() ?: return false
                        if (scheme !in INTERNAL_SCHEMES) {
                            openExternal(activityCtx.applicationContext, uri,
                                allowAnyIntent = request.hasGesture())
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(v, url, favicon)
                        updatePopupHost(url)
                        onUrlChanged?.invoke(id)
                    }

                    override fun onPageFinished(v: WebView?, url: String?) {
                        super.onPageFinished(v, url)
                        updatePopupHost(url ?: v?.url)
                        onUrlChanged?.invoke(id)
                        val title = v?.title?.takeIf { it.isNotBlank() } ?: Uri.parse(url ?: "").host ?: ""
                        if (title.isNotBlank()) popupTitle.text = title
                    }
                }
                popupWeb.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(v: WebView?, newProgress: Int) {
                        popupBar.progress = newProgress
                        popupBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    }

                    override fun onReceivedTitle(v: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) popupTitle.text = title
                    }

                    override fun onJsAlert(
                        view: WebView?, url: String?, message: String?,
                        result: JsResult?
                    ): Boolean =
                        handleJsDialog(id, isWork, "alert", message, result)

                    override fun onJsConfirm(
                        view: WebView?, url: String?, message: String?,
                        result: JsResult?
                    ): Boolean =
                        handleJsDialog(id, isWork, "confirm", message, result)

                    override fun onJsPrompt(
                        view: WebView?, url: String?, message: String?,
                        defaultValue: String?, result: JsPromptResult?
                    ): Boolean =
                        handleJsDialog(id, isWork, "prompt", message, result)

                    override fun onJsBeforeUnload(
                        view: WebView?, url: String?, message: String?,
                        result: JsResult?
                    ): Boolean = handleJsDialog(
                        id, isWork, "beforeunload", message, result)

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

                    override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                        if (origin == null || callback == null) return
                        val handler = onGeolocationRequest
                        if (handler != null) mainHandler.post { handler.invoke(origin, callback) }
                        else callback.invoke(origin, false, false)
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        return onFileChooser?.invoke(id, isWork, filePathCallback, fileChooserParams) ?: false
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        attachCustomView(activityCtx, view, callback)
                    }

                    override fun onHideCustomView() {
                        detachCustomView()
                    }
                }
                attachDownloadListener(popupWeb, activityCtx.applicationContext, id, isWork)

                dialog.show()
                onUrlChanged?.invoke(id)
                dialog.window?.let { win ->
                    win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    win.clearFlags(
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                    )
                    win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    win.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (screenH * 0.88).toInt()
                    )
                }
                popupWeb.requestFocus()

                transport.webView = popupWeb
                resultMsg.sendToTarget()
                return true
            }
        }
    }
    fun attach(activity: Context, id: Int, parent: ViewGroup) {
        wrappers[id]?.setBaseContext(activity)
        val w = chatViews[id]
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
        workViews.values.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        brainViews.values.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        workBrowserVisibleAccountId = -1
        wrappers.values.forEach { it.setBaseContext(app.applicationContext) }
    }

    fun touchActivity(id: Int) {
        lastActivityMap[id] = System.currentTimeMillis()
        wakeAccount(id)
    }

    /**
     * Bangunkan chat slot [id] dari auto-sleep TANPA mencatatnya
     * sebagai aktivitas user. Memasang semua slot (mode semua akun
     * aktif) tidak boleh membuat semuanya "busy" 15 menit, kalau
     * tidak mematikan switch tidak pernah membersihkan slot lain.
     */
    fun wakeAccount(id: Int) {
        if (sleepingSet.remove(id)) {
            mainHandler.post {
                chatViews[id]?.onResume()
                chatViews[id]?.resumeTimers()
            }
        }
    }

    /** Activity kembali ke depan dan me-resume semua view: tidak ada yang tidur. */
    fun markAllAwake() {
        sleepingSet.clear()
    }

    fun isAccountBusy(id: Int): Boolean {
        val last = lastActivityMap[id] ?: return false
        return (System.currentTimeMillis() - last) < 15 * 60 * 1000L
    }

    fun trimMemoryNow() {
        mainHandler.post {
            chatViews.values.forEach { it.clearCache(false) }
            System.gc()
        }
    }

    fun checkAutoSleep(activeId: Int, keepAllActive: Boolean) {
        val now = System.currentTimeMillis()
        chatViews.forEach { (id, wv) ->
            if (id != activeId) {
                // Mode semua akun aktif: tidur setelah nganggur 15 menit.
                // Switch OFF: hanya akun terpilih yang aktif, chat slot
                // lain langsung tidur (yang benar-benar tidak dipakai
                // sudah dihancurkan MainActivity saat switch dimatikan;
                // yang masih dipakai agent chat-nya saja yang di-pause,
                // browser kerja/otak agen kecil tidak disentuh).
                val last = lastActivityMap[id] ?: now
                val due = !keepAllActive || now - last >= 15 * 60 * 1000L
                if (due && sleepingSet.add(id)) {
                    mainHandler.post {
                        wv.clearCache(false)
                        wv.onPause()
                    }
                }
            }
        }
    }

    fun destroy(id: Int) {
        dismissPopupsFor(id, includeWork = true)
        if (id == visibleAccountId) detachCustomView()
        if (id == workBrowserVisibleAccountId) workBrowserVisibleAccountId = -1
        wrappers.remove(id)
        titleSeen.remove(id)
        lastActivityMap.remove(id)
        sleepingSet.remove(id)
        chatViews.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        workViews.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        brainViews.remove(id)?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }

    /** Tick berkala chat. [onlyId] null = semua slot (mode semua akun
     *  aktif); selain itu hanya slot terpilih, slot lain tidak
     *  dijalankan diam-diam saat switch OFF. */
    fun tickAll(onlyId: Int? = null) {
        chatViews.forEach { (id, wv) ->
            if ((onlyId == null || id == onlyId) && id !in sleepingSet) {
                wv.evaluateJavascript("window.__museTick && window.__museTick()", null)
            }
        }
    }

    fun destroyAll() {
        ids().forEach { destroy(it) }
    }

    private fun toast(app: Context, text: String) {
        mainHandler.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
    }

    private val EXTERNAL_SCHEME_ALLOWLIST = setOf("rawbt", "tel", "sms", "smsto", "mailto", "market", "geo")

    private fun openExternal(app: Context, uri: Uri, allowAnyIntent: Boolean = false): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (!allowAnyIntent && scheme != "intent" && scheme !in EXTERNAL_SCHEME_ALLOWLIST) {
            toast(app, "Tautan aplikasi ini diblokir demi keamanan ($scheme).")
            return false
        }
        var intent: Intent? = null
        try {
            val built = if (scheme == "intent") {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                    // Never let a web page name an arbitrary component/selector.
                    component = null
                    selector = null
                    // Links like intent:base64,...#Intent;scheme=rawbt;... carry
                    // no action; a null action never matches an ACTION_VIEW
                    // intent-filter (e.g. RawBT), so default to VIEW.
                    if (action.isNullOrEmpty()) action = Intent.ACTION_VIEW
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    if (data?.scheme == "rawbt" && `package`.isNullOrEmpty()) {
                        setPackage("ru.a402d.rawbtprinter")
                    }
                    if (!allowAnyIntent && `package` != "ru.a402d.rawbtprinter") {
                        throw SecurityException("intent package tidak diizinkan")
                    }
                }
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            intent = built
            built.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(built)
            return true
        } catch (e: ActivityNotFoundException) {
            // Some apps (e.g. RawBT) declare ACTION_VIEW + DEFAULT only, so an
            // intent carrying CATEGORY_BROWSABLE does not match their filter.
            // Retry once without it; component/selector stay null.
            val retry = intent
            if (retry != null && retry.hasCategory(Intent.CATEGORY_BROWSABLE)) {
                try {
                    retry.removeCategory(Intent.CATEGORY_BROWSABLE)
                    app.startActivity(retry)
                    return true
                } catch (_: ActivityNotFoundException) {
                    // fall through to fallback URL / toast below
                }
            }
            val fallback = try {
                if (scheme == "intent") {
                    Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url")
                } else null
            } catch (_: Exception) { null }
            if (!fallback.isNullOrEmpty()) {
                return openExternal(app, Uri.parse(fallback), allowAnyIntent)
            }
            toast(app, "Tidak ada aplikasi di HP untuk membuka tautan ini ($scheme).")
        } catch (e: Exception) {
            toast(app, "Gagal membuka aplikasi tujuan: ${e.message ?: scheme}")
        }
        return false
    }


    // ------------------------------------------------- jembatan file: unduhan
    // Catatan unduhan per akun (klik di halaman maupun perintah agent),
    // supaya agent bisa melaporkan nama/ukuran/status unduhannya sendiri.
    // Status http/https dibaca langsung dari DownloadManager saat ditanya.
    data class DownloadRecord(
        val downloadId: Long, val accountId: Int, val work: Boolean,
        val fileName: String, val mime: String, val source: String,
        val startedAtMs: Long, @Volatile var status: String,
        @Volatile var bytes: Long = -1, @Volatile var totalBytes: Long = -1
    )

    private val downloadRecords = java.util.Collections.synchronizedList(mutableListOf<DownloadRecord>())
    private val syntheticDownloadId = java.util.concurrent.atomic.AtomicLong(-1)

    private fun recordDownload(rec: DownloadRecord): DownloadRecord {
        synchronized(downloadRecords) {
            downloadRecords.add(rec)
            while (downloadRecords.size > 100) downloadRecords.removeAt(0)
        }
        return rec
    }

    /** Unduhan terakhir akun ini (terbaru dulu), status DM disegarkan. */
    fun downloadsFor(ctx: Context, accountId: Int, workOnly: Boolean = true): List<DownloadRecord> {
        val list = synchronized(downloadRecords) {
            downloadRecords.filter { it.accountId == accountId && (!workOnly || it.work) }
                .takeLast(20).reversed()
        }
        list.forEach { refreshDownload(ctx, it) }
        return list
    }

    fun downloadRecord(ctx: Context, downloadId: Long): DownloadRecord? {
        val rec = synchronized(downloadRecords) {
            downloadRecords.firstOrNull { it.downloadId == downloadId }
        } ?: return null
        refreshDownload(ctx, rec)
        return rec
    }

    private fun refreshDownload(ctx: Context, rec: DownloadRecord) {
        if (rec.downloadId < 0) return // data:/blob: sudah final saat dicatat
        try {
            val dm = ctx.applicationContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.query(DownloadManager.Query().setFilterById(rec.downloadId))?.use { c ->
                if (!c.moveToFirst()) { rec.status = "unknown"; return }
                val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                rec.status = when (st) {
                    DownloadManager.STATUS_PENDING -> "pending"
                    DownloadManager.STATUS_RUNNING -> "running"
                    DownloadManager.STATUS_PAUSED -> "paused"
                    DownloadManager.STATUS_SUCCESSFUL -> "successful"
                    DownloadManager.STATUS_FAILED -> "failed"
                    else -> "unknown"
                }
                rec.bytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                rec.totalBytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            }
        } catch (_: Exception) { }
    }

    /**
     * Mulai unduhan http/https ke folder Downloads memakai cookies + UA
     * browser kerja akun ini (sesi login slot berlaku). Mengembalikan
     * catatan unduhan; status lanjutannya dibaca via [downloadRecord].
     */
    fun startAgentDownload(
        ctx: Context, accountId: Int, url: String,
        fileNameHint: String?, mimeHint: String?
    ): DownloadRecord {
        val app = ctx.applicationContext
        val view = workViews[accountId]
        val fileName = safeFileName(
            fileNameHint?.takeIf { it.isNotBlank() }
                ?: URLUtil.guessFileName(url, null, mimeHint)
        )
        val req = DownloadManager.Request(Uri.parse(url)).apply {
            if (!mimeHint.isNullOrBlank()) setMimeType(mimeHint)
            val cookies = cookieManagerFor(view).getCookie(url)
            if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
            val ua = view?.settings?.userAgentString
            if (!ua.isNullOrEmpty()) addRequestHeader("User-Agent", ua)
            setTitle(fileName)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = dm.enqueue(req)
        toast(app, "Mengunduh: $fileName")
        return recordDownload(
            DownloadRecord(id, accountId, true, fileName,
                mimeHint ?: "", "agent", System.currentTimeMillis(), "pending")
        )
    }

    private fun attachDownloadListener(webView: WebView, app: Context, accountId: Int, isWork: Boolean) {
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                val uri = Uri.parse(url)
                when (uri.scheme?.lowercase()) {
                    "http", "https" -> {
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                        val req = DownloadManager.Request(uri).apply {
                            setMimeType(mimetype)
                            val cookies = cookieManagerFor(webView).getCookie(url)
                            if (!cookies.isNullOrEmpty()) addRequestHeader("Cookie", cookies)
                            if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
                            setTitle(fileName)
                            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                        }
                        val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                        val dlId = dm.enqueue(req)
                        recordDownload(DownloadRecord(dlId, accountId, isWork,
                            safeFileName(fileName), mimetype ?: "", "click",
                            System.currentTimeMillis(), "pending"))
                        toast(app, "Mengunduh: $fileName")
                    }
                    "data" -> {
                        val comma = url.indexOf(',')
                        if (comma < 0) throw IllegalArgumentException("Data unduhan tidak valid")
                        val meta = url.substring(0, comma)
                        val mime = meta.removePrefix("data:").substringBefore(';')
                            .ifEmpty { mimetype ?: "application/octet-stream" }
                        val bytes = if (meta.contains(";base64")) {
                            Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
                        } else {
                            Uri.decode(url.substring(comma + 1)).toByteArray()
                        }
                        val saved = saveBytes(app, "download", mime, bytes)
                        recordDownload(DownloadRecord(syntheticDownloadId.getAndDecrement(),
                            accountId, isWork, saved.first, mime, "data",
                            System.currentTimeMillis(),
                            if (saved.second) "successful" else "failed",
                            bytes.size.toLong(), bytes.size.toLong()))
                    }
                    "blob" -> {
                        // Blob dibuat di frame artifact; coba ambil dari frame
                        // utama lalu simpan lewat jalur saveFile yang sama.
                        val fileName = safeFileName(
                            URLUtil.guessFileName(url, contentDisposition, mimetype)
                        )
                        val js = "(function(){fetch(" + JSONObject.quote(url) +
                            ").then(function(r){return r.blob();}).then(function(b){" +
                            "return b.arrayBuffer().then(function(buf){" +
                            "var bytes=new Uint8Array(buf),out='',chunk=0x8000;" +
                            "for(var i=0;i<bytes.length;i+=chunk){" +
                            "out+=String.fromCharCode.apply(null,bytes.subarray(i,i+chunk));}" +
                            "MuseToolsNative.postMessage(JSON.stringify({t:'saveFile',g:true," +
                            "name:" + JSONObject.quote(fileName) + ",mime:b.type||'application/octet-stream'," +
                            "data:btoa(out)}));});}).catch(function(){" +
                            "MuseToolsNative.postMessage(JSON.stringify({t:'toast',g:true," +
                            "text:'Gagal mengambil file label untuk disimpan.'}));});})();"
                        mainHandler.post { webView.evaluateJavascript(js, null) }
                    }
                    else -> openExternal(app, uri)
                }
            } catch (e: Exception) {
                toast(app, "Gagal mengunduh: ${e.message ?: url}")
            }
        }
    }

    fun safeFileName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .ifBlank { "download" }

    private fun saveBytes(app: Context, name: String, mime: String, bytes: ByteArray): Pair<String, Boolean> {
        val fileName = safeFileName(name)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = app.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Folder Downloads tidak bisa dibuka")
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("File tidak bisa ditulis")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, fileName).writeBytes(bytes)
            }
            toast(app, "Tersimpan di Downloads: $fileName")
            return fileName to true
        } catch (e: Exception) {
            toast(app, "Gagal menyimpan file: ${e.message ?: fileName}")
            return fileName to false
        }
    }

    private fun shareBytes(app: Context, name: String, mime: String, bytes: ByteArray, title: String, text: String) {
        try {
            val dir = File(app.cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, safeFileName(name)).apply { writeBytes(bytes) }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime.ifEmpty { "application/octet-stream" }
                putExtra(Intent.EXTRA_STREAM, uri)
                if (title.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, title)
                if (text.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(Intent.createChooser(intent, "Bagikan").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            toast(app, "Gagal membagikan file: ${e.message ?: name}")
        }
    }

    @Volatile private var lastUserGestureAt: Long = 0L

    fun noteUserGesture() {
        lastUserGestureAt = System.currentTimeMillis()
    }

    /** Jumlah lampiran thumbnail di typing box (-1 = tidak diketahui /
     *  hook belum terpasang; suntik ulang agar poll berikutnya bisa). */
    fun attachmentCount(webView: WebView, onResult: (Int) -> Unit) {
        mainHandler.post {
            try {
                webView.evaluateJavascript(
                    "window.__mhAttachmentCount ? window.__mhAttachmentCount() : -1"
                ) { v ->
                    val n = v?.trim()?.toIntOrNull() ?: -1
                    if (n < 0) {
                        try { webView.evaluateJavascript(CROP_JS, null) } catch (_: Exception) { }
                    }
                    onResult(n)
                }
            } catch (_: Exception) { onResult(-1) }
        }
    }

    // Callback hasil ganti lampiran crop, dikunci token sekali pakai yang
    // hanya diketahui native + JS yang kita suntik.
    private val cropReplaceCallbacks = ConcurrentHashMap<String, (String) -> Unit>()

    /** Ganti lampiran gambar di typing box dengan hasil crop lewat urutan
     *  terverifikasi di JS (hitung -> Remove -> 0 -> pasang chunked -> 1;
     *  gagal = gambar asli dipulihkan). Hasil: ok | restored | failed |
     *  intact | timeout. */
    fun replaceAttachment(webView: WebView, index: Int, jpeg: ByteArray, onResult: (String) -> Unit) {
        val token = java.util.UUID.randomUUID().toString()
        cropReplaceCallbacks[token] = onResult
        mainHandler.postDelayed({
            cropReplaceCallbacks.remove(token)?.invoke("timeout")
        }, 25_000L)
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val chunks = b64.chunked(180_000)
        fun fail(status: String) {
            cropReplaceCallbacks.remove(token)?.invoke(status)
        }
        fun sendChunks(i: Int) {
            if (i >= chunks.size) {
                val run = "window.__mhCropRun ? " +
                    "window.__mhCropRun('$token', 'image/jpeg', 'crop.jpg') : 'no_hook'"
                try {
                    webView.evaluateJavascript(run) { v ->
                        if (v?.contains("no_hook") == true) fail("intact")
                    }
                } catch (_: Exception) { fail("failed") }
                return
            }
            val js = "window.__mhCropChunk ? window.__mhCropChunk($i, '${chunks[i]}') : 'no_hook'"
            try {
                webView.evaluateJavascript(js) { v ->
                    if (v?.contains("no_hook") == true) fail("intact") else sendChunks(i + 1)
                }
            } catch (_: Exception) { fail("failed") }
        }
        fun begin(retried: Boolean) {
            val js = "window.__mhCropBegin ? window.__mhCropBegin('$token') : 'no_hook'"
            try {
                webView.evaluateJavascript(js) { v ->
                    when {
                        v?.contains("no_hook") == true && !retried -> {
                            try {
                                webView.evaluateJavascript(CROP_JS) { begin(true) }
                            } catch (_: Exception) { fail("intact") }
                        }
                        v?.contains("no_hook") == true -> fail("intact")
                        else -> sendChunks(0)
                    }
                }
            } catch (_: Exception) { fail("failed") }
        }
        mainHandler.post { begin(false) }
    }

    /**
     * Jalur cadangan bridge: JavascriptInterface terdeliver ke semua frame,
     * termasuk iframe artifact sandbox blob: berorigin opaque yang mungkin
     * tidak menerima WebMessageListener/document-start script. Karena situs
     * mana pun bisa memanggilnya, handleToolsMessage memperlakukannya
     * sebagai origin tak tepercaya (allowlist + rate-limit + mime/ukuran)
     * dan gesture diverifikasi dari sentuhan asli di WebView, bukan flag JS.
     */
    class ToolsNativeBridge(private val app: Context, private val webView: WebView) {
        @android.webkit.JavascriptInterface
        fun postMessage(data: String?) {
            // Origin tidak diketahui dari jalur ini: perlakukan opaque.
            handleToolsMessage(app, webView, data, Uri.EMPTY)
        }
    }

    // Rate-limit aksi bridge per origin+aksi (jendela 60 detik).
    private val toolsRate = ConcurrentHashMap<String, ArrayDeque<Long>>()

    private fun toolsRateOk(key: String, maxPerMinute: Int): Boolean {
        val now = System.currentTimeMillis()
        val q = toolsRate.getOrPut(key) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && now - q.first() > 60_000L) q.removeFirst()
            if (q.size >= maxPerMinute) return false
            q.addLast(now)
            return true
        }
    }

    private fun isTrustedToolsOrigin(origin: Uri): Boolean {
        val host = origin.host?.lowercase() ?: return false
        return origin.scheme == "https" && (host == "muse.ai" || host.endsWith(".muse.ai"))
    }

    private fun handleToolsMessage(app: Context, webView: WebView, data: String?, sourceOrigin: Uri) {
        if (data.isNullOrEmpty() || data.length > 40_000_000) return
        // Origin tepercaya: muse.ai + subdomain. Artifact/space Muse jalan
        // di iframe sandbox blob: dengan origin opaque ("null"/kosong), jadi
        // CETAK (RawBT) + SIMPAN dari artifact tidak bisa dibedakan dari
        // iframe sandbox situs lain hanya dari origin. Karena itu aksi untuk
        // origin tak tepercaya dibatasi keras: wajib gesture user asli,
        // openExternal hanya scheme/package allowlist (RawBT dll), saveFile
        // hanya mime dokumen/gambar dengan cap lebih kecil, semua rate-limit.
        // share/print hanya origin tepercaya.
        val trusted = isTrustedToolsOrigin(sourceOrigin)
        val originKey = if (trusted) "muse" else (sourceOrigin.host ?: "opaque")
        try {
            val o = JSONObject(data)
            val action = o.optString("t")
            val gesture = o.optBoolean("g", false) &&
                System.currentTimeMillis() - lastUserGestureAt < 20_000L
            when (action) {
                "openExternal" -> {
                    if (!gesture) {
                        if (toolsRateOk("$originKey|blocked", 3)) {
                            toast(app, "Aksi membuka aplikasi diblokir (tanpa sentuhan user).")
                        }
                        return
                    }
                    if (!toolsRateOk("$originKey|openExternal", 10)) return
                    val url = o.optString("url")
                    if (url.isNotEmpty()) {
                        if (url.contains("rawbt", ignoreCase = true)) {
                            toast(app, "Mengirim label ke RawBT\u2026")
                        }
                        openExternal(app, Uri.parse(url), allowAnyIntent = trusted)
                    }
                }
                "shareText" -> {
                    if (!trusted || !gesture) return
                    if (!toolsRateOk("$originKey|shareText", 6)) return
                    val text = listOf(o.optString("text"), o.optString("url"))
                        .filter { it.isNotEmpty() }.joinToString("\n")
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, o.optString("title"))
                        putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    app.startActivity(Intent.createChooser(intent, "Bagikan").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                "shareFile", "saveFile" -> {
                    if (!gesture) {
                        if (toolsRateOk("$originKey|blocked", 3)) {
                            toast(app, "Aksi simpan/bagikan diblokir (tanpa sentuhan user).")
                        }
                        return
                    }
                    if (action == "shareFile" && !trusted) return
                    if (!toolsRateOk("$originKey|$action", 6)) return
                    val mime = o.optString("mime").lowercase()
                    if (!trusted && !(mime.startsWith("image/") || mime == "application/pdf" ||
                            mime == "text/plain")
                    ) return
                    val bytes = Base64.decode(o.optString("data"), Base64.DEFAULT)
                    val cap = if (trusted) 25_000_000 else 10_000_000
                    if (bytes.size > cap) {
                        toast(app, "File terlalu besar (maksimal ${cap / 1_000_000} MB).")
                        return
                    }
                    if (action == "shareFile") {
                        shareBytes(app, o.optString("name", "file"), o.optString("mime"), bytes,
                            o.optString("title"), o.optString("text"))
                    } else {
                        saveBytes(app, o.optString("name", "download"), o.optString("mime"), bytes)
                    }
                }
                "print" -> {
                    if (!trusted || !gesture) return
                    if (!toolsRateOk("$originKey|print", 4)) return
                    mainHandler.post {
                        try {
                            val pm = app.getSystemService(Context.PRINT_SERVICE) as PrintManager
                            pm.print("MuseHub", webView.createPrintDocumentAdapter("MuseHub"), null)
                        } catch (e: Exception) {
                            toast(app, "Gagal membuka menu cetak: ${e.message ?: ""}")
                        }
                    }
                }
                "cropImage" -> {
                    // Hanya thumbnail typing box chat muse.ai yang diklik
                    // user sendiri (gesture asli wajib), di chat utama
                    // maupun browser kerja yang sedang ditonton user.
                    val pageHost = try { Uri.parse(webView.url ?: "").host?.lowercase() } catch (_: Exception) { null }
                    val chatId = chatViews.entries.firstOrNull { it.value === webView }?.key
                        ?: workViews.entries.firstOrNull { it.value === webView }?.key
                    if (!gesture || chatId == null ||
                        !(pageHost == "muse.ai" || pageHost?.endsWith(".muse.ai") == true)) return
                    if (!toolsRateOk("$originKey|cropImage", 12)) return
                    val mime = o.optString("mime").lowercase()
                    if (!mime.startsWith("image/")) return
                    val bytes = Base64.decode(o.optString("data"), Base64.DEFAULT)
                    if (bytes.isEmpty() || bytes.size > 25_000_000) {
                        toast(app, "Gambar terlalu besar untuk crop.")
                        return
                    }
                    val index = o.optInt("index", 0).coerceAtLeast(0)
                    mainHandler.post { onCropImageRequest?.invoke(chatId, webView, bytes, mime, index) }
                }
                "cropReplaceResult" -> {
                    // Hanya token sekali pakai yang kita buat yang diterima.
                    val token = o.optString("token")
                    val status = o.optString("status", "failed")
                    cropReplaceCallbacks.remove(token)?.let { cb ->
                        mainHandler.post { cb(status) }
                    }
                }
                "chatTheme" -> {
                    val chatId = chatViews.entries.firstOrNull { it.value === webView }?.key
                    if (chatId == null) return
                    if (!toolsRateOk("$originKey|chatTheme", 30)) return
                    val darkTheme = o.optBoolean("dark", false)
                    if (chatThemes[chatId] != darkTheme) {
                        chatThemes[chatId] = darkTheme
                        mainHandler.post { onChatTheme?.invoke(chatId, darkTheme) }
                    }
                }
                "toast" -> {
                    if (!toolsRateOk("$originKey|toast", 6)) return
                    toast(app, o.optString("text").take(200))
                }
            }
        } catch (e: Exception) {
            if (toolsRateOk("$originKey|error", 3)) {
                toast(app, "Perintah tools gagal: ${e.message ?: ""}")
            }
        }
    }

}
