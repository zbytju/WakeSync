package com.wakesync.watch.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.watch.MainActivity
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchAlarmReceiver

/**
 * Local backup alarm scheduler on Watch using AlarmManager.setAlarmClock().
 * Zero polling, zero WakeLock; ensures the watch still wakes up locally even if
 * the phone disconnects Bluetooth or runs out of battery overnight.
 */
object WatchAlarmScheduler {

    private const val REQ_LOCAL_ALARM = 6101
    private const val REQ_SHOW_INTENT = 6102

    /**
     * Some watch OEM power managers drop third-party `setAlarmClock()` calls while screen is OFF.
     * When we attempt to arm while screen is off, mark this flag so the next zero-power
     * `ACTION_SCREEN_ON` event automatically re-arms the local backup alarm while interactive.
     */
    @Volatile
    var needsScreenOnReschedule: Boolean = false
        private set

    fun rescheduleNext(context: Context, store: WatchSyncStore) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val cfg = store.config.value
        if (!cfg.syncEnabled) {
            cancelScheduled(appCtx, am)
            needsScreenOnReschedule = false
            store.updateRuntime { it.copy(nextLocalScheduledMs = 0L) }
            return
        }

        val (dismissedIds, dismissedTimes) = store.getDismissedSnapshot()
        val now = System.currentTimeMillis()
        val target = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = store.alarms.value,
            earlyWakeMinutes = cfg.prefs.earlyWakeMinutes,
            nowMs = now,
            dismissedOriginalTimesMs = dismissedTimes,
            dismissedIds = dismissedIds
        )

        if (target == null) {
            cancelScheduled(appCtx, am)
            needsScreenOnReschedule = false
            store.updateRuntime { it.copy(nextLocalScheduledMs = 0L) }
            return
        }

        val fireAtMs = maxOf(target.effectiveTriggerAtMs, now + 1_500L)
        val fireIntent = Intent(appCtx, WatchAlarmReceiver::class.java).apply {
            action = WatchAlarmReceiver.ACTION_LOCAL_ALARM_FIRE
            putExtra(WatchAlarmReceiver.EXTRA_ALARM_ID, target.alarm.id)
            putExtra(WatchAlarmReceiver.EXTRA_ALARM_LABEL, target.alarm.label)
            putExtra(WatchAlarmReceiver.EXTRA_ORIGINAL_ALARM_MS, target.alarm.triggerAtMs)
            putExtra(WatchAlarmReceiver.EXTRA_IS_EARLY_WAKE, target.isEarlyWake)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val operation = PendingIntent.getBroadcast(appCtx, REQ_LOCAL_ALARM, fireIntent, piFlags)

        val showIntent = PendingIntent.getActivity(
            appCtx,
            REQ_SHOW_INTENT,
            Intent(appCtx, MainActivity::class.java),
            piFlags
        )

        val scheduled = runCatching {
            val info = AlarmManager.AlarmClockInfo(fireAtMs, showIntent)
            am.setAlarmClock(info, operation)
            true
        }.getOrElse {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAtMs, operation)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, fireAtMs, operation)
                }
                true
            }.getOrDefault(false)
        }

        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = pm?.isInteractive != false
        val registeredClockMatches = runCatching {
            val nextInfo = am.nextAlarmClock
            nextInfo != null && kotlin.math.abs(nextInfo.triggerTime - fireAtMs) <= 2_000L
        }.getOrDefault(false)

        needsScreenOnReschedule = !screenInteractive || !registeredClockMatches

        store.updateRuntime {
            it.copy(nextLocalScheduledMs = if (scheduled) fireAtMs else 0L)
        }
    }

    fun cancelScheduled(context: Context, alarmManager: AlarmManager? = null) {
        val am = alarmManager ?: (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager) ?: return
        val fireIntent = Intent(context, WatchAlarmReceiver::class.java).apply {
            action = WatchAlarmReceiver.ACTION_LOCAL_ALARM_FIRE
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_LOCAL_ALARM,
            fireIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            runCatching { am.cancel(pi) }
            runCatching { pi.cancel() }
        }
    }
}
