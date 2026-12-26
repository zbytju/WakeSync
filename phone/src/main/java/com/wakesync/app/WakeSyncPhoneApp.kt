package com.wakesync.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class WakeSyncPhoneApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val status = NotificationChannel(
            CHANNEL_SYNC_STATUS,
            "腕醒闹钟同步服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "闹钟变更同步与响铃联动窗口期间的轻量状态通知"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(status)
    }

    companion object {
        const val CHANNEL_SYNC_STATUS = "wakesync_phone_sync"
    }
}
