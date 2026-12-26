package com.wakesync.watch.core

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchClockDismissAccessibilityService
import com.wakesync.watch.service.WatchKeepAliveListenerService

data class WatchCheckItem(
    val title: String,
    val ok: Boolean,
    val detail: String
)

object WatchKeepAliveChecker {

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun isOverlayAllowed(context: Context): Boolean {
        return runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
    }

    fun isWriteSettingsAllowed(context: Context): Boolean {
        return runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        if (WatchKeepAliveListenerService.isBound) return true
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        return enabled.contains(context.packageName)
    }

    fun isClockDismissAccessibilityEnabled(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        return enabled.contains(context.packageName) &&
            enabled.contains(WatchClockDismissAccessibilityService::class.java.simpleName)
    }

    fun runDiagnostics(context: Context, store: WatchSyncStore): List<WatchCheckItem> {
        val nlsOk = isNotificationListenerEnabled(context)
        val a11yOk = isClockDismissAccessibilityEnabled(context)
        val dozeOk = isBatteryOptimizationIgnored(context)
        val overlayOk = isOverlayAllowed(context)
        val writeOk = isWriteSettingsAllowed(context)
        val btOn = WatchBluetoothHelper.isBluetoothEnabled(context)
        val phone = WatchBluetoothHelper.resolveTargetPhone(context, store)
        val offBody = WatchOffBodyChecker.hasOffBodySensor(context)

        return listOf(
            WatchCheckItem(
                title = "零耗电防强杀绑定",
                ok = nlsOk,
                detail = if (nlsOk) "系统级绑定生效 · 蓝牙待机监听" else "需通过 ADB 授权通知监听"
            ),
            WatchCheckItem(
                title = "息屏/睡眠模式唤醒收尾",
                ok = a11yOk,
                detail = if (a11yOk) "仅作用于系统时钟 · 零待机耗电" else "需通过 ADB 授权无障碍收尾"
            ),
            WatchCheckItem(
                title = "Doze 电池白名单",
                ok = dozeOk,
                detail = if (dozeOk) "已放行后台唤醒" else "需加入电池优化白名单"
            ),
            WatchCheckItem(
                title = "悬浮窗锁屏弹窗",
                ok = overlayOk,
                detail = if (overlayOk) "已放行锁屏全屏提醒" else "建议通过 ADB 放行悬浮窗"
            ),
            WatchCheckItem(
                title = "睡眠模式震动兼容",
                ok = writeOk,
                detail = if (writeOk) "支持睡眠模式自动协同唤醒" else "未放行将自动回退系统原生静音震动"
            ),
            WatchCheckItem(
                title = "配对手机蓝牙",
                ok = btOn && phone != null,
                detail = when {
                    !btOn -> "手表蓝牙未开启"
                    phone == null -> "未发现已配对手机"
                    phone.isConnected -> "${phone.name} · 已连接"
                    else -> "${phone.name} · 等待重连"
                }
            ),
            WatchCheckItem(
                title = "硬件离腕传感器",
                ok = offBody,
                detail = if (offBody) "支持按需单次检测（平时0耗电）" else "本机无硬件离腕传感器"
            )
        )
    }
}
