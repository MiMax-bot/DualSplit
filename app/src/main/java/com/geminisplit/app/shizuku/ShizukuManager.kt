package com.geminisplit.app.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import rikka.shizuku.Shizuku

enum class ShizukuState {
    NOT_INSTALLED,
    NOT_RUNNING,
    NO_PERMISSION,
    CONNECTED
}

/**
 * Manages shared Shizuku connection & permission state.
 * Each split-screen column creates its own independent DirectShizukuVirtualDisplay instance
 * (no UserService child process needed — works reliably on HiOS / Tecno / Android 10–16).
 */
class ShizukuManager(
    private val context: Context,
    private val onStateChanged: (ShizukuState, String?) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    var state: ShizukuState = ShizukuState.NOT_RUNNING
        private set

    private val requestCode = 9021

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        mainHandler.post { refreshState() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.post {
            updateState(ShizukuState.NOT_RUNNING, "Shizuku đã ngắt kết nối")
        }
    }

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { code, grantResult ->
            if (code == requestCode) {
                mainHandler.post {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        updateState(ShizukuState.CONNECTED, null)
                    } else {
                        updateState(ShizukuState.NO_PERMISSION, "Bạn chưa cấp quyền Shizuku")
                    }
                }
            }
        }

    fun start() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        refreshState()
    }

    fun stop() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
    }

    fun createVirtualDisplay(displayName: String): DirectShizukuVirtualDisplay {
        return DirectShizukuVirtualDisplay(displayName)
    }

    fun isShizukuInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun refreshState() {
        if (!Shizuku.pingBinder()) {
            val st = if (isShizukuInstalled()) ShizukuState.NOT_RUNNING else ShizukuState.NOT_INSTALLED
            updateState(st, null)
            return
        }

        if (Shizuku.isPreV11()) {
            updateState(ShizukuState.NOT_RUNNING, "Cần cập nhật Shizuku bản mới (>= v11)")
            return
        }

        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (granted) {
            updateState(ShizukuState.CONNECTED, null)
        } else {
            updateState(ShizukuState.NO_PERMISSION, null)
        }
    }

    fun requestPermissionOrRefresh() {
        if (!Shizuku.pingBinder()) {
            refreshState()
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                updateState(ShizukuState.CONNECTED, null)
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                updateState(
                    ShizukuState.NO_PERMISSION,
                    "Hãy mở Shizuku → Ứng dụng được cấp quyền → bật DualSplit"
                )
            } else {
                Shizuku.requestPermission(requestCode)
            }
        } catch (t: Throwable) {
            updateState(ShizukuState.NOT_RUNNING, "Lỗi Shizuku: ${t.message}")
        }
    }

    private fun updateState(newState: ShizukuState, message: String?) {
        state = newState
        onStateChanged(newState, message)
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }
}
