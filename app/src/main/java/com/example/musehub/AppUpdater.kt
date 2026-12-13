package com.example.musehub

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val REPO_API = "https://api.github.com/repos/mjolnirbb/MuseAi-Multi-Account-Hub/releases/latest"
    private const val CHECK_COOLDOWN_MS = 30 * 60 * 1000L
    private var lastCheckAt = 0L

    fun checkInBackground(activity: Activity) {
        val now = System.currentTimeMillis()
        if (now - lastCheckAt < CHECK_COOLDOWN_MS) return
        lastCheckAt = now

        Thread {
            var conn: HttpURLConnection? = null
            var dlConn: HttpURLConnection? = null
            try {
                val oldFile = File(activity.cacheDir, "musehub-update.apk")
                if (oldFile.exists()) oldFile.delete()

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
                val currentVer = activity.packageManager
                    .getPackageInfo(activity.packageName, 0).versionName ?: "0.0.0"

                if (!isNewerVersion(remoteTag, currentVer)) return@Thread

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

                val tmpFile = File(activity.cacheDir, "musehub-update.apk.tmp")
                if (tmpFile.exists()) tmpFile.delete()
                dlConn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 45000
                }
                if (dlConn.responseCode != 200) return@Thread
                dlConn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (tmpFile.length() < 100_000L || !tmpFile.renameTo(oldFile)) {
                    tmpFile.delete()
                    return@Thread
                }

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    triggerSystemInstall(activity, oldFile, remoteTag)
                }
            } catch (_: Exception) {
                lastCheckAt = 0L
            } finally {
                conn?.disconnect()
                dlConn?.disconnect()
            }
        }.start()
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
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
            Toast.makeText(activity, "Izinkan Muse Hub menginstal pembaruan otomatis.", Toast.LENGTH_LONG).show()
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