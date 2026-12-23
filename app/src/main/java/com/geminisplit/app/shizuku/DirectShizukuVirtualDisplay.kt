package com.geminisplit.app.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.geminisplit.app.IVirtualDisplayService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Direct Shizuku VirtualDisplay implementation using ShizukuBinderWrapper + Shizuku.newProcess.
 *
 * Unlike Shizuku.bindUserService(), this does NOT spawn a child app_process, so it connects
 * instantaneously (<5ms) and avoids HiOS / Transsion / MIUI / ColorOS background-process killers
 * that commonly leave bindUserService() hanging forever on Android 12–16.
 */
class DirectShizukuVirtualDisplay(
    private val displayName: String = "DualSplitVD"
) : IVirtualDisplayService.Stub() {

    private var displayManagerObj: Any? = null
    private var displayManagerClass: Class<*>? = null
    private var callbackToken: Any? = null
    private var currentDisplayId: Int = -1
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentDpi: Int = 0
    private var lastError: String = ""

    private var inputManagerObj: Any? = null
    private var injectInputEventMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var inputInjectBlocked: Boolean = false

    private var newProcessMethod: Method? = null
    private var initialized = false

    private val shellExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { cmd -> mainHandler.post(cmd) }

    // Fallback touch tracking if IInputManager.injectInputEvent throws SecurityException
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    @Synchronized
    private fun ensureInitialized(): Boolean {
        if (initialized && displayManagerObj != null) return true
        initialized = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (t: Throwable) {
                Log.w(TAG, "HiddenApiBypass warning: ${t.message}")
            }
        }

        // 1. Obtain wrapped IDisplayManager through Shizuku server (shell UID 2000)
        try {
            val rawDisplayBinder = SystemServiceHelper.getSystemService(Context.DISPLAY_SERVICE)
                ?: throw IllegalStateException("SystemServiceHelper('display') returned null")
            val wrapped = ShizukuBinderWrapper(rawDisplayBinder)
            val stubClass = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            displayManagerObj = stubClass.getMethod("asInterface", IBinder::class.java)
                .invoke(null, wrapped)
            displayManagerClass = Class.forName("android.hardware.display.IDisplayManager")
        } catch (t: Throwable) {
            lastError = "IDisplayManager init: ${rootCauseMessage(t)}"
            Log.e(TAG, lastError, t)
            return false
        }

        // 2. Obtain wrapped IInputManager through Shizuku server
        try {
            val rawInputBinder = SystemServiceHelper.getSystemService(Context.INPUT_SERVICE)
            if (rawInputBinder != null) {
                val wrapped = ShizukuBinderWrapper(rawInputBinder)
                val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
                inputManagerObj = stubClass.getMethod("asInterface", IBinder::class.java)
                    .invoke(null, wrapped)
                injectInputEventMethod = inputManagerObj?.javaClass?.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
            }
            setDisplayIdMethod = try {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            } catch (_: Throwable) {
                try {
                    MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                } catch (_: Throwable) {
                    null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IInputManager init warning: ${rootCauseMessage(t)}")
        }

        // 3. Cache Shizuku.newProcess via reflection (for fast `am start --display`)
        try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            newProcessMethod = m
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku.newProcess reflection warning: ${rootCauseMessage(t)}")
        }

        return displayManagerObj != null
    }

    @Synchronized
    override fun createOrUpdateDisplay(
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int
    ): Int {
        if (!ensureInitialized()) return -1

        val safeW = width.coerceAtLeast(320)
        val safeH = height.coerceAtLeast(320)
        val safeDpi = dpi.coerceIn(120, 640)

        if (surface == null || !surface.isValid) {
            lastError = "Surface is null or invalid"
            return -1
        }

        // Reuse existing VirtualDisplay if alive
        if (callbackToken != null && currentDisplayId > 0) {
            return try {
                setVirtualDisplaySurfaceInternal(surface)
                if (safeW != currentWidth || safeH != currentHeight || safeDpi != currentDpi) {
                    resizeVirtualDisplayInternal(safeW, safeH, safeDpi)
                }
                currentDisplayId
            } catch (t: Throwable) {
                Log.w(TAG, "Reuse VD failed, recreating: ${rootCauseMessage(t)}")
                releaseDisplayInternal()
                createFreshDisplay(surface, safeW, safeH, safeDpi)
            }
        }

        return createFreshDisplay(surface, safeW, safeH, safeDpi)
    }

    @SuppressLint("PrivateApi")
    private fun createCallbackToken(): Any? {
        val cbClass = Class.forName("android.hardware.display.DisplayManagerGlobal\$VirtualDisplayCallback")
        val constructors = cbClass.declaredConstructors
        for (c in constructors) {
            c.isAccessible = true
            val params = c.parameterTypes
            try {
                when {
                    params.size == 2 && Executor::class.java.isAssignableFrom(params[1]) -> {
                        return c.newInstance(null, mainExecutor)
                    }
                    params.size == 2 && Handler::class.java.isAssignableFrom(params[1]) -> {
                        return c.newInstance(null, mainHandler)
                    }
                    params.isEmpty() -> {
                        return c.newInstance()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun createFreshDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val dm = displayManagerObj ?: return -1
        val dmClass = displayManagerClass ?: return -1

        val token = try {
            createCallbackToken()
        } catch (t: Throwable) {
            lastError = "VirtualDisplayCallback: ${rootCauseMessage(t)}"
            Log.e(TAG, lastError, t)
            return -1
        } ?: run {
            lastError = "Không tạo được VirtualDisplayCallback"
            return -1
        }

        // Progressive flag fallback from richest to most compatible across Android 10–16
        val flagSets = listOf(
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED,
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL,
            FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH,
            FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY,
            FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY
        )

        var lastErr: Throwable? = null
        val useShellPkg = if (Shizuku.getUid() == 0) "android" else "com.android.shell"

        for (flags in flagSets) {
            // Try API 30+ VirtualDisplayConfig signature first
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val config = buildVirtualDisplayConfig(displayName, width, height, dpi, surface, flags)
                    val id = invokeCreateVirtualDisplayWithConfig(dm, dmClass, config, token, useShellPkg)
                    if (id > 0) {
                        callbackToken = token
                        currentDisplayId = id
                        currentWidth = width
                        currentHeight = height
                        currentDpi = dpi
                        lastError = ""
                        Log.i(TAG, "Direct VD created id=$id (${width}x${height}@$dpi) flags=$flags")
                        return id
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    Log.w(TAG, "Direct VD (config) flags=$flags failed: ${rootCauseMessage(t)}")
                }
            }

            // Fallback: API 29 / legacy flat-parameter signature
            try {
                val id = invokeCreateVirtualDisplayLegacy(dm, dmClass, token, useShellPkg, width, height, dpi, surface, flags)
                if (id > 0) {
                    callbackToken = token
                    currentDisplayId = id
                    currentWidth = width
                    currentHeight = height
                    currentDpi = dpi
                    lastError = ""
                    Log.i(TAG, "Direct VD (legacy) created id=$id (${width}x${height}@$dpi) flags=$flags")
                    return id
                }
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Direct VD (legacy) flags=$flags failed: ${rootCauseMessage(t)}")
            }
        }

        lastError = lastErr?.let { rootCauseMessage(it) } ?: "createVirtualDisplay trả về -1"
        return -1
    }

    @SuppressLint("PrivateApi")
    private fun buildVirtualDisplayConfig(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): Any {
        val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
        val ctor = builderClass.getConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        val builder = ctor.newInstance(name, width, height, dpi)
        builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
        builderClass.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
        return builderClass.getMethod("build").invoke(builder)!!
    }

    private fun invokeCreateVirtualDisplayWithConfig(
        dm: Any,
        dmClass: Class<*>,
        config: Any,
        token: Any,
        packageName: String
    ): Int {
        val ivdCallbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback")
        val mediaProjClass = Class.forName("android.media.projection.IMediaProjection")
        val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
        val method = dmClass.getMethod(
            "createVirtualDisplay",
            configClass,
            ivdCallbackClass,
            mediaProjClass,
            String::class.java
        )
        return method.invoke(dm, config, token, null, packageName) as? Int ?: -1
    }

    private fun invokeCreateVirtualDisplayLegacy(
        dm: Any,
        dmClass: Class<*>,
        token: Any,
        packageName: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): Int {
        val ivdCallbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback")
        val mediaProjClass = Class.forName("android.media.projection.IMediaProjection")
        // Android 10 (API 29): (callback, projection, pkg, name, w, h, dpi, surface, flags, uniqueId)
        val method10 = dmClass.methods.firstOrNull {
            it.name == "createVirtualDisplay" && it.parameterTypes.size == 10
        }
        if (method10 != null) {
            return method10.invoke(
                dm,
                token,
                null,
                packageName,
                displayName,
                width,
                height,
                dpi,
                surface,
                flags,
                null
            ) as? Int ?: -1
        }
        throw NoSuchMethodException(
            "No matching createVirtualDisplay overload found (params: ${
                dmClass.methods.filter { it.name == "createVirtualDisplay" }
                    .joinToString { it.parameterTypes.joinToString(",", "(", ")") { p -> p.simpleName } }
            })"
        )
    }

    private fun resizeVirtualDisplayInternal(width: Int, height: Int, dpi: Int) {
        val dm = displayManagerObj ?: return
        val dmClass = displayManagerClass ?: return
        val token = callbackToken ?: return
        val ivdCallbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback")
        dmClass.getMethod(
            "resizeVirtualDisplay",
            ivdCallbackClass,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).invoke(dm, token, width, height, dpi)
        currentWidth = width
        currentHeight = height
        currentDpi = dpi
    }

    private fun setVirtualDisplaySurfaceInternal(surface: Surface?) {
        val dm = displayManagerObj ?: return
        val dmClass = displayManagerClass ?: return
        val token = callbackToken ?: return
        val ivdCallbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback")
        dmClass.getMethod(
            "setVirtualDisplaySurface",
            ivdCallbackClass,
            Surface::class.java
        ).invoke(dm, token, surface)
    }

    @Synchronized
    override fun resizeDisplay(width: Int, height: Int, dpi: Int) {
        val safeW = width.coerceAtLeast(320)
        val safeH = height.coerceAtLeast(320)
        val safeDpi = dpi.coerceIn(120, 640)
        if (safeW == currentWidth && safeH == currentHeight && safeDpi == currentDpi) return
        try {
            resizeVirtualDisplayInternal(safeW, safeH, safeDpi)
        } catch (t: Throwable) {
            lastError = "resizeDisplay: ${rootCauseMessage(t)}"
        }
    }

    @Synchronized
    override fun updateSurface(surface: Surface?) {
        try {
            setVirtualDisplaySurfaceInternal(if (surface != null && surface.isValid) surface else null)
        } catch (t: Throwable) {
            lastError = "updateSurface: ${rootCauseMessage(t)}"
        }
    }

    @Synchronized
    override fun releaseDisplay() {
        releaseDisplayInternal()
    }

    private fun releaseDisplayInternal() {
        val token = callbackToken
        val dm = displayManagerObj
        val dmClass = displayManagerClass
        if (token != null && dm != null && dmClass != null) {
            try {
                val ivdCallbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback")
                dmClass.getMethod("releaseVirtualDisplay", ivdCallbackClass).invoke(dm, token)
            } catch (t: Throwable) {
                Log.w(TAG, "releaseVirtualDisplay warning: ${rootCauseMessage(t)}")
            }
        }
        callbackToken = null
        currentDisplayId = -1
    }

    override fun getDisplayId(): Int = currentDisplayId

    override fun launchApp(packageName: String?, componentName: String?): String {
        if (!ensureInitialized()) return "ERROR: $lastError"
        val displayId = currentDisplayId
        if (displayId <= 0) return "ERROR: VirtualDisplay chưa sẵn sàng"

        val pkg = packageName?.trim().orEmpty()
        val cmp = componentName?.trim().orEmpty()
        if (pkg.isEmpty() && cmp.isEmpty()) return "ERROR: Thiếu tên gói ứng dụng"

        val cmdPrimary = if (cmp.isNotEmpty()) {
            "am start --user 0 --display $displayId -f 0x10000000 -n ${shellQuote(cmp)}"
        } else {
            "am start --user 0 --display $displayId -f 0x10000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellQuote(pkg)}"
        }

        val res = runShizukuShell(cmdPrimary)
        if (!res.contains("Error", ignoreCase = true) && !res.contains("Exception", ignoreCase = true)) {
            lastError = ""
            return "OK: $res"
        }

        val fallbackCmd = if (pkg.isNotEmpty()) {
            "am start --display $displayId -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellQuote(pkg)}"
        } else {
            cmdPrimary
        }
        val res2 = runShizukuShell(fallbackCmd)
        lastError = res2
        return if (!res2.contains("Error", ignoreCase = true) && !res2.contains("Exception", ignoreCase = true)) {
            "OK: $res2"
        } else {
            "ERROR: $res2"
        }
    }

    override fun injectMotionEvent(event: MotionEvent?): Boolean {
        if (event == null || currentDisplayId <= 0) return false
        val displayId = currentDisplayId

        if (!inputInjectBlocked && inputManagerObj != null && injectInputEventMethod != null) {
            try {
                val copy = MotionEvent.obtain(event)
                copy.source = InputDevice.SOURCE_TOUCHSCREEN
                setDisplayIdMethod?.invoke(copy, displayId)
                val ok = injectInputEventMethod?.invoke(
                    inputManagerObj,
                    copy,
                    INJECT_INPUT_EVENT_MODE_ASYNC
                ) as? Boolean ?: false
                copy.recycle()
                if (ok) return true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "Direct injectMotionEvent failed: ${cause.message}")
                if (cause is SecurityException) inputInjectBlocked = true
            }
        }

        // Shell fallback via Shizuku.newProcess
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = event.eventTime
            }

            MotionEvent.ACTION_UP -> {
                val x1 = downX.toInt()
                val y1 = downY.toInt()
                val x2 = event.x.toInt()
                val y2 = event.y.toInt()
                val dx = abs(x2 - x1)
                val dy = abs(y2 - y1)
                val dur = (event.eventTime - downTime).coerceIn(50L, 1200L)
                shellExecutor.execute {
                    if (dx < 18 && dy < 18) {
                        runShizukuShell("input -d $displayId tap $x2 $y2")
                    } else {
                        runShizukuShell("input -d $displayId swipe $x1 $y1 $x2 $y2 $dur")
                    }
                }
            }
        }
        return true
    }

    override fun injectKeyEvent(keyCode: Int, action: Int): Boolean {
        if (currentDisplayId <= 0) return false
        val displayId = currentDisplayId

        if (!inputInjectBlocked && inputManagerObj != null && injectInputEventMethod != null) {
            try {
                val now = SystemClock.uptimeMillis()
                val ev = KeyEvent(
                    now,
                    now,
                    action,
                    keyCode,
                    0,
                    0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0,
                    KeyEvent.FLAG_FROM_SYSTEM,
                    InputDevice.SOURCE_KEYBOARD
                )
                setDisplayIdMethod?.invoke(ev, displayId)
                val ok = injectInputEventMethod?.invoke(
                    inputManagerObj,
                    ev,
                    INJECT_INPUT_EVENT_MODE_ASYNC
                ) as? Boolean ?: false
                if (ok) return true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "Direct injectKeyEvent failed: ${cause.message}")
                if (cause is SecurityException) inputInjectBlocked = true
            }
        }

        if (action == KeyEvent.ACTION_UP) {
            shellExecutor.execute {
                runShizukuShell("input -d $displayId keyevent $keyCode")
            }
        }
        return true
    }

    override fun execShell(command: String?): String {
        if (command.isNullOrBlank()) return ""
        return runShizukuShell(command)
    }

    override fun getLastError(): String = lastError

    override fun destroy() {
        releaseDisplayInternal()
        shellExecutor.shutdownNow()
    }

    private fun runShizukuShell(command: String): String {
        val m = newProcessMethod ?: return "Exception: Shizuku.newProcess unavailable"
        return try {
            val process = m.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val out = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    out.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    out.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            process.waitFor()
            out.toString().trim()
        } catch (t: Throwable) {
            "Exception: ${rootCauseMessage(t)}"
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    private fun rootCauseMessage(t: Throwable): String {
        val c = t.cause ?: t
        return "${c.javaClass.simpleName}: ${c.message ?: ""}"
    }

    companion object {
        private const val TAG = "GeminiSplitDirectVD"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        private const val FLAG_PUBLIC = 1 shl 0
        private const val FLAG_PRESENTATION = 1 shl 1
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
    }
}
