package com.example.musehub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

// Menjaga proses dan halaman akun tetap hidup di latar belakang,
// termasuk setelah aplikasi dibersihkan dari daftar aplikasi terbaru.
// Berjalan hanya setelah pengguna menyetujuinya. Pengaturan HP tetap berlaku:
// Paksa berhenti atau pembatasan latar belakang akan menghentikannya.
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val channelId = "keepalive"
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(channelId, "Muse Hub di latar belakang", NotificationManager.IMPORTANCE_MIN)
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, channelId)
                .setContentTitle("Muse Hub aktif")
                .setContentText("Akun tetap terhubung di latar belakang")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        Hub.load(this)
        val p = getSharedPreferences("hub", MODE_PRIVATE)
        if (Hub.accounts.isNotEmpty()) {
            if (p.getBoolean("all", false)) {
                Hub.accounts.forEach { Hub.ensure(this, it.id) }
            } else {
                val last = p.getInt("last", Hub.accounts.first().id)
                Hub.ensure(this, Hub.accounts.firstOrNull { it.id == last }?.id ?: Hub.accounts.first().id)
            }
        }
        return START_STICKY
    }
}
