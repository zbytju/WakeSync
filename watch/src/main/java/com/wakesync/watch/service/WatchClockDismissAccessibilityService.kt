package com.wakesync.watch.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.wakesync.watch.core.WatchVibrationEngine
import java.lang.ref.WeakReference

/**
 * Zero-standby-cost AccessibilityService scoped strictly to system Clock packages.
 * Active ONLY during the brief window after WakeSync triggers its own 1-second wakeup timer:
 * - In normal mode (or when Sleep Mode was cleared): clicks the system timer's dismiss button
 *   immediately so WakeSync's own round-screen alert takes over cleanly.
 * - In locked Sleep Mode fallback (`keepNativeClockVibratingForSleepMode = true`): intentionally
 *   lets the whitelisted native clock vibrate silently so it penetrates VibratorService's
 *   Sleep Mode package filter, and triggers WakeSync's remote phone dismiss once the user closes it.
 */
class WatchClockDismissAccessibilityService : AccessibilityService() {

    @Volatile
    private var sawCountdownAlertInSleepFallback = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = WeakReference(this)
    }

    override fun onDestroy() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!WatchAlertService.isAwaitingClockDismiss()) {
            sawCountdownAlertInSleepFallback = false
            return
        }
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty() && !CLOCK_PACKAGES.contains(pkg)) return

        val roots = collectClockRoots()

        if (WatchVibrationEngine.keepNativeClockVibratingForSleepMode) {
            if (WatchVibrationEngine.forceDismissNativeClockNow) {
                for (root in roots) {
                    if (tryDismissCountdownAlert(root)) {
                        WatchVibrationEngine.clearForceDismissNativeClock()
                        sawCountdownAlertInSleepFallback = false
                        return
                    }
                }
                return
            }
            val showingNow = roots.any { isCountdownAlertVisible(it) }
            if (showingNow) {
                sawCountdownAlertInSleepFallback = true
            } else if (sawCountdownAlertInSleepFallback) {
                // User manually dismissed the silent native Sleep Mode countdown alert -> propagate dismiss!
                sawCountdownAlertInSleepFallback = false
                WatchAlertService.onNativeSleepTimerDismissedByUser(applicationContext)
            }
            return
        }

        if (WatchVibrationEngine.forceDismissNativeClockNow) {
            for (root in roots) {
                if (tryDismissCountdownAlert(root)) {
                    WatchVibrationEngine.clearForceDismissNativeClock()
                    return
                }
            }
            return
        }

        for (root in roots) {
            if (tryDismissCountdownAlert(root)) {
                WatchAlertService.onSystemTimerDismissedByA11y(applicationContext)
                return
            }
        }
    }

    override fun onInterrupt() = Unit

    private fun collectClockRoots(): List<AccessibilityNodeInfo> {
        return buildList {
            rootInActiveWindow?.let { root ->
                if (CLOCK_PACKAGES.contains(root.packageName?.toString().orEmpty())) {
                    add(root)
                }
            }
            runCatching {
                windows?.forEach { w ->
                    w.root?.let { root ->
                        if (CLOCK_PACKAGES.contains(root.packageName?.toString().orEmpty())) {
                            add(root)
                        }
                    }
                }
            }
        }
    }

    private fun isCountdownAlertVisible(root: AccessibilityNodeInfo): Boolean {
        for (viewId in DISMISS_VIEW_IDS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            if (!matches.isNullOrEmpty()) return true
        }
        return findNodeMatching(root) { n ->
            val id = n.viewIdResourceName.orEmpty()
            val text = n.text?.toString().orEmpty()
            id.contains("countdown_alert", ignoreCase = true) ||
                text.contains("计时结束") ||
                text.contains("倒计时结束")
        } != null
    }

    private fun tryDismissCountdownAlert(root: AccessibilityNodeInfo): Boolean {
        for (viewId in DISMISS_VIEW_IDS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            if (!matches.isNullOrEmpty()) {
                for (node in matches) {
                    if (clickSelfOrClickableParent(node)) return true
                }
            }
        }

        if (!isCountdownAlertVisible(root)) return false

        val dismissNode = findNodeMatching(root) { n ->
            val id = n.viewIdResourceName.orEmpty()
            if (id.contains("repeat", ignoreCase = true)) return@findNodeMatching false
            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            DISMISS_LABELS.any { label ->
                text.equals(label, ignoreCase = true) || desc.equals(label, ignoreCase = true)
            }
        } ?: return false

        return clickSelfOrClickableParent(dismissNode)
    }

    private fun clickSelfOrClickableParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.isEnabled) {
                val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (ok) return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun findNodeMatching(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeMatching(child, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun dismissCurrentNativeClockOnMainThread(): Boolean {
        val roots = collectClockRoots()
        for (root in roots) {
            if (tryDismissCountdownAlert(root)) {
                WatchVibrationEngine.clearForceDismissNativeClock()
                sawCountdownAlertInSleepFallback = false
                return true
            }
        }
        return false
    }

    companion object {
        @Volatile
        private var activeInstance: WeakReference<WatchClockDismissAccessibilityService>? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * Actively dismisses an already-open native CountdownAlertActivity (e.g. when Phone sends
         * StopAlarm or Watch auto-stop timeout expires while CountdownAlertActivity is static on screen).
         */
        fun dismissActiveNativeClockNow() {
            val svc = activeInstance?.get() ?: return
            mainHandler.post {
                runCatching { svc.dismissCurrentNativeClockOnMainThread() }
            }
        }

        private val CLOCK_PACKAGES = setOf(
            "com.heytap.wearable.clock",
            "com.google.android.deskclock",
            "com.android.deskclock"
        )

        private val DISMISS_VIEW_IDS = listOf(
            "com.heytap.wearable.clock:id/btn_over",
            "com.google.android.deskclock:id/dismiss",
            "com.android.deskclock:id/dismiss"
        )

        private val DISMISS_LABELS = listOf("关闭", "结束", "停止", "完成", "知道了", "Dismiss", "Stop")
    }
}
