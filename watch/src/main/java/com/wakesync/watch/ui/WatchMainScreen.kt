package com.wakesync.watch.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.SyncedAlarm
import com.wakesync.shared.VibrationMode
import com.wakesync.shared.WireMessage
import com.wakesync.watch.bt.WatchRfcommClient
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchCheckItem
import com.wakesync.watch.core.WatchKeepAliveChecker
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchAlertService
import kotlinx.coroutines.launch

@Composable
fun WatchMainScreen(store: WatchSyncStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val cfg by store.config.collectAsState()
    val alarms by store.alarms.collectAsState()
    val rt by store.runtime.collectAsState()
    val logs by store.logs.collectAsState()

    var diagRefreshKey by remember { mutableIntStateOf(0) }
    val checks = remember(cfg, rt, diagRefreshKey) {
        WatchKeepAliveChecker.runDiagnostics(context, store)
    }

    val now = System.currentTimeMillis()
    val nextTarget = remember(alarms, cfg.prefs.earlyWakeMinutes, rt.nextLocalScheduledMs) {
        AlarmScheduleEngine.selectNextWakeTarget(alarms, cfg.prefs.earlyWakeMinutes, now)
    }

    val ringColor = when {
        rt.isAlerting -> WatchColors.Rose
        !cfg.syncEnabled -> WatchColors.TextSecondary
        nextTarget != null -> WatchColors.Accent
        rt.isRfcommListening -> WatchColors.Mint
        else -> WatchColors.Amber
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchColors.Bg),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 68.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Hero Ring Summary
        item(key = "hero") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(WatchColors.Card)
                    .border(2.dp, ringColor, RoundedCornerShape(24.dp))
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (cfg.syncEnabled) "腕醒 · 零耗电待机" else "同步已暂停",
                        color = ringColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = nextTarget?.let { AlarmScheduleEngine.formatHm(it.effectiveTriggerAtMs) } ?: "--:--",
                        color = WatchColors.TextPrimary,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when {
                            nextTarget != null && nextTarget.isEarlyWake ->
                                "提前${cfg.prefs.earlyWakeMinutes}分 · 原${AlarmScheduleEngine.formatHm(nextTarget.alarm.triggerAtMs)}"
                            nextTarget != null ->
                                AlarmScheduleEngine.formatCountdown(nextTarget.effectiveTriggerAtMs, now)
                            else -> "等待手机推送闹钟"
                        },
                        color = WatchColors.TextSecondary,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "蓝牙接收: ${if (rt.isRfcommListening) "就绪" else "待授权"} · 已同步 ${alarms.size} 条",
                        color = if (rt.isRfcommListening) WatchColors.Mint else WatchColors.Amber,
                        fontSize = 10.sp
                    )
                }
            }
        }

        // 2. Quick Actions
        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            store.appendLog("手表请求立即同步")
                            val ack = WatchRfcommClient.sendToPhone(
                                context,
                                store,
                                WireMessage.SyncRequest(System.currentTimeMillis())
                            )
                            store.appendLog(
                                if (ack?.ok == true) "已触发手机同步" else "手机端未在监听窗口",
                                ack?.detail ?: "请在手机端点击立即同步"
                            )
                            diagRefreshKey++
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = WatchColors.CardSoft),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text("拉取同步", fontSize = 11.sp, color = WatchColors.TextPrimary)
                }

                Button(
                    onClick = {
                        WatchAlertService.triggerAlarm(
                            context = context,
                            alarmId = "test_${System.currentTimeMillis()}",
                            label = "纯震动唤醒测试",
                            originalAlarmMs = System.currentTimeMillis(),
                            isEarlyWake = cfg.prefs.earlyWakeMinutes > 0,
                            isTest = true,
                            triggerSource = "手表本机测试"
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = WatchColors.Accent),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text("测震动", fontSize = 11.sp, color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }
        }

        // 3. Synced Alarms List
        item(key = "alarms_header") {
            SectionTitle("已同步闹钟 (${alarms.size})")
        }

        if (alarms.isEmpty()) {
            item(key = "alarms_empty") {
                WatchCard {
                    Text(
                        text = "暂无未来闹钟，在手机端开启腕醒即可自动同步完整列表。",
                        color = WatchColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
        } else {
            items(alarms.take(8), key = { "alarm_${it.id}_${it.triggerAtMs}" }) { alarm ->
                AlarmRowCard(alarm = alarm, earlyMin = cfg.prefs.earlyWakeMinutes, nowMs = now)
            }
        }

        // 4. Settings
        item(key = "settings_header") {
            SectionTitle("手表策略（纯震动 · 零发声）")
        }

        item(key = "settings_toggles") {
            WatchCard {
                ToggleRow(
                    title = "启用手表同步叫醒",
                    checked = cfg.syncEnabled,
                    onCheckedChange = { enabled ->
                        store.updateConfig { it.copy(syncEnabled = enabled) }
                        WatchAlarmScheduler.rescheduleNext(context, store)
                    }
                )
                ToggleRow(
                    title = "摘表自动跳过",
                    subtitle = "到点按需查 450ms，0 待机耗电",
                    checked = cfg.prefs.skipWhenOffWrist,
                    onCheckedChange = { v ->
                        store.updateConfig { it.copy(prefs = it.prefs.copy(skipWhenOffWrist = v)) }
                    }
                )
                ToggleRow(
                    title = "充电自动跳过",
                    checked = cfg.prefs.skipWhenCharging,
                    onCheckedChange = { v ->
                        store.updateConfig { it.copy(prefs = it.prefs.copy(skipWhenCharging = v)) }
                    }
                )
                ToggleRow(
                    title = "息屏/睡眠模式强穿透",
                    subtitle = "1秒静音计时器切回大核",
                    checked = cfg.enableSystemTimerWake,
                    onCheckedChange = { v ->
                        store.updateConfig { it.copy(enableSystemTimerWake = v) }
                    }
                )
            }
        }

        item(key = "vib_mode") {
            WatchCard {
                Text("震动节奏", color = WatchColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    VibrationMode.entries.forEach { mode ->
                        val selected = cfg.prefs.vibrationMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) WatchColors.Accent else WatchColors.CardSoft)
                                .clickable {
                                    store.updateConfig {
                                        it.copy(prefs = it.prefs.copy(vibrationMode = mode))
                                    }
                                }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.label.take(2),
                                color = if (selected) Color.Black else WatchColors.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // 5. Health Check
        item(key = "diag_header") {
            SectionTitle("权限与省电自检 (${checks.count { it.ok }}/${checks.size})")
        }

        items(checks, key = { "chk_${it.title}" }) { item ->
            CheckRowCard(item)
        }

        // 6. Recent Logs
        if (logs.isNotEmpty()) {
            item(key = "logs_header") {
                SectionTitle("最近记录")
            }
            items(logs.take(10), key = { "log_${it.timeText}_${it.title}_${it.detail.hashCode()}" }) { log ->
                WatchCard {
                    Text(
                        text = "${log.timeText}  ${log.title}",
                        color = WatchColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (log.detail.isNotBlank()) {
                        Text(
                            text = log.detail,
                            color = WatchColors.TextSecondary,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        color = WatchColors.TextSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, start = 4.dp)
    )
}

@Composable
private fun WatchCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(WatchColors.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        content()
    }
}

@Composable
private fun AlarmRowCard(alarm: SyncedAlarm, earlyMin: Int, nowMs: Long) {
    val target = AlarmScheduleEngine.computeEffectiveTrigger(alarm, earlyMin, nowMs)
    WatchCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = AlarmScheduleEngine.formatShortDateTime(alarm.triggerAtMs, nowMs),
                    color = WatchColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                val sub = buildString {
                    if (alarm.label.isNotBlank()) append(alarm.label).append(" · ")
                    if (target.isEarlyWake) {
                        append("手表 ${AlarmScheduleEngine.formatHm(target.effectiveTriggerAtMs)} 先震")
                    } else {
                        append(AlarmScheduleEngine.formatCountdown(target.effectiveTriggerAtMs, nowMs))
                    }
                }
                Text(
                    text = sub,
                    color = WatchColors.TextSecondary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
            Text(title, color = WatchColors.TextPrimary, fontSize = 12.sp)
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = WatchColors.TextSecondary, fontSize = 9.sp)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = WatchColors.Accent
            )
        )
    }
}

@Composable
private fun CheckRowCard(item: WatchCheckItem) {
    WatchCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (item.ok) WatchColors.Mint else WatchColors.Amber)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(item.title, color = WatchColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Text(item.detail, color = WatchColors.TextSecondary, fontSize = 10.sp)
            }
        }
    }
}
