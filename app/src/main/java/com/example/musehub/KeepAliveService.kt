package com.example.musehub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class KeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            val p = getSharedPreferences("hub", MODE_PRIVATE)
            val all = p.getBoolean("all", false)
            // Slot terpilih: yang sedang dilihat, atau terakhir dibuka
            // saat activity di latar (visibleAccountId = -1).
            val wanted = if (Hub.visibleAccountId != -1) Hub.visibleAccountId
                else p.getInt("last", -1)
            val active = if (Hub.accounts.any { it.id == wanted }) wanted
                else Hub.accounts.firstOrNull()?.id ?: -1
            // Switch OFF = hanya akun terpilih yang di-tick/dijaga
            // bangun; chat slot lain tidak jalan diam-diam.
            Hub.tickAll(if (all) null else active)
            Hub.checkAutoSleep(active, all)
            handler.postDelayed(this, 15_000)
        }
    }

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
                Hub.accounts.forEach { acc -> Hub.ensure(this, acc.id) }
            } else {
                val last = p.getInt("last", Hub.accounts.first().id)
                val acc = Hub.accounts.firstOrNull { it.id == last } ?: Hub.accounts.first()
                Hub.ensure(this, acc.id)
            }
        }

        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 15_000)

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tickRunnable)
    }
}