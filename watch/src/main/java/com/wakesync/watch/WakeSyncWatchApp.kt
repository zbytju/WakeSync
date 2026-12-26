package com.wakesync.watch

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class WakeSyncWatchApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        val status = NotificationChannel(
            CHANNEL_STATUS,
            "腕醒后台唤醒状态",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "仅在闹钟震动唤醒期间临时显示，平时不常驻"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        val alert = NotificationChannel(
            CHANNEL_ALERT,
            "腕醒静音闹钟提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "闹钟到点无声震动提醒通道"
            setSound(null, null)
            enableVibration(false)
            setBypassDnd(true)
        }

        nm.createNotificationChannel(status)
        nm.createNotificationChannel(alert)
    }

    companion object {
        const val CHANNEL_STATUS = "wakesync_watch_status"
        const val CHANNEL_ALERT = "wakesync_watch_alert"
    }
}
