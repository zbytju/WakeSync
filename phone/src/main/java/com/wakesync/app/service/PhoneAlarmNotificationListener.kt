package com.wakesync.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.shared.DumpsysAlarmParser

/**
 * Optional Phone NotificationListenerService:
 * - Reads ONLY notifications from known Clock/Alarm packages (ignores all chats/personal apps).
 * - Captures alarm label text (e.g., "早八") for richer watch display.
 * - Detects phone-side alarm dismiss immediately to push STOP_ALARM to watch.
 * - Exposes `tryInvokeAlarmDismissAction()` so Watch -> Phone RemoteDismiss can cleanly dismiss
 *   a ringing or upcoming phone clock notification.
 */
class PhoneAlarmNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        val store = PhoneSyncStore.getInstance(applicationContext)
        com.wakesync.app.core.PhoneTriggerScheduler.scheduleNextRealTimePush(applicationContext, store)
        PhoneSyncService.ensureGuardRunning(applicationContext, "通知监听已连接")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (!DumpsysAlarmParser.isKnownClockPackage(pkg)) return
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        val label = extractCleanLabel(title, text)
        if (label.isNotBlank()) {
            PhoneSyncStore.getInstance(this).lastCapturedAlarmLabel = label
        }

        if (isRingingAlarmNotification(notif, title, text)) {
            activeRingingNotificationKey = sbn.key
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (!DumpsysAlarmParser.isKnownClockPackage(pkg)) return
        val store = PhoneSyncStore.getInstance(this)
        val rt = store.runtime.value
        if (!rt.isWatchAlertingActive || rt.activeWatchTriggerIsTest) return

        val notif = sbn.notification
        val extras = notif?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        // Ignore removal of pre-alarm "upcoming alarm" reminder notification when the real alarm starts ringing
        if (isUpcomingReminderNotification(title, text)) return

        val wasTrackedRinging = activeRingingNotificationKey != null && sbn.key == activeRingingNotificationKey
        if (wasTrackedRinging) {
            activeRingingNotificationKey = null
            PhoneSyncService.requestStopWatch(this, "", "手机闹钟已关闭")
            return
        }

        // Fallback if OEM did not mark ringing notification with CATEGORY_ALARM / fullScreenIntent / ongoing:
        // require >=4s past alarm start AND no other active clock notification remaining.
        val now = System.currentTimeMillis()
        val origMs = rt.activeWatchTriggerOriginalMs
        val hasRemainingClockNotif = runCatching {
            activeNotifications.any { it.key != sbn.key && DumpsysAlarmParser.isKnownClockPackage(it.packageName) }
        }.getOrDefault(false)

        if (!hasRemainingClockNotif && (origMs <= 0L || now >= origMs + 4_000L)) {
            PhoneSyncService.requestStopWatch(this, "", "手机闹钟通知已关闭")
        }
    }

    private fun isUpcomingReminderNotification(title: String, text: String): Boolean {
        return title.contains("即将") ||
            text.contains("即将") ||
            title.contains("Upcoming", ignoreCase = true) ||
            text.contains("Upcoming", ignoreCase = true)
    }

    private fun isRingingAlarmNotification(notif: Notification, title: String, text: String): Boolean {
        if (isUpcomingReminderNotification(title, text)) return false
        return notif.fullScreenIntent != null ||
            notif.category == Notification.CATEGORY_ALARM ||
            (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
    }

    private fun extractCleanLabel(title: String, text: String): String {
        val candidate = when {
            title.isNotBlank() && !title.contains("即将") && !title.contains("闹钟") -> title
            text.isNotBlank() && !text.contains("滑动") && !text.contains("点击") -> text
            else -> title
        }
        return candidate.take(24)
    }

    companion object {
        @Volatile
        private var instance: PhoneAlarmNotificationListener? = null

        @Volatile
        private var activeRingingNotificationKey: String? = null

        fun isConnected(): Boolean = instance != null

        fun tryInvokeAlarmDismissAction(): Boolean {
            val svc = instance ?: return false
            val active = runCatching { svc.activeNotifications }.getOrNull() ?: return false
            for (sbn in active) {
                if (!DumpsysAlarmParser.isKnownClockPackage(sbn.packageName)) continue
                val actions = sbn.notification?.actions ?: continue
                for (act in actions) {
                    val title = act.title?.toString()?.trim().orEmpty()
                    if (DISMISS_KEYWORDS.any { title.contains(it, ignoreCase = true) }) {
                        val sent = runCatching {
                            act.actionIntent?.send()
                            true
                        }.getOrDefault(false)
                        if (sent) return true
                    }
                }
            }
            return false
        }

        private val DISMISS_KEYWORDS = listOf("关闭", "跳过", "停止", "取消", "Dismiss", "Skip", "Stop")
    }
}
