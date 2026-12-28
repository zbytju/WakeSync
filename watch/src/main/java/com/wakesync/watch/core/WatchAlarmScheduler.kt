package com.wakesync.watch.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.ImminentRelayAction
import com.wakesync.shared.ScheduledWakeTarget
import com.wakesync.watch.MainActivity
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchAlarmReceiver
import com.wakesync.watch.service.WatchAlertService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Local backup alarm scheduler on Watch using AlarmManager.setAlarmClock().
 * Zero polling, zero WakeLock during normal standby; ensures the watch still wakes up locally
 * even if the phone disconnects Bluetooth or runs out of battery overnight.
 *
 * Also handles dual-chip deep-sleep cold boots: when the watch exits deep sleep silently with
 * screen OFF seconds or minutes before an alarm and the OEM power manager drops `setAlarmClock()`,
 * automatically engages a bounded imminent relay countdown (or fires immediately if slightly late)
 * so the alarm never slips through while the user is asleep.
 */
object WatchAlarmScheduler {

    private const val REQ_LOCAL_ALARM = 6101
    private const val REQ_SHOW_INTENT = 6102
    private const val REQ_LOCAL_ALARM_FALLBACK = 6103

    private val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var relayJob: Job? = null
    private var relayWakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var relayTargetOriginalMs: Long = 0L

    /**
     * Some watch OEM power managers drop third-party `setAlarmClock()` calls while screen is OFF.
     * When we attempt to arm while screen is off, mark this flag so the next zero-power
     * `ACTION_SCREEN_ON` event automatically re-arms the local backup alarm while interactive.
     */
    @Volatile
    var needsScreenOnReschedule: Boolean = false
        private set

    fun rescheduleNext(
        context: Context,
        store: WatchSyncStore,
        reason: String = "",
        allowLateRecovery: Boolean = false
    ) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val cfg = store.config.value
        if (!cfg.syncEnabled) {
            cancelScheduled(appCtx, am)
            cancelImminentRelay()
            needsScreenOnReschedule = false
            store.updateRuntime { it.copy(nextLocalScheduledMs = 0L) }
            return
        }

        val (dismissedIds, dismissedTimes) = store.getDismissedSnapshot()
        val now = System.currentTimeMillis()
        val graceMs = if (allowLateRecovery) {
            AlarmScheduleEngine.BOOT_RECOVERY_GRACE_MS
        } else {
            AlarmScheduleEngine.RECENT_TRIGGER_GRACE_MS
        }
        val target = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = store.alarms.value,
            earlyWakeMinutes = cfg.prefs.earlyWakeMinutes,
            nowMs = now,
            dismissedOriginalTimesMs = dismissedTimes,
            dismissedIds = dismissedIds,
            pastGraceMs = graceMs
        )

        if (target == null) {
            cancelScheduled(appCtx, am)
            cancelImminentRelay()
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
            scheduleExactFallback(am, fireAtMs, operation)
        }

        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = pm?.isInteractive != false
        val registeredClockMatches = runCatching {
            val nextInfo = am.nextAlarmClock
            nextInfo != null && kotlin.math.abs(nextInfo.triggerTime - fireAtMs) <= 2_000L
        }.getOrDefault(false)

        needsScreenOnReschedule = !screenInteractive || !registeredClockMatches

        if (!registeredClockMatches) {
            // Also try exact-while-idle with a separate PendingIntent so it never cancels setAlarmClock
            val fallbackOp = PendingIntent.getBroadcast(appCtx, REQ_LOCAL_ALARM_FALLBACK, fireIntent, piFlags)
            scheduleExactFallback(am, fireAtMs, fallbackOp)
        } else {
            cancelFallbackAlarm(appCtx, am)
        }

        val relayWindowMs = if (allowLateRecovery) {
            AlarmScheduleEngine.BOOT_IMMINENT_RELAY_WINDOW_MS
        } else {
            AlarmScheduleEngine.DEFAULT_IMMINENT_RELAY_WINDOW_MS
        }
        val relayAction = AlarmScheduleEngine.evaluateImminentRelay(
            effectiveTriggerAtMs = target.effectiveTriggerAtMs,
            nowMs = now,
            registeredClockMatches = registeredClockMatches,
            maxRelayWindowMs = relayWindowMs,
            pastGraceMs = graceMs
        )

        when (relayAction) {
            ImminentRelayAction.FIRE_NOW -> {
                cancelImminentRelay()
                val hm = AlarmScheduleEngine.formatHm(target.alarm.triggerAtMs)
                store.appendLog("冷启动检测到已到点闹钟 ($hm)", reason.ifBlank { "立即补响" })
                WatchAlertService.triggerAlarm(
                    context = appCtx,
                    alarmId = target.alarm.id,
                    label = target.alarm.label,
                    originalAlarmMs = target.alarm.triggerAtMs,
                    isEarlyWake = target.isEarlyWake,
                    isTest = false,
                    triggerSource = "手表冷启动补响"
                )
            }

            ImminentRelayAction.RELAY_COUNTDOWN -> {
                armImminentRelay(appCtx, store, target, reason)
            }

            ImminentRelayAction.NONE -> {
                cancelImminentRelay()
            }
        }

        store.updateRuntime {
            it.copy(nextLocalScheduledMs = if (scheduled || relayAction == ImminentRelayAction.RELAY_COUNTDOWN) fireAtMs else 0L)
        }
    }

    @Synchronized
    private fun armImminentRelay(
        context: Context,
        store: WatchSyncStore,
        target: ScheduledWakeTarget,
        reason: String
    ) {
        val now = System.currentTimeMillis()
        val remainingMs = (target.effectiveTriggerAtMs - now).coerceAtLeast(500L)
        if (relayJob?.isActive == true &&
            kotlin.math.abs(relayTargetOriginalMs - target.alarm.triggerAtMs) <= 5_000L
        ) {
            return
        }

        cancelImminentRelay()
        relayTargetOriginalMs = target.alarm.triggerAtMs

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        runCatching {
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WakeSync:ImminentAlarmRelay")
            wl?.setReferenceCounted(false)
            wl?.acquire(remainingMs + 20_000L)
            relayWakeLock = wl
        }

        val hm = AlarmScheduleEngine.formatHm(target.alarm.triggerAtMs)
        val remainSec = (remainingMs / 1000L).coerceAtLeast(1L)
        store.appendLog(
            "息屏定时受限，已启动临近接力 ($hm)",
            "${reason.ifBlank { "冷启动兜底" }} · 剩余 ${remainSec}s"
        )

        relayJob = relayScope.launch {
            try {
                while (isActive) {
                    val left = target.effectiveTriggerAtMs - System.currentTimeMillis()
                    if (left <= 0L) break
                    delay(minOf(left, 5_000L))
                }
                if (!isActive) return@launch
                if (!store.config.value.syncEnabled) return@launch
                if (store.isAlarmDismissed(target.alarm.id, target.alarm.triggerAtMs)) return@launch

                WatchAlertService.triggerAlarm(
                    context = context,
                    alarmId = target.alarm.id,
                    label = target.alarm.label,
                    originalAlarmMs = target.alarm.triggerAtMs,
                    isEarlyWake = target.isEarlyWake,
                    isTest = false,
                    triggerSource = "手表息屏接力兜底"
                )
            } finally {
                releaseRelayWakeLock()
                relayTargetOriginalMs = 0L
            }
        }
    }

    @Synchronized
    fun cancelImminentRelay() {
        relayJob?.cancel()
        relayJob = null
        relayTargetOriginalMs = 0L
        releaseRelayWakeLock()
    }

    @Synchronized
    private fun releaseRelayWakeLock() {
        val wl = relayWakeLock ?: return
        relayWakeLock = null
        runCatching { if (wl.isHeld) wl.release() }
    }

    private fun scheduleExactFallback(am: AlarmManager, fireAtMs: Long, operation: PendingIntent): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAtMs, operation)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, fireAtMs, operation)
            }
            true
        }.getOrDefault(false)
    }

    fun cancelScheduled(context: Context, alarmManager: AlarmManager? = null) {
        cancelImminentRelay()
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
        cancelFallbackAlarm(context, am)
    }

    private fun cancelFallbackAlarm(context: Context, am: AlarmManager) {
        val fireIntent = Intent(context, WatchAlarmReceiver::class.java).apply {
            action = WatchAlarmReceiver.ACTION_LOCAL_ALARM_FIRE
        }
        val pi = PendingIntent.getBroadcast(
            context,
            REQ_LOCAL_ALARM_FALLBACK,
            fireIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            runCatching { am.cancel(pi) }
            runCatching { pi.cancel() }
        }
    }
}
