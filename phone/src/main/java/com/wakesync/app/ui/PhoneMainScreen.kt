package com.wakesync.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wakesync.app.bt.BondedWatchDevice
import com.wakesync.app.bt.PhoneBluetoothHelper
import com.wakesync.app.core.PhoneKeepAliveHelper
import com.wakesync.app.core.PhoneKeepAliveStatus
import com.wakesync.app.core.PhoneTriggerScheduler
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.data.ShizukuStatus
import com.wakesync.app.service.PhoneSyncService
import com.wakesync.app.shizuku.ShizukuAlarmManager
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.SyncedAlarm
import com.wakesync.shared.VibrationMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneMainScreen(
    store: PhoneSyncStore,
    shizukuManager: ShizukuAlarmManager,
    onRequestRuntimePermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cfg by store.config.collectAsState()
    val alarms by store.alarms.collectAsState()
    val rt by store.runtime.collectAsState()
    val logs by store.logs.collectAsState()

    var refreshTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val bondedDevices = remember(cfg.targetWatchAddress, rt.lastSyncAtMs, refreshTick) {
        PhoneBluetoothHelper.getBondedDevices(context)
    }
    val keepAlive = remember(refreshTick, rt.lastSyncAtMs, rt.nextScheduledPushMs, alarms.size) {
        PhoneKeepAliveHelper.inspect(context, store)
    }
    val hasBtPerm = keepAlive.bluetoothPermissionGranted

    val now = System.currentTimeMillis()
    val nextTarget = remember(alarms, cfg.watchPrefs.earlyWakeMinutes, rt.lastSyncAtMs) {
        AlarmScheduleEngine.selectNextWakeTarget(alarms, cfg.watchPrefs.earlyWakeMinutes, now)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Header & Hero Status Card
            item(key = "hero_card") {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = "腕醒 WakeSync",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "手机闹钟 → 手表纯震动静默唤醒",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = cfg.syncEnabled,
                                onCheckedChange = { enabled ->
                                    store.updateConfig { it.copy(syncEnabled = enabled) }
                                    PhoneSyncService.requestScanAndSync(context, if (enabled) "开启闹钟同步" else "暂停闹钟同步")
                                }
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = if (nextTarget != null) {
                                        "下次手表唤醒：${AlarmScheduleEngine.formatShortDateTime(nextTarget.effectiveTriggerAtMs, now)}"
                                    } else {
                                        "当前暂无未来闹钟"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (nextTarget != null && nextTarget.isEarlyWake) {
                                    Text(
                                        text = "已开启提前 ${cfg.watchPrefs.earlyWakeMinutes} 分钟静默先震（原手机闹钟 ${AlarmScheduleEngine.formatHm(nextTarget.alarm.triggerAtMs)}）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = "状态：${rt.lastSyncMessage}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (rt.watchBatteryPercent >= 0) {
                                    Text(
                                        text = "手表电量 ${rt.watchBatteryPercent}% · ${if (rt.watchSleepModeActive) "睡眠模式中" else "常规待机"} · 手表已存 ${rt.watchReportedAlarmCount} 条",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    refreshTick++
                                    PhoneSyncService.requestScanAndSync(context, "手动扫描并同步")
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("扫描并同步")
                            }
                            OutlinedButton(
                                onClick = {
                                    PhoneSyncService.requestTriggerWatch(
                                        context = context,
                                        alarmId = "phone_test_${System.currentTimeMillis()}",
                                        label = "手机蓝牙测试唤醒",
                                        originalAlarmMs = System.currentTimeMillis(),
                                        effectiveTriggerMs = System.currentTimeMillis(),
                                        isEarlyWake = cfg.watchPrefs.earlyWakeMinutes > 0,
                                        isTest = true
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("测手表唤醒")
                            }
                        }
                    }
                }
            }

            // 2. Scanned Alarms List
            item(key = "alarms_card") {
                SectionCard(title = "已扫描闹钟（${alarms.size} 条 · ${rt.lastSyncSource.label}）") {
                    if (alarms.isEmpty()) {
                        Text(
                            text = "尚未检测到未来闹钟。请先在系统时钟设置一个闹钟，或授权 Shizuku 后点击「扫描并同步」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            alarms.take(10).forEach { alarm ->
                                PhoneAlarmRow(alarm, cfg.watchPrefs.earlyWakeMinutes, now)
                            }
                        }
                    }
                }
            }

            // 2.5 Background Keep-Alive Self-Check Card
            item(key = "keep_alive_card") {
                KeepAliveSelfCheckCard(
                    status = keepAlive,
                    nowMs = now,
                    onRefresh = { refreshTick++ },
                    onOpenBatteryOpt = {
                        onOpenBatterySettings()
                        refreshTick++
                    },
                    onOpenExactAlarm = {
                        PhoneKeepAliveHelper.openExactAlarmSettings(context)
                        refreshTick++
                    },
                    onOpenNotifListener = {
                        onOpenNotificationListenerSettings()
                        refreshTick++
                    },
                    onOpenAccessibilityAnchor = {
                        PhoneKeepAliveHelper.openAccessibilitySettings(context)
                        refreshTick++
                    },
                    onOpenAutoStart = {
                        PhoneKeepAliveHelper.openAutoStartOrAppDetails(context)
                        refreshTick++
                    },
                    onRearmSchedule = {
                        PhoneTriggerScheduler.scheduleNextRealTimePush(context, store)
                        PhoneSyncService.ensureGuardRunning(context, "手动重挂守护")
                        PhoneSyncService.requestScanAndSync(context, "保活自检重新挂起排程")
                        refreshTick++
                    }
                )
            }

            // 3. Early Wake & Watch Vibration Strategy
            item(key = "strategy_card") {
                SectionCard(title = "起床联动与手表策略（纯震动 · 零发声）") {
                    Text(
                        text = "手表提前静默先震（静音不扰人）",
                        style = MaterialTheme.typography.labelLarge
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(0, 1, 2, 3, 5).forEach { min ->
                            FilterChip(
                                selected = cfg.watchPrefs.earlyWakeMinutes == min,
                                onClick = {
                                    store.updateConfig {
                                        it.copy(watchPrefs = it.watchPrefs.copy(earlyWakeMinutes = min))
                                    }
                                    PhoneSyncService.requestScanAndSync(context, "更新提前唤醒设置")
                                },
                                label = { Text(if (min == 0) "准点同步" else "提前${min}分钟") }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "手表线性马达震动节奏",
                        style = MaterialTheme.typography.labelLarge
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        VibrationMode.entries.forEach { mode ->
                            FilterChip(
                                selected = cfg.watchPrefs.vibrationMode == mode,
                                onClick = {
                                    store.updateConfig {
                                        it.copy(watchPrefs = it.watchPrefs.copy(vibrationMode = mode))
                                    }
                                    PhoneSyncService.requestScanAndSync(context, "更新震动模式")
                                },
                                label = { Text(mode.label) }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    PhoneSwitchRow(
                        title = "手表关闭后联动静音/关闭手机闹钟",
                        subtitle = "提前震醒并在手表滑动关闭后，自动为手机原定闹钟布防静默窗",
                        checked = cfg.autoSilencePhoneOnWatchDismiss,
                        onCheckedChange = { v ->
                            store.updateConfig { it.copy(autoSilencePhoneOnWatchDismiss = v) }
                        }
                    )
                    PhoneSwitchRow(
                        title = "手表摘表时自动跳过震动",
                        subtitle = "仅到点按需读取离腕传感器 450ms，平时 0 耗电",
                        checked = cfg.watchPrefs.skipWhenOffWrist,
                        onCheckedChange = { v ->
                            store.updateConfig {
                                it.copy(watchPrefs = it.watchPrefs.copy(skipWhenOffWrist = v))
                            }
                            PhoneSyncService.requestScanAndSync(context, "更新离腕跳过开关")
                        }
                    )
                    PhoneSwitchRow(
                        title = "手表充电时自动跳过震动",
                        subtitle = "放在充电底座上时不震动",
                        checked = cfg.watchPrefs.skipWhenCharging,
                        onCheckedChange = { v ->
                            store.updateConfig {
                                it.copy(watchPrefs = it.watchPrefs.copy(skipWhenCharging = v))
                            }
                            PhoneSyncService.requestScanAndSync(context, "更新充电跳过开关")
                        }
                    )
                    PhoneSwitchRow(
                        title = "优先使用 Shizuku 读取完整闹钟列表",
                        subtitle = "Shizuku 未启动时自动降级到系统下一次闹钟兜底",
                        checked = cfg.preferShizukuFullScan,
                        onCheckedChange = { v ->
                            store.updateConfig { it.copy(preferShizukuFullScan = v) }
                            PhoneSyncService.requestScanAndSync(context, "切换扫描策略")
                        }
                    )
                    PhoneSwitchRow(
                        title = "后台防杀常驻守护（推荐）",
                        subtitle = "零轮询静默状态栏常驻，防止系统夜间清理强停清空闹钟排程",
                        checked = cfg.keepAliveResidentGuard,
                        onCheckedChange = { v ->
                            store.updateConfig { it.copy(keepAliveResidentGuard = v) }
                            if (v) {
                                PhoneSyncService.ensureGuardRunning(context, "开启常驻守护")
                            } else {
                                PhoneSyncService.requestScanAndSync(context, "切换为按需模式")
                            }
                            refreshTick++
                        }
                    )
                }
            }

            // 4. Target Watch Bluetooth Picker
            item(key = "watch_picker") {
                SectionCard(title = "目标手表（复用现有经典蓝牙链路）") {
                    if (!hasBtPerm) {
                        OutlinedButton(onClick = onRequestRuntimePermissions) {
                            Text("授予蓝牙连接权限")
                        }
                    } else if (bondedDevices.isEmpty()) {
                        Text(
                            text = "未发现已配对蓝牙设备，请先在系统蓝牙中连接你的智能手表。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            bondedDevices.take(6).forEach { dev ->
                                val selected = dev.address.equals(cfg.targetWatchAddress, ignoreCase = true)
                                WatchDeviceRow(
                                    dev = dev,
                                    selected = selected,
                                    onClick = {
                                        store.updateConfig {
                                            it.copy(targetWatchAddress = dev.address, targetWatchName = dev.name)
                                        }
                                        PhoneSyncService.requestScanAndSync(context, "切换目标手表")
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // 5. Shizuku & Runtime Permissions
            item(key = "permissions_card") {
                SectionCard(title = "Shizuku 与运行时权限") {
                    PermissionActionRow(
                        title = "Shizuku 完整闹钟扫描",
                        status = rt.shizukuStatus.label,
                        ok = rt.shizukuStatus == ShizukuStatus.BOUND,
                        buttonText = when (rt.shizukuStatus) {
                            ShizukuStatus.UNAUTHORIZED -> "立即授权"
                            ShizukuStatus.NOT_RUNNING, ShizukuStatus.NOT_INSTALLED -> "打开 Shizuku"
                            else -> "刷新"
                        },
                        onAction = {
                            when (rt.shizukuStatus) {
                                ShizukuStatus.UNAUTHORIZED -> shizukuManager.requestPermission()
                                ShizukuStatus.NOT_RUNNING, ShizukuStatus.NOT_INSTALLED -> shizukuManager.openShizukuApp()
                                else -> {
                                    shizukuManager.bindIfAuthorized()
                                    store.updateRuntime { it.copy(shizukuStatus = shizukuManager.currentStatus()) }
                                }
                            }
                            refreshTick++
                        }
                    )
                    PermissionActionRow(
                        title = "蓝牙与通知运行时权限",
                        status = if (hasBtPerm) "已授权" else "未授权（同步手表必需）",
                        ok = hasBtPerm,
                        buttonText = if (hasBtPerm) "已就绪" else "去授权",
                        onAction = {
                            onRequestRuntimePermissions()
                            refreshTick++
                        }
                    )
                }
            }

            // 6. Recent Logs
            if (logs.isNotEmpty()) {
                item(key = "logs_header") {
                    Text(
                        text = "最近同步与联动日志",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
                items(logs.take(12), key = { "log_${it.timeText}_${it.title}_${it.detail.hashCode()}" }) { log ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "${log.timeText}  ${log.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            if (log.detail.isNotBlank()) {
                                Text(
                                    text = log.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun KeepAliveSelfCheckCard(
    status: PhoneKeepAliveStatus,
    nowMs: Long,
    onRefresh: () -> Unit,
    onOpenBatteryOpt: () -> Unit,
    onOpenExactAlarm: () -> Unit,
    onOpenNotifListener: () -> Unit,
    onOpenAccessibilityAnchor: () -> Unit,
    onOpenAutoStart: () -> Unit,
    onRearmSchedule: () -> Unit
) {
    val okColor = Color(0xFF22C55E)
    val warnColor = Color(0xFFF59E0B)

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "后台保活自检",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = (if (status.allHealthy) okColor else warnColor).copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = if (status.allHealthy) {
                                "保活良好 ${status.passedCount}/${status.totalCount}"
                            } else {
                                "待加固 ${status.passedCount}/${status.totalCount}"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (status.allHealthy) okColor else warnColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                TextButton(
                    onClick = onRefresh,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text("刷新", fontSize = 12.sp)
                }
            }

            if (status.standbyBucketLabel.isNotBlank()) {
                Text(
                    text = "当前系统待机分组：${status.standbyBucketLabel} · 内核精准排程：${
                        if (status.nextTriggerArmedMs > 0L) {
                            AlarmScheduleEngine.formatShortDateTime(status.nextTriggerArmedMs, nowMs)
                        } else if (status.hasUpcomingAlarms) {
                            "待重新挂起"
                        } else {
                            "暂无未来闹钟"
                        }
                    }",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            KeepAliveCheckRow(
                title = "忽略电池优化（Doze 白名单）",
                detail = if (status.batteryOptimizationIgnored) "已豁免，息屏不被系统压制" else "未豁免，可能导致息屏漏同步",
                ok = status.batteryOptimizationIgnored,
                actionLabel = if (status.batteryOptimizationIgnored) "查看" else "一键放行",
                onAction = onOpenBatteryOpt
            )
            KeepAliveCheckRow(
                title = "精确闹钟唤醒权限",
                detail = if (status.canScheduleExactAlarms) "已允许，到点直接内核唤醒推蓝牙" else "未开启，无法准点实时唤醒手表",
                ok = status.canScheduleExactAlarms,
                actionLabel = if (status.canScheduleExactAlarms) "查看" else "去放行",
                onAction = onOpenExactAlarm
            )
            KeepAliveCheckRow(
                title = "系统级防杀锚点（闹钟通知监听）",
                detail = if (status.notificationListenerBound) "已由系统绑定，兼读闹钟备注与关闭事件" else "未绑定，建议开启以防清后台强杀",
                ok = status.notificationListenerBound,
                actionLabel = if (status.notificationListenerBound) "查看" else "去开启",
                onAction = onOpenNotifListener
            )
            KeepAliveCheckRow(
                title = "夜间防强停守护（常驻服务 / 无障碍锚点）",
                detail = when {
                    status.residentGuardRunning && status.accessibilityAnchorBound ->
                        "双锚点在线（常驻静默守护 + 零隐私无障碍锚点）"
                    status.residentGuardRunning ->
                        "常驻静默守护运行中；可再开无障碍锚点防极限查杀"
                    status.accessibilityAnchorBound ->
                        "零隐私无障碍防杀锚点已绑定"
                    else ->
                        "未启用常驻防杀，国产系统夜间可能强停清空闹钟"
                },
                ok = status.residentGuardRunning || status.accessibilityAnchorBound,
                actionLabel = if (status.accessibilityAnchorBound) "已开启" else "无障碍锚点",
                onAction = onOpenAccessibilityAnchor
            )
            KeepAliveCheckRow(
                title = "系统应用启动管理（请务必手动核对）",
                detail = "需关闭「自动管理」，打开允许自启动、关联启动与后台活动（系统不开放读取状态）",
                ok = status.residentGuardRunning && status.accessibilityAnchorBound,
                actionLabel = "去核对",
                onAction = onOpenAutoStart
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOpenBatteryOpt,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text("一键电池优化", fontSize = 12.sp, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onOpenAutoStart,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text("启动/后台管理", fontSize = 12.sp, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onRearmSchedule,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text("重挂排程", fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun KeepAliveCheckRow(
    title: String,
    detail: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    val dotColor = if (ok) Color(0xFF22C55E) else Color(0xFFF59E0B)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Column {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        OutlinedButton(
            onClick = onAction,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(actionLabel, fontSize = 11.sp)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            content()
        }
    }
}

@Composable
private fun PhoneAlarmRow(alarm: SyncedAlarm, earlyMin: Int, nowMs: Long) {
    val target = AlarmScheduleEngine.computeEffectiveTrigger(alarm, earlyMin, nowMs)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = AlarmScheduleEngine.formatShortDateTime(alarm.triggerAtMs, nowMs),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                val desc = buildString {
                    if (alarm.label.isNotBlank()) append(alarm.label).append(" · ")
                    if (target.isEarlyWake) {
                        append("手表 ${AlarmScheduleEngine.formatHm(target.effectiveTriggerAtMs)} 提前震")
                    } else {
                        append(AlarmScheduleEngine.formatCountdown(target.effectiveTriggerAtMs, nowMs))
                    }
                }
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (alarm.sourcePackage.isNotBlank()) {
                Text(
                    text = alarm.sourcePackage.substringAfterLast('.'),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun WatchDeviceRow(dev: BondedWatchDevice, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(dev.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "${dev.address} · ${if (dev.isConnected) "蓝牙已连接" else "未连接"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (selected) {
                Text("当前绑定", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PhoneSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PermissionActionRow(
    title: String,
    status: String,
    ok: Boolean,
    buttonText: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedButton(
            onClick = onAction,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text(buttonText, fontSize = 12.sp)
        }
    }
}
