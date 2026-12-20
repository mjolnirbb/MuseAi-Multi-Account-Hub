package com.example.musehub

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val REPO_API = "https://api.github.com/repos/mjolnirbb/MuseAi-Multi-Account-Hub/releases/latest"
    private const val CHECK_COOLDOWN_MS = 15 * 60 * 1000L
    /** Saat app kembali ke depan, boleh cek lagi lebih cepat supaya
     *  dialog update tidak tertahan cooldown 15 menit. */
    private const val RESUME_CHECK_COOLDOWN_MS = 60 * 1000L
    private var lastCheckAt = 0L
    private var dismissedVersion: String? = null
    private var isDownloading = false
    private var activeDialog: AlertDialog? = null
    private var activeActivityRef: WeakReference<Activity>? = null
    private var pendingApkFile: File? = null
    private var pendingApkVersion: String? = null

    fun checkInBackground(activity: Activity, force: Boolean = false) {
        if (isDownloading) return
        val now = System.currentTimeMillis()
        val cooldown = if (force) RESUME_CHECK_COOLDOWN_MS else CHECK_COOLDOWN_MS
        if (now - lastCheckAt < cooldown) return
        lastCheckAt = now

        val appCtx = activity.applicationContext
        val ref = WeakReference(activity)

        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(REPO_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "MuseHub-Android")
                }
                if (conn.responseCode != 200) {
                    lastCheckAt = 0L
                    return@Thread
                }

                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val remoteTag = json.optString("tag_name").removePrefix("v").trim()
                val currentVer = appCtx.packageManager
                    .getPackageInfo(appCtx.packageName, 0).versionName ?: "0.0.0"

                if (!isNewerVersion(remoteTag, currentVer)) return@Thread
                if (dismissedVersion == remoteTag) return@Thread

                val assets = json.optJSONArray("assets") ?: return@Thread
                var apkUrl = ""
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                if (apkUrl.isEmpty()) return@Thread

                val act = ref.get() ?: return@Thread
                act.runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    if (activeDialog?.isShowing == true || isDownloading) return@runOnUiThread
                    showUpdateDialog(act, remoteTag, currentVer, apkUrl)
                }
            } catch (_: Exception) {
                lastCheckAt = 0L
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    fun onHostResumed(activity: Activity) {
        val apk = pendingApkFile
        val ver = pendingApkVersion
        if (apk != null && ver != null && apk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
                pendingApkFile = null
                pendingApkVersion = null
                triggerSystemInstall(activity, apk, ver)
                return
            }
        }
        checkInBackground(activity, force = true)
    }

    fun detachActivity(activity: Activity) {
        if (activeActivityRef?.get() === activity) {
            try { activeDialog?.dismiss() } catch (_: Exception) { }
            activeDialog = null
            activeActivityRef = null
        }
    }

    private fun showUpdateDialog(activity: Activity, remoteTag: String, currentVer: String, apkUrl: String) {
        try { activeDialog?.dismiss() } catch (_: Exception) { }
        activeActivityRef = WeakReference(activity)
        val dlg = AlertDialog.Builder(activity)
            .setTitle("Pembaruan tersedia (v$remoteTag)")
            .setMessage("Versi baru v$remoteTag siap dipasang (versi saat ini v$currentVer).\n\nTekan Update untuk mengunduh dan memperbarui aplikasi tanpa menghapus data akun.")
            .setPositiveButton("Update") { _, _ ->
                downloadAndInstall(activity, remoteTag, apkUrl)
            }
            .setNegativeButton("Nanti") { _, _ ->
                dismissedVersion = remoteTag
            }
            .create()
        activeDialog = dlg
        dlg.show()
    }

    private fun downloadAndInstall(activity: Activity, version: String, apkUrl: String) {
        if (isDownloading) return
        isDownloading = true

        val dp = activity.resources.displayMetrics.density
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
        }
        val spinner = ProgressBar(activity).apply { isIndeterminate = true }
        val label = TextView(activity).apply {
            text = "Mengunduh pembaruan v$version..."
            textSize = 14f
            setPadding((16 * dp).toInt(), 0, 0, 0)
        }
        box.addView(spinner, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        box.addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val progressDlg = AlertDialog.Builder(activity)
            .setView(box)
            .setCancelable(false)
            .create()
        activeActivityRef = WeakReference(activity)
        activeDialog = progressDlg
        progressDlg.show()

        val cacheDir = activity.cacheDir
        val ref = WeakReference(activity)
        Thread {
            var dlConn: HttpURLConnection? = null
            var downloadedFile: File? = null
            try {
                val outFile = File(cacheDir, "musehub-update.apk")
                if (outFile.exists()) outFile.delete()

                val tmpFile = File(cacheDir, "musehub-update.apk.tmp")
                if (tmpFile.exists()) tmpFile.delete()

                dlConn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 45000
                }
                if (dlConn.responseCode == 200) {
                    dlConn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (tmpFile.length() >= 100_000L && tmpFile.renameTo(outFile)) {
                        downloadedFile = outFile
                    } else {
                        tmpFile.delete()
                    }
                }
            } catch (_: Exception) {
            } finally {
                dlConn?.disconnect()
            }

            val act = ref.get()
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                act.runOnUiThread {
                    isDownloading = false
                    try { if (progressDlg.isShowing) progressDlg.dismiss() } catch (_: Exception) { }
                    if (activeDialog === progressDlg) activeDialog = null
                    val file = downloadedFile
                    if (file != null) {
                        triggerSystemInstall(act, file, version)
                    } else {
                        lastCheckAt = 0L
                        Toast.makeText(act, "Gagal mengunduh pembaruan. Coba lagi nanti.", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                isDownloading = false
            }
        }.start()
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        // Seri versi naik 1.2 -> 1.3 mulai run ini. Tag release bisa
        // tertinggal satu seri (file workflow tidak selalu bisa diubah
        // lewat API), jadi yang menentukan baru/tidak adalah nomor run
        // di komponen terakhir, bukan seri tag-nya.
        val rRun = remote.substringAfterLast(".").toIntOrNull()
        val lRun = local.substringAfterLast(".").toIntOrNull()
        if (rRun != null && lRun != null && (rRun > 0 || lRun > 0)) return rRun > lRun
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun triggerSystemInstall(activity: Activity, apkFile: File, version: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingApkFile = apkFile
            pendingApkVersion = version
            Toast.makeText(activity, "Izinkan Muse Hub menginstal pembaruan, lalu kembali.", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        Toast.makeText(activity, "Pembaruan v$version siap dipasang", Toast.LENGTH_SHORT).show()
        activity.startActivity(installIntent)
    }
}