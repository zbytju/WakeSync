package com.wakesync.watch.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.data.WatchSyncStore

/**
 * Zero-polling static receiver on Watch:
 * - Reschedules local AlarmManager backup on BOOT_COMPLETED / app upgrade
 * - Fires local backup wakeup when ACTION_LOCAL_ALARM_FIRE triggers
 * - Tracks Bluetooth phone connection status passively
 */
class WatchAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        val store = WatchSyncStore.getInstance(appCtx)

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!WatchKeepAliveListenerService.isBound) {
                    runCatching {
                        NotificationListenerService.requestRebind(
                            ComponentName(appCtx, WatchKeepAliveListenerService::class.java)
                        )
                    }
                }
                WatchBluetoothHelper.resolveTargetPhone(appCtx, store)?.let { phone ->
                    store.updateRuntime { it.copy(isPhoneConnected = phone.isConnected) }
                }
                store.appendLog("系统启动恢复闹钟调度")
                WatchAlarmScheduler.rescheduleNext(
                    context = appCtx,
                    store = store,
                    reason = "冷启动恢复",
                    allowLateRecovery = true
                )
            }

            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                if (store.alarms.value.isNotEmpty()) {
                    WatchAlarmScheduler.rescheduleNext(
                        context = appCtx,
                        store = store,
                        reason = "系统授时校准",
                        allowLateRecovery = true
                    )
                }
            }

            ACTION_LOCAL_ALARM_FIRE -> {
                val alarmId = intent.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val label = intent.getStringExtra(EXTRA_ALARM_LABEL).orEmpty()
                val origMs = intent.getLongExtra(EXTRA_ORIGINAL_ALARM_MS, System.currentTimeMillis())
                val isEarly = intent.getBooleanExtra(EXTRA_IS_EARLY_WAKE, false)
                WatchAlertService.triggerAlarm(
                    context = appCtx,
                    alarmId = alarmId,
                    label = label,
                    originalAlarmMs = origMs,
                    isEarlyWake = isEarly,
                    isTest = false,
                    triggerSource = "手表本地兜底定时"
                )
            }

            ACTION_DISMISS_ALERT -> {
                val silencePhone = intent.getBooleanExtra(WatchAlertService.EXTRA_SILENCE_PHONE, true)
                WatchAlertService.userDismiss(appCtx, silencePhone)
            }

            ACTION_SNOOZE_ALERT -> {
                WatchAlertService.userSnooze(appCtx, store.config.value.prefs.snoozeMinutes)
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (!WatchKeepAliveListenerService.isBound) {
                    runCatching {
                        NotificationListenerService.requestRebind(
                            ComponentName(appCtx, WatchKeepAliveListenerService::class.java)
                        )
                    }
                }
                store.updateRuntime { it.copy(isPhoneConnected = true) }
            }

            Intent.ACTION_SCREEN_ON -> {
                if (WatchAlarmScheduler.needsScreenOnReschedule && store.alarms.value.isNotEmpty()) {
                    WatchAlarmScheduler.rescheduleNext(
                        context = appCtx,
                        store = store,
                        reason = "亮屏补挂系统闹钟"
                    )
                }
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val phone = WatchBluetoothHelper.resolveTargetPhone(appCtx, store)
                store.updateRuntime { it.copy(isPhoneConnected = phone?.isConnected == true) }
            }

            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF) {
                    store.updateRuntime { it.copy(isPhoneConnected = false, isRfcommListening = false) }
                }
            }
        }
    }

    companion object {
        const val ACTION_LOCAL_ALARM_FIRE = "com.wakesync.watch.ACTION_LOCAL_ALARM_FIRE"
        const val ACTION_DISMISS_ALERT = "com.wakesync.watch.ACTION_DISMISS_ALERT"
        const val ACTION_SNOOZE_ALERT = "com.wakesync.watch.ACTION_SNOOZE_ALERT"

        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_ALARM_LABEL = "alarm_label"
        const val EXTRA_ORIGINAL_ALARM_MS = "orig_alarm_ms"
        const val EXTRA_IS_EARLY_WAKE = "is_early_wake"
    }
}
