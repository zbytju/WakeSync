package com.wakesync.app.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.wakesync.app.data.PhoneSyncStore

data class BondedWatchDevice(
    val name: String,
    val address: String,
    val isConnected: Boolean
)

object PhoneBluetoothHelper {

    fun hasConnectPermission(context: Context): Boolean {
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
    fun getBondedDevices(context: Context): List<BondedWatchDevice> {
        if (!hasConnectPermission(context)) return emptyList()
        val adapter = getAdapter(context) ?: return emptyList()
        return runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
            .map { dev ->
                BondedWatchDevice(
                    name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: dev.address,
                    address = dev.address,
                    isConnected = isAclConnected(dev)
                )
            }
            .sortedWith(
                compareByDescending<BondedWatchDevice> { it.isConnected }
                    .thenByDescending { it.name.contains("watch", ignoreCase = true) || it.name.contains("手表") }
                    .thenBy { it.name }
            )
    }

    fun isAclConnected(device: BluetoothDevice): Boolean {
        return runCatching {
            val m = device.javaClass.getMethod("isConnected")
            (m.invoke(device) as? Boolean) == true
        }.getOrDefault(false)
    }

    fun resolveTargetWatch(context: Context, store: PhoneSyncStore): BondedWatchDevice? {
        val cfg = store.config.value
        val list = getBondedDevices(context)
        if (cfg.targetWatchAddress.isNotBlank()) {
            list.firstOrNull { it.address.equals(cfg.targetWatchAddress, true) }?.let { return it }
        }
        val watchHint = list.firstOrNull {
            it.isConnected && (it.name.contains("watch", true) || it.name.contains("手表"))
        } ?: list.firstOrNull {
            it.name.contains("watch", true) || it.name.contains("手表")
        } ?: list.firstOrNull { it.isConnected }
        if (watchHint != null && cfg.targetWatchAddress.isBlank()) {
            store.updateConfig {
                it.copy(targetWatchAddress = watchHint.address, targetWatchName = watchHint.name)
            }
        }
        return watchHint
    }
}
