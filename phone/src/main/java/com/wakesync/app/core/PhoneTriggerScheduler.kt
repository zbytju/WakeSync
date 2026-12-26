package com.wakesync.app.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.service.PhoneAlarmChangeReceiver
import com.wakesync.shared.AlarmScheduleEngine

/**
 * Schedules a zero-polling exact wakeup on the Phone at (nextAlarm - earlyWakeMinutes)
 * so the phone can push a real-time Bluetooth RING_NOW trigger AND open its short-lived
 * PhoneRfcommServer window to receive Watch->Phone RemoteDismiss / RemoteSnooze commands.
 */
object PhoneTriggerScheduler {

    private const val REQ_PHONE_TRIGGER = 7201

    fun scheduleNextRealTimePush(context: Context, store: PhoneSyncStore) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val cfg = store.config.value

        if (!cfg.syncEnabled) {
            cancel(appCtx, am)
            store.updateRuntime { it.copy(nextScheduledPushMs = 0L) }
            return
        }

        val now = System.currentTimeMillis()
        val target = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = store.alarms.value,
            earlyWakeMinutes = cfg.watchPrefs.earlyWakeMinutes,
            nowMs = now
        )

        if (target == null) {
            cancel(appCtx, am)
            store.updateRuntime { it.copy(nextScheduledPushMs = 0L) }
            return
        }

        // Fire 2 seconds ahead of effective time to cover Bluetooth RFCOMM handshake latency
        val fireAt = maxOf(target.effectiveTriggerAtMs - 2_000L, now + 2_000L)
        val intent = Intent(appCtx, PhoneAlarmChangeReceiver::class.java).apply {
            action = PhoneAlarmChangeReceiver.ACTION_TRIGGER_WATCH_NOW
            putExtra(PhoneAlarmChangeReceiver.EXTRA_ALARM_ID, target.alarm.id)
            putExtra(PhoneAlarmChangeReceiver.EXTRA_ALARM_LABEL, target.alarm.label)
            putExtra(PhoneAlarmChangeReceiver.EXTRA_ORIGINAL_ALARM_MS, target.alarm.triggerAtMs)
            putExtra(PhoneAlarmChangeReceiver.EXTRA_EFFECTIVE_TRIGGER_MS, target.effectiveTriggerAtMs)
            putExtra(PhoneAlarmChangeReceiver.EXTRA_IS_EARLY_WAKE, target.isEarlyWake)
        }
        val pi = PendingIntent.getBroadcast(
            appCtx,
            REQ_PHONE_TRIGGER,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, fireAt, pi)
            }
            true
        }.getOrDefault(false)

        store.updateRuntime { it.copy(nextScheduledPushMs = if (ok) fireAt else 0L) }
    }

    fun cancel(context: Context, alarmManager: AlarmManager? = null) {
        val am = alarmManager ?: (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager) ?: return
        val intent = Intent(context, PhoneAlarmChangeReceiver::class.java).apply {
            action = PhoneAlarmChangeReceiver.ACTION_TRIGGER_WATCH_NOW
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_PHONE_TRIGGER,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            runCatching { am.cancel(pi) }
            runCatching { pi.cancel() }
        }
    }
}
