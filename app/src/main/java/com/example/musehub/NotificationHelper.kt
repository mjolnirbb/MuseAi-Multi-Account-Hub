package com.example.musehub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

object NotificationHelper {
    // ID channel baru (v2) karena importance channel lama tidak bisa diubah setelah dibuat.
    private const val CH_MESSAGES = "muse_messages_v2"
    private const val CH_APPROVALS = "muse_approvals_v2"
    private const val OLD_CHANNEL = "muse_notifications"
    private const val ID_BASE = 10_000

    // Pesan biasa dan approval punya ID sendiri per akun, jadi approval tidak tertimpa pesan.
    private fun notifId(accountId: Int, approval: Boolean) =
        ID_BASE + accountId * 2 + if (approval) 1 else 0

    fun initChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel(OLD_CHANNEL)
        nm.createNotificationChannel(
            NotificationChannel(CH_MESSAGES, "Pesan Muse", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Pesan baru dari akun Muse.ai"
                enableVibration(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_APPROVALS, "Persetujuan Muse (Allow / Deny)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Permintaan persetujuan yang menunggu jawabanmu"
                enableVibration(true)
            }
        )
    }

    fun show(
        ctx: Context,
        accountId: Int,
        accountName: String,
        approval: Boolean,
        title: String,
        message: String
    ) {
        val app = ctx.applicationContext
        initChannels(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return

        val intent = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_account_id", accountId)
        }
        val id = notifId(accountId, approval)
        val pi = PendingIntent.getActivity(
            app, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(app, if (approval) CH_APPROVALS else CH_MESSAGES)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("$accountName: $title")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify(id, n)
    }

    // Dipanggil saat pengguna membuka akun tersebut: notifikasinya sudah tidak relevan.
    fun cancelForAccount(ctx: Context, accountId: Int) {
        val nm = ctx.applicationContext.getSystemService(NotificationManager::class.java)
        nm.cancel(notifId(accountId, false))
        nm.cancel(notifId(accountId, true))
    }
}
