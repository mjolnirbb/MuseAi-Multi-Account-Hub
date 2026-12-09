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
    private var checkedThisSession = false

    fun checkInBackground(activity: Activity) {
        if (checkedThisSession) return
        checkedThisSession = true

        Thread {
            try {
                val oldFile = File(activity.cacheDir, "musehub-update.apk")
                if (oldFile.exists()) oldFile.delete()

                val conn = (URL(REPO_API).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "MuseHub-Android")
                }
                if (conn.responseCode != 200) return@Thread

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

                val outFile = File(activity.cacheDir, "musehub-update.apk")
                val dlConn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 45000
                }
                dlConn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }

                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    triggerSystemInstall(activity, outFile, remoteTag)
                }
            } catch (_: Exception) { }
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