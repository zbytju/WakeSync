package com.wakesync.app.service

import android.app.AlarmManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wakesync.app.core.PhoneAlarmSilencer
import com.wakesync.app.data.PhoneSyncStore

/**
 * Zero-polling event-driven receiver on Phone:
 * - Reacts instantly to AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED
 * - Resyncs on watch Bluetooth reconnect or phone boot
 * - Fires scheduled real-time watch trigger and manages early-wake phone silence guard window
 */
class PhoneAlarmChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        val store = PhoneSyncStore.getInstance(appCtx)

        when (action) {
            AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED -> {
                val rt = store.runtime.value
                val now = System.currentTimeMillis()
                val origMs = rt.activeWatchTriggerOriginalMs
                val watchRingingRealAlarm = rt.isWatchAlertingActive && !rt.activeWatchTriggerIsTest && origMs > 0L

                if (!watchRingingRealAlarm) {
                    PhoneSyncService.requestScanAndSync(appCtx, "检测到手机闹钟变更")
                } else {
                    val inAlarmStartTransition = now >= origMs - 8_000L && now <= origMs + 12_000L
                    when {
                        inAlarmStartTransition -> {
                            // At the exact moment a phone alarm begins ringing, AlarmManager advances
                            // NextAlarmClock to the next alarm. Never treat that transition as dismissal!
                            PhoneSyncService.requestScanAndSync(appCtx, "闹钟已到点响铃，刷新后续列表")
                        }
                        now < origMs - 8_000L -> {
                            // During early-wake window: only stop if user canceled the upcoming alarm
                            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                            val nextMs = runCatching { am?.nextAlarmClock?.triggerTime ?: 0L }.getOrDefault(0L)
                            if (nextMs == 0L || kotlin.math.abs(nextMs - origMs) > 5_000L) {
                                PhoneSyncService.requestStopWatch(appCtx, "", "手机已取消即将响铃的闹钟")
                            } else {
                                PhoneSyncService.requestScanAndSync(appCtx, "检测到手机闹钟变更")
                            }
                        }
                        else -> {
                            // >12s after alarm started ringing: user likely snoozed on phone
                            PhoneSyncService.requestStopWatch(appCtx, "", "手机闹钟状态变更（已贪睡或关闭）")
                        }
                    }
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                PhoneSyncService.requestScanAndSync(appCtx, "系统重启或时间变更恢复同步")
            }

            ACTION_REVIVE_GUARD -> {
                PhoneSyncService.ensureGuardRunning(appCtx, "后台守护自愈")
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                @Suppress("DEPRECATION")
                val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val targetAddr = store.config.value.targetWatchAddress
                if (targetAddr.isBlank() || dev?.address.equals(targetAddr, ignoreCase = true)) {
                    PhoneSyncService.requestScanAndSync(appCtx, "手表蓝牙已重连")
                }
            }

            ACTION_TRIGGER_WATCH_NOW -> {
                val alarmId = intent.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val label = intent.getStringExtra(EXTRA_ALARM_LABEL).orEmpty()
                val origMs = intent.getLongExtra(EXTRA_ORIGINAL_ALARM_MS, System.currentTimeMillis())
                val effMs = intent.getLongExtra(EXTRA_EFFECTIVE_TRIGGER_MS, origMs)
                val isEarly = intent.getBooleanExtra(EXTRA_IS_EARLY_WAKE, false)
                PhoneSyncService.requestTriggerWatch(
                    context = appCtx,
                    alarmId = alarmId,
                    label = label,
                    originalAlarmMs = origMs,
                    effectiveTriggerMs = effMs,
                    isEarlyWake = isEarly,
                    isTest = false
                )
            }

            ACTION_SILENCE_WINDOW_START -> {
                PhoneAlarmSilencer.onSilenceWindowStart(appCtx, store)
            }

            ACTION_SILENCE_WINDOW_END -> {
                PhoneAlarmSilencer.onSilenceWindowEnd(appCtx, store)
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER_WATCH_NOW = "com.wakesync.app.ACTION_TRIGGER_WATCH_NOW"
        const val ACTION_SILENCE_WINDOW_START = "com.wakesync.app.ACTION_SILENCE_WINDOW_START"
        const val ACTION_SILENCE_WINDOW_END = "com.wakesync.app.ACTION_SILENCE_WINDOW_END"
        const val ACTION_REVIVE_GUARD = "com.wakesync.app.ACTION_REVIVE_GUARD"

        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_ALARM_LABEL = "alarm_label"
        const val EXTRA_ORIGINAL_ALARM_MS = "orig_alarm_ms"
        const val EXTRA_EFFECTIVE_TRIGGER_MS = "eff_trigger_ms"
        const val EXTRA_IS_EARLY_WAKE = "is_early_wake"
    }
}
