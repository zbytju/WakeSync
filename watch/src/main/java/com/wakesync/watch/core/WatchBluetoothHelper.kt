package com.wakesync.watch.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.wakesync.watch.data.WatchSyncStore

data class PairedPhoneInfo(
    val name: String,
    val address: String,
    val isConnected: Boolean
)

object WatchBluetoothHelper {

    fun hasBluetoothPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getAdapter(context: Context): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        return runCatching { getAdapter(context)?.isEnabled == true }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun getBondedPhones(context: Context): List<PairedPhoneInfo> {
        if (!hasBluetoothPermission(context)) return emptyList()
        val adapter = getAdapter(context) ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        return bonded.map { dev ->
            PairedPhoneInfo(
                name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: dev.address,
                address = dev.address,
                isConnected = isDeviceAclConnected(dev)
            )
        }.sortedByDescending { it.isConnected }
    }

    fun isDeviceAclConnected(device: BluetoothDevice): Boolean {
        return runCatching {
            val m = device.javaClass.getMethod("isConnected")
            (m.invoke(device) as? Boolean) == true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun resolveTargetPhone(context: Context, store: WatchSyncStore): PairedPhoneInfo? {
        val cfg = store.config.value
        val phones = getBondedPhones(context)
        if (cfg.phoneAddress.isNotBlank()) {
            phones.firstOrNull { it.address.equals(cfg.phoneAddress, ignoreCase = true) }?.let {
                return it
            }
        }
        val preferred = phones.firstOrNull { it.isConnected } ?: phones.firstOrNull()
        if (preferred != null && cfg.phoneAddress.isBlank()) {
            store.updateConfig {
                it.copy(phoneAddress = preferred.address, phoneName = preferred.name)
            }
        }
        return preferred
    }

    fun isDeviceCharging(context: Context): Boolean {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    fun getBatteryPercent(context: Context): Int {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return -1
        return ((level * 100f) / scale).toInt().coerceIn(0, 100)
    }

    fun isSleepModeActive(context: Context): Boolean {
        return runCatching {
            Settings.System.getInt(context.contentResolver, "sleep_mode", 0) == 1
        }.getOrDefault(false)
    }
}
