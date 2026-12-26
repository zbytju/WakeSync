package com.wakesync.watch.bt

import android.annotation.SuppressLint
import android.content.Context
import com.wakesync.shared.WakeSyncConstants
import com.wakesync.shared.WakeSyncProtocol
import com.wakesync.shared.WireMessage
import com.wakesync.watch.core.WatchBluetoothHelper
import com.wakesync.watch.data.WatchSyncStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID

/**
 * Short-lived Watch -> Phone Classic BT RFCOMM sender.
 * Used ONLY when the user explicitly dismisses/snoozes an alarm on the watch
 * or taps "立即同步", closing immediately after receiving ACK.
 */
object WatchRfcommClient {

    @SuppressLint("MissingPermission")
    suspend fun sendToPhone(
        context: Context,
        store: WatchSyncStore,
        message: WireMessage
    ): WireMessage.Ack? = withContext(Dispatchers.IO) {
        if (!WatchBluetoothHelper.isBluetoothEnabled(context) ||
            !WatchBluetoothHelper.hasBluetoothPermission(context)
        ) {
            return@withContext null
        }

        val target = WatchBluetoothHelper.resolveTargetPhone(context, store) ?: return@withContext null
        val adapter = WatchBluetoothHelper.getAdapter(context) ?: return@withContext null
        val device = runCatching { adapter.getRemoteDevice(target.address) }.getOrNull() ?: return@withContext null
        val uuid = UUID.fromString(WakeSyncConstants.PHONE_SPP_UUID)

        val socket = runCatching {
            device.createInsecureRfcommSocketToServiceRecord(uuid)
        }.getOrElse {
            runCatching { device.createRfcommSocketToServiceRecord(uuid) }.getOrNull()
        } ?: return@withContext null

        try {
            socket.connect()
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            writer.write(WakeSyncProtocol.encode(message))
            writer.write("\n")
            writer.flush()
            val ackLine = reader.readLine() ?: return@withContext null
            WakeSyncProtocol.decode(ackLine) as? WireMessage.Ack
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }
}
