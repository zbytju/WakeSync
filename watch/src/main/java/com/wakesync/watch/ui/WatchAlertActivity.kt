package com.wakesync.watch.ui

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchAlertService
import kotlin.math.roundToInt

/**
 * Full-screen AMOLED round-screen wake-up alert.
 * Uses a horizontal swipe-to-dismiss slider to prevent accidental dismissal while half-asleep,
 * plus Snooze and (when early-wake is active) a secondary "keep phone backup" option.
 */
class WatchAlertActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLockScreenWake()

        val store = WatchSyncStore.getInstance(this)
        val origMs = intent.getLongExtra(WatchAlertService.EXTRA_ORIGINAL_ALARM_MS, System.currentTimeMillis())
        val fallbackLabel = intent.getStringExtra(WatchAlertService.EXTRA_ALARM_LABEL).orEmpty().ifBlank { "起床闹钟" }
        val isEarly = intent.getBooleanExtra(WatchAlertService.EXTRA_IS_EARLY_WAKE, false)
        val isTest = intent.getBooleanExtra(WatchAlertService.EXTRA_IS_TEST, false)

        setContent {
            WakeSyncWatchTheme {
                val rt by store.runtime.collectAsState()
                val cfg by store.config.collectAsState()
                var sawActive by remember { mutableStateOf(rt.isAlerting) }
                LaunchedEffect(rt.isAlerting) {
                    if (rt.isAlerting) {
                        sawActive = true
                    } else if (sawActive) {
                        finish()
                    }
                }
                val displayMs = if (rt.activeOriginalAlarmMs > 0L) rt.activeOriginalAlarmMs else origMs
                val displayLabel = rt.activeAlarmLabel.ifBlank { fallbackLabel }
                val earlyActive = rt.activeIsEarlyWake || isEarly
                val testActive = rt.activeIsTest || isTest

                WatchAlertScreen(
                    timeHm = AlarmScheduleEngine.formatHm(displayMs),
                    label = displayLabel,
                    isEarlyWake = earlyActive,
                    isTest = testActive,
                    snoozeMinutes = cfg.prefs.snoozeMinutes,
                    onDismissAndSilencePhone = {
                        WatchAlertService.userDismiss(this, silencePhone = true)
                        finish()
                    },
                    onDismissKeepPhoneBackup = {
                        WatchAlertService.userDismiss(this, silencePhone = false)
                        finish()
                    },
                    onSnooze = {
                        WatchAlertService.userSnooze(this, cfg.prefs.snoozeMinutes)
                        finish()
                    }
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun enableLockScreenWake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
    }
}

@Composable
private fun WatchAlertScreen(
    timeHm: String,
    label: String,
    isEarlyWake: Boolean,
    isTest: Boolean,
    snoozeMinutes: Int,
    onDismissAndSilencePhone: () -> Unit,
    onDismissKeepPhoneBackup: () -> Unit,
    onSnooze: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchColors.Bg)
            .border(3.dp, WatchColors.Accent, CircleShape)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = when {
                    isTest -> "静默震动测试"
                    isEarlyWake -> "提前静默唤醒"
                    else -> "纯震动闹钟"
                },
                color = WatchColors.Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )

            Text(
                text = timeHm,
                color = WatchColors.TextPrimary,
                fontSize = 40.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )

            Text(
                text = label,
                color = WatchColors.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(12.dp))

            SlideToDismissBar(
                hint = if (isTest) "右滑停止测试" else "右滑关闭",
                onCompleted = onDismissAndSilencePhone
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (!isTest) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                ) {
                    Button(
                        onClick = onSnooze,
                        colors = ButtonDefaults.buttonColors(containerColor = WatchColors.CardSoft),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.height(34.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) {
                        Text("贪睡${snoozeMinutes}分", fontSize = 11.sp, color = WatchColors.TextPrimary)
                    }

                    if (isEarlyWake) {
                        OutlinedButton(
                            onClick = onDismissKeepPhoneBackup,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.height(34.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("留手机兜底", fontSize = 10.sp, color = WatchColors.Amber)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SlideToDismissBar(
    hint: String,
    onCompleted: () -> Unit
) {
    val thumbSizeDp = 38.dp
    val density = LocalDensity.current
    val thumbPx = with(density) { thumbSizeDp.toPx() }
    var trackWidthPx by remember { mutableFloatStateOf(0f) }
    var dragPx by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(WatchColors.CardSoft)
            .border(1.dp, WatchColors.Border, RoundedCornerShape(22.dp))
            .onSizeChanged { trackWidthPx = it.width.toFloat() }
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = hint,
            color = WatchColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 26.dp),
            textAlign = TextAlign.Center
        )

        val maxOffset = (trackWidthPx - thumbPx - with(density) { 6.dp.toPx() }).coerceAtLeast(1f)
        Box(
            modifier = Modifier
                .offset { IntOffset(dragPx.roundToInt(), 0) }
                .size(thumbSizeDp)
                .clip(CircleShape)
                .background(WatchColors.Accent)
                .pointerInput(maxOffset) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (dragPx >= maxOffset * 0.72f) {
                                onCompleted()
                            } else {
                                dragPx = 0f
                            }
                        },
                        onDragCancel = { dragPx = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragPx = (dragPx + dragAmount).coerceIn(0f, maxOffset)
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "»",
                color = Color.Black,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
