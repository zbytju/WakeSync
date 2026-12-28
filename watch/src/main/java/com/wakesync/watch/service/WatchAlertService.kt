package com.wakesync.watch.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.AlarmClock
import androidx.core.app.NotificationCompat
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.WireMessage
import com.wakesync.watch.MainActivity
import com.wakesync.watch.R
import com.wakesync.watch.WakeSyncWatchApp
import com.wakesync.watch.bt.WatchRfcommClient
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.core.WatchKeepAliveChecker
import com.wakesync.watch.core.WatchOffBodyChecker
import com.wakesync.watch.core.WatchVibrationEngine
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.ui.WatchAlertActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Strictly transient foreground service:
 * Runs ONLY during the brief wake-up & vibration window (0 idle foreground service, 0 standby WakeLock).
 * Automatically stops itself on dismiss, snooze, phone stop, skip, or safety timeout.
 */
class WatchAlertService : Service() {

    private lateinit var store: WatchSyncStore
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        store = WatchSyncStore.getInstance(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: run {
            stopSelf()
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_TRIGGER_ALARM -> {
                val alarmId = intent.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val label = intent.getStringExtra(EXTRA_ALARM_LABEL).orEmpty()
                val origMs = intent.getLongExtra(EXTRA_ORIGINAL_ALARM_MS, System.currentTimeMillis())
                val isEarly = intent.getBooleanExtra(EXTRA_IS_EARLY_WAKE, false)
                val isTest = intent.getBooleanExtra(EXTRA_IS_TEST, false)
                val source = intent.getStringExtra(EXTRA_TRIGGER_SOURCE).orEmpty().ifBlank { "闹钟同步" }
                handleTrigger(alarmId, label, origMs, isEarly, isTest, source)
            }

            ACTION_USER_DISMISS -> {
                val silencePhone = intent.getBooleanExtra(EXTRA_SILENCE_PHONE, true)
                handleUserDismiss(silencePhone)
            }

            ACTION_USER_SNOOZE -> {
                val minutes = intent.getIntExtra(EXTRA_SNOOZE_MINUTES, store.config.value.prefs.snoozeMinutes)
                handleUserSnooze(minutes)
            }

            ACTION_STOP_FROM_PHONE -> {
                val alarmId = intent.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val reason = intent.getStringExtra(EXTRA_REASON).orEmpty().ifBlank { "手机端已关闭" }
                handleStopFromPhone(alarmId, reason)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleTrigger(
        alarmId: String,
        label: String,
        originalAlarmMs: Long,
        isEarlyWake: Boolean,
        isTest: Boolean,
        triggerSource: String
    ) {
        // Deduplicate if both local AlarmManager and real-time Phone RFCOMM fire for the same alarm
        val rt = store.runtime.value
        if (rt.isAlerting && !isTest &&
            (rt.activeAlarmId == alarmId || kotlin.math.abs(rt.activeOriginalAlarmMs - originalAlarmMs) <= 10_000L)
        ) {
            return
        }

        promoteForeground("腕醒 · 闹钟准备中", "正在检查佩戴与充电状态")

        serviceScope.launch {
            val cfg = store.config.value
            val charging = WatchBluetoothHelper.isDeviceCharging(this@WatchAlertService)
            val alreadyDismissed = !isTest && store.isAlarmDismissed(alarmId, originalAlarmMs)

            // On-demand single-shot off-body check (0 standby sensor drain!)
            val offWrist: Boolean? = if (!isTest && cfg.prefs.skipWhenOffWrist && !charging && !alreadyDismissed) {
                WatchOffBodyChecker.checkIsOffWristOnce(this@WatchAlertService, timeoutMs = 450L)
            } else {
                null
            }

            val skipReason = AlarmScheduleEngine.evaluateWatchSkipReason(
                isSyncEnabled = cfg.syncEnabled,
                isOffWrist = offWrist,
                isCharging = charging,
                skipWhenOffWrist = cfg.prefs.skipWhenOffWrist,
                skipWhenCharging = cfg.prefs.skipWhenCharging,
                alreadyDismissed = alreadyDismissed,
                isTest = isTest
            )

            if (skipReason != null) {
                store.appendLog("已跳过本次手表震动", "${skipReason.label} · $triggerSource")
                if (!isTest) {
                    store.markAlarmDismissed(alarmId, originalAlarmMs)
                    WatchAlarmScheduler.rescheduleNext(this@WatchAlertService, store)
                }
                stopSelfCleanly()
                return@launch
            }

            startSilentWakeAlert(alarmId, label, originalAlarmMs, isEarlyWake, isTest, triggerSource)
        }
    }

    private fun startSilentWakeAlert(
        alarmId: String,
        label: String,
        originalAlarmMs: Long,
        isEarlyWake: Boolean,
        isTest: Boolean,
        triggerSource: String
    ) {
        val cfg = store.config.value
        val displayTitle = label.ifBlank {
            if (isEarlyWake) "提前静默唤醒" else "起床闹钟"
        }
        val timeHm = AlarmScheduleEngine.formatHm(originalAlarmMs)

        WatchAlarmScheduler.cancelImminentRelay()
        promoteForeground("腕醒 · $timeHm", "$displayTitle · 纯震动中")

        val sleepNote = WatchVibrationEngine.prepareSilentSleepWake(this)
        store.updateRuntime {
            it.copy(
                isAlerting = true,
                activeAlarmId = alarmId,
                activeAlarmLabel = displayTitle,
                activeOriginalAlarmMs = originalAlarmMs,
                activeIsEarlyWake = isEarlyWake,
                activeIsTest = isTest,
                lastSleepModeProbe = sleepNote
            )
        }
        store.appendLog("触发纯震动唤醒 ($timeHm)", "$triggerSource · $sleepNote")

        WatchVibrationEngine.startVibration(
            context = this,
            mode = cfg.prefs.vibrationMode,
            autoStopSec = cfg.prefs.autoStopSec
        ) {
            store.appendLog("震动超时自动停止", "防无人操作耗电")
            finishAlert(markDismissed = !isTest, restoreSleepMode = false)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOff = pm?.isInteractive == false
        val keepNativeForSleep = WatchVibrationEngine.keepNativeClockVibratingForSleepMode

        val alertIntent = Intent(this, WatchAlertActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_ALARM_LABEL, displayTitle)
            putExtra(EXTRA_ORIGINAL_ALARM_MS, originalAlarmMs)
            putExtra(EXTRA_IS_EARLY_WAKE, isEarlyWake)
            putExtra(EXTRA_IS_TEST, isTest)
        }

        val usedSystemTimer = if ((screenOff || keepNativeForSleep) && cfg.enableSystemTimerWake) {
            triggerSystemTimerWake("$timeHm $displayTitle")
        } else {
            false
        }

        if (usedSystemTimer) {
            val a11yReady = WatchKeepAliveChecker.isClockDismissAccessibilityEnabled(this)
            pendingAlertIntent = alertIntent
            pendingClockDismissUntilMs = if (keepNativeForSleep) {
                // Keep watching native clock dismissal while it vibrates in locked Sleep Mode
                System.currentTimeMillis() + cfg.prefs.autoStopSec * 1000L
            } else {
                System.currentTimeMillis() + 6_500L
            }

            if (!keepNativeForSleep) {
                serviceScope.launch {
                    val deadline = System.currentTimeMillis() + 4_500L
                    while (System.currentTimeMillis() < deadline && store.runtime.value.isAlerting) {
                        if (pendingClockDismissUntilMs == 0L) return@launch
                        if (pm?.isInteractive == true) {
                            if (a11yReady) {
                                val a11yDeadline = System.currentTimeMillis() + 900L
                                while (System.currentTimeMillis() < a11yDeadline && pendingClockDismissUntilMs > 0L) {
                                    delay(80L)
                                }
                            } else {
                                delay(300L)
                            }
                            break
                        }
                        delay(200L)
                    }
                    if (store.runtime.value.isAlerting && pendingAlertIntent != null) {
                        val fallback = pendingAlertIntent
                        pendingAlertIntent = null
                        runCatching { if (fallback != null) startActivity(fallback) }
                    }
                }
            }
        } else {
            runCatching { startActivity(alertIntent) }
            serviceScope.launch {
                delay(700L)
                if (store.runtime.value.isAlerting) {
                    runCatching { startActivity(alertIntent) }
                }
            }
        }
    }

    private fun triggerSystemTimerWake(message: String): Boolean {
        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, 1)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            putExtra(AlarmClock.EXTRA_MESSAGE, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        if (timerIntent.resolveActivity(packageManager) == null) return false
        return runCatching {
            startActivity(timerIntent)
            true
        }.getOrDefault(false)
    }

    private fun handleUserDismiss(silencePhone: Boolean) {
        val rt = store.runtime.value
        val alarmId = rt.activeAlarmId
        val origMs = rt.activeOriginalAlarmMs
        val isTest = rt.activeIsTest

        finishAlert(markDismissed = !isTest, restoreSleepMode = false)

        if (!isTest && alarmId.isNotBlank()) {
            val modeText = if (silencePhone) "并联动手机静音/关闭" else "保留手机兜底"
            store.appendLog("手表已关闭闹钟", modeText)
            serviceScope.launch {
                val ack = WatchRfcommClient.sendToPhone(
                    this@WatchAlertService,
                    store,
                    WireMessage.RemoteDismiss(
                        seq = seqGen.incrementAndGet(),
                        alarmId = alarmId,
                        originalAlarmAtMs = origMs,
                        silencePhone = silencePhone
                    )
                )
                if (ack?.ok == true) {
                    store.appendLog("手机端已确认响应", ack.detail)
                }
            }
        } else if (isTest) {
            store.appendLog("已关闭测试震动")
        }
    }

    private fun handleUserSnooze(minutes: Int) {
        val rt = store.runtime.value
        val alarmId = rt.activeAlarmId
        val label = rt.activeAlarmLabel
        val isTest = rt.activeIsTest
        val safeMin = minutes.coerceIn(1, 30)
        val snoozeUntilMs = System.currentTimeMillis() + safeMin * 60_000L

        finishAlert(markDismissed = false, restoreSleepMode = true)

        if (!isTest) {
            store.addSnoozeAlarm(snoozeUntilMs, label)
            WatchAlarmScheduler.rescheduleNext(this, store)
            store.appendLog("已贪睡 $safeMin 分钟", "将于 ${AlarmScheduleEngine.formatHm(snoozeUntilMs)} 再次震动")
            serviceScope.launch {
                WatchRfcommClient.sendToPhone(
                    this@WatchAlertService,
                    store,
                    WireMessage.RemoteSnooze(
                        seq = seqGen.incrementAndGet(),
                        alarmId = alarmId,
                        snoozeMinutes = safeMin,
                        snoozeUntilMs = snoozeUntilMs
                    )
                )
            }
        }
    }

    private fun handleStopFromPhone(alarmId: String, reason: String) {
        val rt = store.runtime.value
        if (alarmId.isNotBlank()) {
            store.markAlarmDismissed(alarmId, rt.activeOriginalAlarmMs)
        }
        finishAlert(markDismissed = true, restoreSleepMode = false)
    }

    private fun finishAlert(markDismissed: Boolean, restoreSleepMode: Boolean) {
        val hadNativeSleepClock = WatchVibrationEngine.keepNativeClockVibratingForSleepMode ||
            WatchVibrationEngine.forceDismissNativeClockNow
        if (hadNativeSleepClock) {
            WatchVibrationEngine.requestForceDismissNativeClock()
            // Keep a brief 3s window AND proactively click btn_over even if no new A11y event arrives
            pendingClockDismissUntilMs = System.currentTimeMillis() + 3_000L
            WatchClockDismissAccessibilityService.dismissActiveNativeClockNow()
        } else {
            pendingClockDismissUntilMs = 0L
        }
        pendingAlertIntent = null
        val rt = store.runtime.value
        if (markDismissed && !rt.activeIsTest) {
            store.markAlarmDismissed(rt.activeAlarmId, rt.activeOriginalAlarmMs)
        }
        WatchVibrationEngine.stopVibration(this, restoreSleepMode = restoreSleepMode)
        store.updateRuntime {
            it.copy(
                isAlerting = false,
                activeAlarmId = "",
                activeAlarmLabel = "",
                activeOriginalAlarmMs = 0L,
                activeIsEarlyWake = false,
                activeIsTest = false
            )
        }
        WatchAlarmScheduler.rescheduleNext(this, store)
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIF_ID_STATUS)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun promoteForeground(title: String, text: String) {
        val openPi = PendingIntent.getActivity(
            this,
            300,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, WakeSyncWatchApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_wakesync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openPi)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID_STATUS, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID_STATUS, notif)
            }
        }.onFailure {
            runCatching { startForeground(NOTIF_ID_STATUS, notif) }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID_STATUS = 6201
        private val seqGen = AtomicLong(1000L)

        const val ACTION_TRIGGER_ALARM = "com.wakesync.watch.SVC_TRIGGER_ALARM"
        const val ACTION_USER_DISMISS = "com.wakesync.watch.SVC_USER_DISMISS"
        const val ACTION_USER_SNOOZE = "com.wakesync.watch.SVC_USER_SNOOZE"
        const val ACTION_STOP_FROM_PHONE = "com.wakesync.watch.SVC_STOP_FROM_PHONE"

        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_ALARM_LABEL = "alarm_label"
        const val EXTRA_ORIGINAL_ALARM_MS = "orig_alarm_ms"
        const val EXTRA_IS_EARLY_WAKE = "is_early_wake"
        const val EXTRA_IS_TEST = "is_test"
        const val EXTRA_TRIGGER_SOURCE = "trigger_source"
        const val EXTRA_SILENCE_PHONE = "silence_phone"
        const val EXTRA_SNOOZE_MINUTES = "snooze_minutes"
        const val EXTRA_REASON = "reason"

        @Volatile
        private var pendingClockDismissUntilMs: Long = 0L

        @Volatile
        private var pendingAlertIntent: Intent? = null

        fun isAwaitingClockDismiss(): Boolean {
            val until = pendingClockDismissUntilMs
            if (until <= 0L) return false
            if (System.currentTimeMillis() > until) {
                pendingClockDismissUntilMs = 0L
                return false
            }
            return true
        }

        fun onSystemTimerDismissedByA11y(context: Context) {
            pendingClockDismissUntilMs = 0L
            val appCtx = context.applicationContext
            val store = WatchSyncStore.getInstance(appCtx)
            WatchVibrationEngine.restoreAlarmStreamMute(appCtx)
            val intent = pendingAlertIntent
            pendingAlertIntent = null
            if (intent != null && store.runtime.value.isAlerting) {
                runCatching { appCtx.startActivity(intent) }
            }
            if (WatchVibrationEngine.isActive()) {
                WatchVibrationEngine.reassertVibration(appCtx)
            }
        }

        fun onNativeSleepTimerDismissedByUser(context: Context) {
            userDismiss(context, silencePhone = true)
        }

        fun triggerAlarm(
            context: Context,
            alarmId: String,
            label: String,
            originalAlarmMs: Long,
            isEarlyWake: Boolean,
            isTest: Boolean,
            triggerSource: String
        ) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, WatchAlertService::class.java).apply {
                action = ACTION_TRIGGER_ALARM
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_ALARM_LABEL, label)
                putExtra(EXTRA_ORIGINAL_ALARM_MS, originalAlarmMs)
                putExtra(EXTRA_IS_EARLY_WAKE, isEarlyWake)
                putExtra(EXTRA_IS_TEST, isTest)
                putExtra(EXTRA_TRIGGER_SOURCE, triggerSource)
            }
            startCompat(appCtx, intent)
        }

        fun userDismiss(context: Context, silencePhone: Boolean) {
            val appCtx = context.applicationContext
            if (WatchVibrationEngine.keepNativeClockVibratingForSleepMode) {
                WatchVibrationEngine.requestForceDismissNativeClock()
                pendingClockDismissUntilMs = System.currentTimeMillis() + 3_000L
                WatchClockDismissAccessibilityService.dismissActiveNativeClockNow()
            }
            WatchVibrationEngine.stopVibration(appCtx, restoreSleepMode = false)
            val intent = Intent(appCtx, WatchAlertService::class.java).apply {
                action = ACTION_USER_DISMISS
                putExtra(EXTRA_SILENCE_PHONE, silencePhone)
            }
            runCatching { appCtx.startService(intent) }
        }

        fun userSnooze(context: Context, minutes: Int) {
            val appCtx = context.applicationContext
            if (WatchVibrationEngine.keepNativeClockVibratingForSleepMode) {
                WatchVibrationEngine.requestForceDismissNativeClock()
                pendingClockDismissUntilMs = System.currentTimeMillis() + 3_000L
                WatchClockDismissAccessibilityService.dismissActiveNativeClockNow()
            }
            WatchVibrationEngine.stopVibration(appCtx, restoreSleepMode = true)
            val intent = Intent(appCtx, WatchAlertService::class.java).apply {
                action = ACTION_USER_SNOOZE
                putExtra(EXTRA_SNOOZE_MINUTES, minutes)
            }
            runCatching { appCtx.startService(intent) }
        }

        fun stopFromPhone(context: Context, alarmId: String, reason: String) {
            val appCtx = context.applicationContext
            if (WatchVibrationEngine.keepNativeClockVibratingForSleepMode) {
                WatchVibrationEngine.requestForceDismissNativeClock()
                pendingClockDismissUntilMs = System.currentTimeMillis() + 3_000L
                WatchClockDismissAccessibilityService.dismissActiveNativeClockNow()
            }
            WatchVibrationEngine.stopVibration(appCtx, restoreSleepMode = false)
            val intent = Intent(appCtx, WatchAlertService::class.java).apply {
                action = ACTION_STOP_FROM_PHONE
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_REASON, reason)
            }
            runCatching { appCtx.startService(intent) }
        }

        private fun startCompat(context: Context, intent: Intent) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                runCatching { context.startService(intent) }
            }
        }
    }
}
