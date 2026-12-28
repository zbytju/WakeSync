package com.wakesync.watch.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.IntentFilter
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import com.wakesync.watch.bt.WatchRfcommServer
import com.wakesync.watch.core.WatchAlarmScheduler
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.data.WatchSyncStore

/**
 * Zero-privacy, zero-polling system_server binding anchor (reusing APK9's proven pattern).
 * - Does NOT inspect, store, or transmit any notifications.
 * - Prevents aggressive watch OEM process controllers from force-stopping the app on screen-off.
 * - Hosts the kernel-blocking Classic BT RFCOMM accept thread (0% CPU, 0 WakeLock).
 */
class WatchKeepAliveListenerService : NotificationListenerService() {

    private var rfcommServer: WatchRfcommServer? = null
    private val dynamicReceiver = WatchAlarmReceiver()
    private var receiverRegistered = false

    override fun onListenerConnected() {
        super.onListenerConnected()
        isBound = true
        val store = WatchSyncStore.getInstance(this)
        WatchBluetoothHelper.resolveTargetPhone(this, store)?.let { phone ->
            store.updateRuntime { it.copy(isPhoneConnected = phone.isConnected) }
        }
        WatchAlarmScheduler.rescheduleNext(
            context = this,
            store = store,
            reason = "守护服务绑定恢复",
            allowLateRecovery = true
        )
        registerDynamicBtReceiver()
        if (rfcommServer == null) {
            rfcommServer = WatchRfcommServer(applicationContext)
        }
        rfcommServer?.start()
    }

    override fun onListenerDisconnected() {
        isBound = false
        rfcommServer?.stop()
        unregisterDynamicBtReceiver()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        isBound = false
        rfcommServer?.stop()
        unregisterDynamicBtReceiver()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) = Unit
    override fun onNotificationRemoved(sbn: StatusBarNotification?) = Unit

    private fun registerDynamicBtReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, dynamicReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        }
    }

    private fun unregisterDynamicBtReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(dynamicReceiver) }
        receiverRegistered = false
    }

    companion object {
        @Volatile
        var isBound: Boolean = false
            private set
    }
}
