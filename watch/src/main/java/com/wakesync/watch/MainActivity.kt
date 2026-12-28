package com.wakesync.watch

import android.content.ComponentName
import android.os.Bundle
import android.service.notification.NotificationListenerService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.data.WatchSyncStore
import com.wakesync.watch.service.WatchKeepAliveListenerService
import com.wakesync.watch.ui.WakeSyncWatchTheme
import com.wakesync.watch.ui.WatchMainScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = WatchSyncStore.getInstance(this)
        if (!WatchKeepAliveListenerService.isBound) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(this, WatchKeepAliveListenerService::class.java)
                )
            }
        }
        WatchBluetoothHelper.resolveTargetPhone(this, store)?.let { phone ->
            store.updateRuntime { it.copy(isPhoneConnected = phone.isConnected) }
        }
        WatchAlarmScheduler.rescheduleNext(this, store)

        setContent {
            WakeSyncWatchTheme {
                WatchMainScreen(store = store)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val store = WatchSyncStore.getInstance(this)
        if (WatchAlarmScheduler.needsScreenOnReschedule && store.alarms.value.isNotEmpty()) {
            WatchAlarmScheduler.rescheduleNext(this, store, reason = "打开界面补挂系统闹钟")
        }
    }
}
