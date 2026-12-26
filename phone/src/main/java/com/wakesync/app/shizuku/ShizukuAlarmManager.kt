package com.wakesync.app.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.wakesync.app.BuildConfig
import com.wakesync.app.data.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class ShizukuAlarmManager(
    private val context: Context,
    private val onStatusChanged: (ShizukuStatus) -> Unit
) {
    @Volatile
    private var remoteService: IShizukuAlarmService? = null

    @Volatile
    private var binding: Boolean = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuAlarmUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("shizuku_alarm")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            remoteService = if (binder != null && binder.pingBinder()) {
                IShizukuAlarmService.Stub.asInterface(binder)
            } else null
            onStatusChanged(currentStatus())
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            remoteService = null
            onStatusChanged(currentStatus())
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (currentStatus() == ShizukuStatus.AUTHORIZED) {
            bindIfAuthorized()
        }
        onStatusChanged(currentStatus())
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        binding = false
        remoteService = null
        onStatusChanged(currentStatus())
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQ_CODE) {
            if (result == PackageManager.PERMISSION_GRANTED) {
                bindIfAuthorized()
                com.wakesync.app.service.PhoneSyncService.requestScanAndSync(context, "Shizuku 授权后同步")
            }
            onStatusChanged(currentStatus())
        }
    }

    fun registerListeners() {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }
        if (currentStatus() == ShizukuStatus.AUTHORIZED) {
            bindIfAuthorized()
        }
        onStatusChanged(currentStatus())
    }

    fun unregisterAndUnbind() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        }
        unbind()
    }

    fun currentStatus(): ShizukuStatus {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            return if (isShizukuInstalled()) ShizukuStatus.NOT_RUNNING else ShizukuStatus.NOT_INSTALLED
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
            return ShizukuStatus.NOT_RUNNING
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return ShizukuStatus.UNAUTHORIZED
        val serviceAlive = runCatching { remoteService?.asBinder()?.isBinderAlive == true }.getOrDefault(false)
        if (!serviceAlive && remoteService != null) {
            remoteService = null
        }
        return if (serviceAlive) ShizukuStatus.BOUND else ShizukuStatus.AUTHORIZED
    }

    fun requestPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindIfAuthorized()
                return true
            }
            Shizuku.requestPermission(REQ_CODE)
            true
        }.getOrDefault(false)
    }

    fun bindIfAuthorized() {
        val st = currentStatus()
        if (st == ShizukuStatus.BOUND || st != ShizukuStatus.AUTHORIZED || binding) return
        binding = true
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure {
            binding = false
        }
    }

    fun unbind() {
        binding = false
        if (remoteService != null) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
            remoteService = null
        }
        onStatusChanged(currentStatus())
    }

    private suspend fun ensureBound(): IShizukuAlarmService? {
        remoteService?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }?.let {
            return it
        }
        remoteService = null
        if (currentStatus() == ShizukuStatus.AUTHORIZED) {
            bindIfAuthorized()
            repeat(12) {
                delay(150L)
                val ready = remoteService?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
                if (ready != null) return ready
            }
        }
        return null
    }

    suspend fun dumpFilteredAlarms(): String? {
        val svc = ensureBound() ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val res = svc.dumpFilteredAlarms()
                if (res.startsWith("ERR:")) null else res
            }.getOrNull()
        }
    }

    suspend fun silenceActiveAlarmKey(): Boolean {
        val svc = ensureBound() ?: return false
        return withContext(Dispatchers.IO) {
            runCatching { svc.silenceActiveAlarmKey().startsWith("OK:") }.getOrDefault(false)
        }
    }

    fun isShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    fun openShizukuApp(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQ_CODE = 9412
    }
}
