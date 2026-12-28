package com.wakesync.app.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.wakesync.app.core.PhoneTriggerScheduler
import com.wakesync.app.data.PhoneSyncStore

/**
 * Optional zero-privacy keep-alive anchor scoped strictly to `com.wakesync.app`
 * (`canRetrieveWindowContent=false`, 0% CPU, 0 WakeLock).
 * Prevents aggressive OEM background cleaners from force-stopping WakeSync overnight
 * and wiping pending AlarmManager schedules.
 */
class PhoneKeepAliveAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        isBound = true
        val store = PhoneSyncStore.getInstance(applicationContext)
        PhoneTriggerScheduler.scheduleNextRealTimePush(applicationContext, store)
        PhoneSyncService.ensureGuardRunning(applicationContext, "防杀锚点已绑定")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        isBound = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isBound: Boolean = false
            private set
    }
}
