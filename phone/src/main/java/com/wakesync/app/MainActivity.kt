package com.wakesync.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.wakesync.app.data.PhoneSyncStore
import com.wakesync.app.service.PhoneAlarmNotificationListener
import com.wakesync.app.service.PhoneSyncService
import com.wakesync.app.shizuku.ShizukuAlarmManager
import com.wakesync.app.ui.PhoneMainScreen
import com.wakesync.app.ui.WakeSyncPhoneTheme

class MainActivity : ComponentActivity() {

    private lateinit var store: PhoneSyncStore
    private lateinit var shizukuManager: ShizukuAlarmManager

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        PhoneSyncService.requestScanAndSync(this, "权限更新后同步")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        store = PhoneSyncStore.getInstance(this)
        shizukuManager = ShizukuAlarmManager(this) { st ->
            store.updateRuntime { it.copy(shizukuStatus = st) }
        }
        shizukuManager.registerListeners()

        // Open short-lived listener while app is open so watch can pull immediately,
        // and auto-sync alarms if Bluetooth permission is already granted
        if (!PhoneAlarmNotificationListener.isConnected()) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(this, PhoneAlarmNotificationListener::class.java)
                )
            }
        }
        PhoneSyncService.openListenWindow(this)
        if (com.wakesync.app.bt.PhoneBluetoothHelper.hasConnectPermission(this)) {
            PhoneSyncService.requestScanAndSync(this, "打开应用自动同步")
        }

        setContent {
            WakeSyncPhoneTheme {
                PhoneMainScreen(
                    store = store,
                    shizukuManager = shizukuManager,
                    onRequestRuntimePermissions = { requestMissingRuntimePermissions() },
                    onOpenBatterySettings = { openIgnoreBatteryOpt() },
                    onOpenNotificationListenerSettings = { openNotifListenerSettings() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        store.updateRuntime { it.copy(shizukuStatus = shizukuManager.currentStatus()) }
    }

    override fun onDestroy() {
        shizukuManager.unregisterAndUnbind()
        super.onDestroy()
    }

    private fun requestMissingRuntimePermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (perms.isNotEmpty()) {
            permLauncher.launch(perms.toTypedArray())
        }
    }

    private fun openIgnoreBatteryOpt() {
        com.wakesync.app.core.PhoneKeepAliveHelper.openBatteryOptimizationSettings(this)
    }

    private fun openNotifListenerSettings() {
        com.wakesync.app.core.PhoneKeepAliveHelper.openNotificationListenerSettings(this)
    }
}
