package com.wakesync.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wakesync.app.MainActivity
import com.wakesync.app.R
import com.wakesync.app.WakeSyncPhoneApp
import com.wakesync.app.bt.PhoneBluetoothHelper
import com.wakesync.app.bt.PhoneRfcommClient
import com.wakesync.app.bt.PhoneRfcommServer
import com.wakesync.app.core.PhoneAlarmScanner
import com.wakesync.app.core.PhoneAlarmSilencer
import com.wakesync.app.core.PhoneTriggerScheduler
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.shizuku.ShizukuAlarmManager
import com.wakesync.shared.AlarmScheduleEngine
import com.wakesync.shared.WireMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand Phone Sync & Bidirectional Alarm Coordinator.
 * - Executes scan + BT push when alarms change or user taps Sync, then stops itself (0 idle drain!).
 * - When a scheduled alarm window fires (or test wake runs), keeps PhoneRfcommServer open for
 *   a bounded 8-minute bidirectional window so Watch -> Phone RemoteDismiss / RemoteSnooze works
 *   instantly, then automatically shuts down.
 */
class PhoneSyncService : Service() {

    private lateinit var store: PhoneSyncStore
    private lateinit var shizukuManager: ShizukuAlarmManager
    private var rfcommServer: PhoneRfcommServer? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncMutex = Mutex()
    private var windowAutoStopJob: Job? = null
    private var lastNotifKey: String = ""

    override fun onCreate() {
        super.onCreate()
        isServiceAlive = true
        store = PhoneSyncStore.getInstance(this)
        shizukuManager = ShizukuAlarmManager(this) { st ->
            store.updateRuntime { it.copy(shizukuStatus = st) }
        }
        shizukuManager.registerListeners()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SCAN_AND_SYNC
        when (action) {
            ACTION_SCAN_AND_SYNC -> {
                val reason = intent?.getStringExtra(EXTRA_REASON).orEmpty().ifBlank { "闹钟变更同步" }
                promoteForeground("腕醒 · 同步手表闹钟", reason)
                serviceScope.launch {
                    performScanAndSync(reason)
                    stopIfNoActiveWindow()
                }
            }

            ACTION_TRIGGER_WATCH -> {
                val alarmId = intent?.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val label = intent?.getStringExtra(EXTRA_ALARM_LABEL).orEmpty()
                val origMs = intent?.getLongExtra(EXTRA_ORIGINAL_ALARM_MS, System.currentTimeMillis())
                    ?: System.currentTimeMillis()
                val effMs = intent?.getLongExtra(EXTRA_EFFECTIVE_TRIGGER_MS, origMs) ?: origMs
                val isEarly = intent?.getBooleanExtra(EXTRA_IS_EARLY_WAKE, false) == true
                val isTest = intent?.getBooleanExtra(EXTRA_IS_TEST, false) == true

                val hm = AlarmScheduleEngine.formatHm(origMs)
                promoteForeground("腕醒 · 正在唤醒手表 ($hm)", "双向联动窗口已开启，支持手表一键静音关闭")
                openBidirectionalWindow(durationMs = if (isTest) 2 * 60_000L else 8 * 60_000L)
                store.updateRuntime {
                    it.copy(
                        isWatchAlertingActive = true,
                        activeWatchTriggerOriginalMs = origMs,
                        activeWatchTriggerIsTest = isTest
                    )
                }

                serviceScope.launch {
                    val res = PhoneRfcommClient.sendToWatch(
                        this@PhoneSyncService,
                        store,
                        WireMessage.RingNow(
                            seq = seqGen.incrementAndGet(),
                            alarmId = alarmId.ifBlank { "ring_$origMs" },
                            triggerAtMs = effMs,
                            label = label,
                            isEarlyWake = isEarly,
                            originalAlarmAtMs = origMs,
                            isTest = isTest
                        ),
                        maxAttempts = 3
                    )
                    if (res.ack?.ok == true) {
                        store.appendLog(
                            if (isTest) "已发送测试唤醒到手表" else "已实时触发手表震动 ($hm)",
                            res.ack.detail
                        )
                    } else {
                        store.appendLog(
                            if (isTest) "测试唤醒发送失败" else "实时蓝牙触发未连通（由手表本地兜底）",
                            res.error
                        )
                    }
                    if (!isTest) {
                        // Refresh next alarm in background after triggering this one
                        delay(5_000L)
                        PhoneTriggerScheduler.scheduleNextRealTimePush(this@PhoneSyncService, store)
                    }
                }
            }

            ACTION_STOP_WATCH -> {
                val alarmId = intent?.getStringExtra(EXTRA_ALARM_ID).orEmpty()
                val reason = intent?.getStringExtra(EXTRA_REASON).orEmpty().ifBlank { "手机端已关闭闹钟" }
                store.updateRuntime {
                    it.copy(
                        isWatchAlertingActive = false,
                        activeWatchTriggerOriginalMs = 0L,
                        activeWatchTriggerIsTest = false
                    )
                }
                promoteForeground("腕醒 · 停止手表震动", reason)
                serviceScope.launch {
                    val res = PhoneRfcommClient.sendToWatch(
                        this@PhoneSyncService,
                        store,
                        WireMessage.StopAlarm(
                            seq = seqGen.incrementAndGet(),
                            alarmId = alarmId,
                            reason = reason
                        ),
                        maxAttempts = 2
                    )
                    store.appendLog(
                        if (res.ack?.ok == true) "已联动停止手表震动" else "停止手表震动未达",
                        res.ack?.detail ?: res.error
                    )
                    performScanAndSync("关闭闹钟后刷新列表")
                    stopIfNoActiveWindow()
                }
            }

            ACTION_OPEN_LISTEN_WINDOW -> {
                promoteForeground("腕醒 · 双向联动监听中", "支持手表主动拉取同步与远程关闭")
                openBidirectionalWindow(durationMs = 3 * 60_000L)
            }

            ACTION_ENSURE_GUARD -> {
                if (shouldStayResident()) {
                    PhoneTriggerScheduler.scheduleNextRealTimePush(this, store)
                    promoteResidentGuardNotification()
                } else {
                    stopIfNoActiveWindow()
                }
            }
        }
        return if (shouldStayResident()) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!shouldStayResident()) return
        PhoneTriggerScheduler.scheduleNextRealTimePush(applicationContext, store)
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = PendingIntent.getBroadcast(
            applicationContext,
            7299,
            Intent(applicationContext, PhoneAlarmChangeReceiver::class.java).apply {
                action = PhoneAlarmChangeReceiver.ACTION_REVIVE_GUARD
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            val atMs = System.currentTimeMillis() + 1_500L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, atMs, pi)
            }
        }
    }

    private suspend fun performScanAndSync(reason: String) = syncMutex.withLock {
        val scan = PhoneAlarmScanner.scanAlarms(this, store, shizukuManager)
        val saved = store.updateAlarms(scan.alarms, scan.source)
        PhoneTriggerScheduler.scheduleNextRealTimePush(this, store)

        val cfg = store.config.value
        val now = System.currentTimeMillis()
        if (!cfg.syncEnabled) {
            store.persistSyncOutcome(true, "同步已暂停（本地扫描 ${saved.size} 条）", now)
            return@withLock
        }

        val res = PhoneRfcommClient.sendToWatch(
            this,
            store,
            WireMessage.SyncList(
                seq = seqGen.incrementAndGet(),
                sentAtMs = now,
                source = scan.source,
                alarms = saved,
                prefs = cfg.watchPrefs
            ),
            maxAttempts = 2
        )

        if (res.ack?.ok == true) {
            val msg = "已同步 ${saved.size} 条（${scan.source.label}）"
            store.persistSyncOutcome(true, msg, now)
            store.appendLog("同步手表成功", "$reason · $msg")
        } else {
            val msg = "扫描 ${saved.size} 条，手表暂未连通：${res.error}"
            store.persistSyncOutcome(false, msg, now)
            store.appendLog("同步手表待重试", "$reason · ${res.error}")
        }
    }

    private fun openBidirectionalWindow(durationMs: Long) {
        if (rfcommServer == null) {
            rfcommServer = PhoneRfcommServer(applicationContext) { msg ->
                handleIncomingWatchCommand(msg)
            }
        }
        rfcommServer?.start()
        store.updateRuntime { it.copy(isPhoneAlertWindowActive = true) }

        windowAutoStopJob?.cancel()
        windowAutoStopJob = serviceScope.launch {
            delay(durationMs)
            closeBidirectionalWindow()
            if (shouldStayResident()) {
                promoteResidentGuardNotification()
            } else {
                stopSelfCleanly()
            }
        }
    }

    private fun handleIncomingWatchCommand(msg: WireMessage): WireMessage.Ack {
        return when (msg) {
            is WireMessage.RemoteDismiss -> {
                store.updateRuntime {
                    it.copy(
                        isWatchAlertingActive = false,
                        activeWatchTriggerOriginalMs = 0L,
                        activeWatchTriggerIsTest = false
                    )
                }
                val detail = runBlocking {
                    PhoneAlarmSilencer.handleWatchRemoteDismiss(
                        context = this@PhoneSyncService,
                        store = store,
                        shizukuManager = shizukuManager,
                        originalAlarmAtMs = msg.originalAlarmAtMs,
                        silencePhone = msg.silencePhone
                    )
                }
                store.appendLog("收到手表关闭指令", detail)
                WireMessage.Ack(seq = msg.seq, ok = true, detail = detail)
            }

            is WireMessage.RemoteSnooze -> {
                store.updateRuntime {
                    it.copy(
                        isWatchAlertingActive = false,
                        activeWatchTriggerOriginalMs = 0L,
                        activeWatchTriggerIsTest = false
                    )
                }
                val hm = AlarmScheduleEngine.formatHm(msg.snoozeUntilMs)
                store.appendLog("手表已贪睡 ${msg.snoozeMinutes} 分钟", "下次手表震动：$hm")
                // Silence current phone ringing if user snoozed on watch
                serviceScope.launch {
                    PhoneAlarmSilencer.handleWatchRemoteDismiss(
                        context = this@PhoneSyncService,
                        store = store,
                        shizukuManager = shizukuManager,
                        originalAlarmAtMs = System.currentTimeMillis(),
                        silencePhone = true
                    )
                }
                WireMessage.Ack(seq = msg.seq, ok = true, detail = "手机已响应贪睡")
            }

            is WireMessage.SyncRequest -> {
                serviceScope.launch { performScanAndSync("手表主动拉取") }
                WireMessage.Ack(seq = msg.seq, ok = true, detail = "正在推送最新闹钟")
            }

            else -> WireMessage.Ack(seq = msg.seq, ok = true, detail = "已收到")
        }
    }

    private fun closeBidirectionalWindow() {
        rfcommServer?.stop()
        rfcommServer = null
        store.updateRuntime {
            it.copy(
                isPhoneAlertWindowActive = false,
                isWatchAlertingActive = false,
                activeWatchTriggerOriginalMs = 0L,
                activeWatchTriggerIsTest = false
            )
        }
    }

    private fun shouldStayResident(): Boolean {
        val cfg = store.config.value
        return cfg.syncEnabled && cfg.keepAliveResidentGuard
    }

    private fun promoteResidentGuardNotification() {
        val now = System.currentTimeMillis()
        val cfg = store.config.value
        val next = AlarmScheduleEngine.selectNextWakeTarget(
            alarms = store.alarms.value,
            earlyWakeMinutes = cfg.watchPrefs.earlyWakeMinutes,
            nowMs = now
        )
        val title = if (next != null) {
            "腕醒守护中 · 下次 ${AlarmScheduleEngine.formatShortDateTime(next.effectiveTriggerAtMs, now)}"
        } else {
            "腕醒守护中 · 等待新闹钟"
        }
        val text = "零轮询后台防强杀守护 · 到点自动推手表纯震动"
        promoteForeground(title, text)
    }

    private fun stopIfNoActiveWindow() {
        if (store.runtime.value.isPhoneAlertWindowActive) return
        if (shouldStayResident()) {
            promoteResidentGuardNotification()
        } else {
            stopSelfCleanly()
        }
    }

    private fun stopSelfCleanly() {
        lastNotifKey = ""
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun promoteForeground(title: String, text: String) {
        val key = "$title|$text"
        if (key == lastNotifKey) return
        lastNotifKey = key
        val openPi = PendingIntent.getActivity(
            this,
            700,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, WakeSyncPhoneApp.CHANNEL_SYNC_STATUS)
            .setSmallIcon(R.drawable.ic_stat_wakesync_phone)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val type = if (PhoneBluetoothHelper.hasConnectPermission(this)) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIF_ID_SYNC, notif, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID_SYNC, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID_SYNC, notif)
            }
        }.onFailure {
            runCatching { startForeground(NOTIF_ID_SYNC, notif) }
        }
    }

    override fun onDestroy() {
        isServiceAlive = false
        lastNotifKey = ""
        windowAutoStopJob?.cancel()
        closeBidirectionalWindow()
        shizukuManager.unregisterAndUnbind()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID_SYNC = 7101
        private val seqGen = AtomicLong(2000L)

        @Volatile
        var isServiceAlive: Boolean = false
            private set

        const val ACTION_SCAN_AND_SYNC = "com.wakesync.app.SVC_SCAN_AND_SYNC"
        const val ACTION_TRIGGER_WATCH = "com.wakesync.app.SVC_TRIGGER_WATCH"
        const val ACTION_STOP_WATCH = "com.wakesync.app.SVC_STOP_WATCH"
        const val ACTION_OPEN_LISTEN_WINDOW = "com.wakesync.app.SVC_OPEN_LISTEN_WINDOW"
        const val ACTION_ENSURE_GUARD = "com.wakesync.app.SVC_ENSURE_GUARD"

        const val EXTRA_REASON = "reason"
        const val EXTRA_ALARM_ID = "alarm_id"
        const val EXTRA_ALARM_LABEL = "alarm_label"
        const val EXTRA_ORIGINAL_ALARM_MS = "orig_alarm_ms"
        const val EXTRA_EFFECTIVE_TRIGGER_MS = "eff_trigger_ms"
        const val EXTRA_IS_EARLY_WAKE = "is_early_wake"
        const val EXTRA_IS_TEST = "is_test"

        fun requestScanAndSync(context: Context, reason: String) {
            val intent = Intent(context.applicationContext, PhoneSyncService::class.java).apply {
                action = ACTION_SCAN_AND_SYNC
                putExtra(EXTRA_REASON, reason)
            }
            startCompat(context.applicationContext, intent)
        }

        fun requestTriggerWatch(
            context: Context,
            alarmId: String,
            label: String,
            originalAlarmMs: Long,
            effectiveTriggerMs: Long,
            isEarlyWake: Boolean,
            isTest: Boolean
        ) {
            val intent = Intent(context.applicationContext, PhoneSyncService::class.java).apply {
                action = ACTION_TRIGGER_WATCH
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_ALARM_LABEL, label)
                putExtra(EXTRA_ORIGINAL_ALARM_MS, originalAlarmMs)
                putExtra(EXTRA_EFFECTIVE_TRIGGER_MS, effectiveTriggerMs)
                putExtra(EXTRA_IS_EARLY_WAKE, isEarlyWake)
                putExtra(EXTRA_IS_TEST, isTest)
            }
            startCompat(context.applicationContext, intent)
        }

        fun requestStopWatch(context: Context, alarmId: String, reason: String) {
            val intent = Intent(context.applicationContext, PhoneSyncService::class.java).apply {
                action = ACTION_STOP_WATCH
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_REASON, reason)
            }
            startCompat(context.applicationContext, intent)
        }

        fun openListenWindow(context: Context) {
            val intent = Intent(context.applicationContext, PhoneSyncService::class.java).apply {
                action = ACTION_OPEN_LISTEN_WINDOW
            }
            startCompat(context.applicationContext, intent)
        }

        fun ensureGuardRunning(context: Context, reason: String = "") {
            val store = PhoneSyncStore.getInstance(context.applicationContext)
            val cfg = store.config.value
            if (!cfg.syncEnabled || !cfg.keepAliveResidentGuard) return
            val intent = Intent(context.applicationContext, PhoneSyncService::class.java).apply {
                action = ACTION_ENSURE_GUARD
                putExtra(EXTRA_REASON, reason)
            }
            startCompat(context.applicationContext, intent)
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
