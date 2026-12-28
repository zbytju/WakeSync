package com.wakesync.app.core

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.wakesync.app.bt.PhoneBluetoothHelper
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.service.PhoneAlarmNotificationListener
import com.wakesync.app.service.PhoneKeepAliveAccessibilityService
import com.wakesync.app.service.PhoneSyncService

data class PhoneKeepAliveStatus(
    val batteryOptimizationIgnored: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val notificationListenerBound: Boolean = false,
    val bluetoothPermissionGranted: Boolean = false,
    val residentGuardRunning: Boolean = false,
    val accessibilityAnchorBound: Boolean = false,
    val nextTriggerArmedMs: Long = 0L,
    val hasUpcomingAlarms: Boolean = false,
    val standbyBucketLabel: String = ""
) {
    val passedCount: Int
        get() = listOf(
            batteryOptimizationIgnored,
            canScheduleExactAlarms,
            notificationListenerBound,
            bluetoothPermissionGranted,
            residentGuardRunning || accessibilityAnchorBound
        ).count { it }

    val totalCount: Int = 5

    val allHealthy: Boolean
        get() = batteryOptimizationIgnored &&
            canScheduleExactAlarms &&
            notificationListenerBound &&
            bluetoothPermissionGranted &&
            (residentGuardRunning || accessibilityAnchorBound)
}

/**
 * Live background keep-alive diagnostics & one-tap system settings launcher for Phone app.
 * Zero polling, zero extra permissions required.
 */
object PhoneKeepAliveHelper {

    fun inspect(context: Context, store: PhoneSyncStore): PhoneKeepAliveStatus {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryIgnored = runCatching {
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)

        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exactAlarmOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am?.canScheduleExactAlarms() == true }.getOrDefault(false)
        } else {
            true
        }

        val listenerBound = PhoneAlarmNotificationListener.isConnected()
        val btGranted = PhoneBluetoothHelper.hasConnectPermission(context)
        val residentRunning = PhoneSyncService.isServiceAlive
        val a11yBound = PhoneKeepAliveAccessibilityService.isBound || isAccessibilityAnchorEnabled(context)

        val bucketLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                when (val bucket = usm?.appStandbyBucket ?: -1) {
                    5 -> "豁免级 (Exempted)"
                    UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "活跃级 (Active)"
                    UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "常用级"
                    UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "常规级"
                    UsageStatsManager.STANDBY_BUCKET_RARE -> "受限级 (建议加白名单)"
                    else -> if (bucket >= 45) "严格受限 (请立即放行)" else ""
                }
            }.getOrDefault("")
        } else {
            ""
        }

        val now = System.currentTimeMillis()
        val hasAlarms = store.alarms.value.any { it.triggerAtMs >= now - 60_000L }
        val armedMs = store.runtime.value.nextScheduledPushMs

        return PhoneKeepAliveStatus(
            batteryOptimizationIgnored = batteryIgnored,
            canScheduleExactAlarms = exactAlarmOk,
            notificationListenerBound = listenerBound,
            bluetoothPermissionGranted = btGranted,
            residentGuardRunning = residentRunning,
            accessibilityAnchorBound = a11yBound,
            nextTriggerArmedMs = armedMs,
            hasUpcomingAlarms = hasAlarms,
            standbyBucketLabel = bucketLabel
        )
    }

    private fun isAccessibilityAnchorEnabled(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        return enabled.contains(context.packageName) &&
            enabled.contains("PhoneKeepAliveAccessibilityService")
    }

    fun openAccessibilitySettings(context: Context): Boolean {
        return launchFirstAvailable(
            context,
            listOf(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        )
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val intents = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        )
        return launchFirstAvailable(context, intents)
    }

    fun openExactAlarmSettings(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
        }
        return launchFirstAvailable(context, intents)
    }

    fun openNotificationListenerSettings(context: Context): Boolean {
        return launchFirstAvailable(
            context,
            listOf(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        )
    }

    /**
     * Opens OEM auto-start / background launch manager when available, falling back cleanly
     * to standard system App Details so the user can allow auto-start and background activity.
     */
    fun openAutoStartOrAppDetails(context: Context): Boolean {
        val pkgUri = Uri.parse("package:${context.packageName}")
        val oemCandidates = listOf(
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
        ).map { cn -> Intent().setComponent(cn) }

        val all = oemCandidates + Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        return launchFirstAvailable(context, all)
    }

    private fun launchFirstAvailable(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching { context.packageManager.resolveActivity(intent, 0) != null }.getOrDefault(false)
            if (!resolved && intent.component != null) continue
            val ok = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
