package com.geminisplit.app.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import com.geminisplit.app.IVirtualDisplayService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process (shell UID 2000 or root UID 0).
 *
 * IMPORTANT: Constructors intentionally perform NO heavy work or hidden-API calls
 * so Shizuku's onServiceConnected() always fires immediately and reliably across
 * Android 10–16+ and strict OEM ROMs. All initialization is lazy.
 */
@Keep
class VirtualDisplayUserService : IVirtualDisplayService.Stub {

    @Volatile
    private var context: Context? = null

    @Volatile
    private var initialized: Boolean = false

    private var virtualDisplay: VirtualDisplay? = null
    private var currentDisplayId: Int = -1
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentDpi: Int = 0
    private var lastError: String = ""

    private var inputManagerObj: Any? = null
    private var injectInputEventMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var inputInjectBlocked: Boolean = false

    private val shellExecutor = Executors.newSingleThreadExecutor()

    // Fallback touch tracking if IInputManager.injectInputEvent is restricted on OEM ROMs
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    @Keep
    constructor() {
        this.context = null
    }

    @Keep
    constructor(context: Context) {
        this.context = context
    }

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        initialized = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (t: Throwable) {
                Log.w(TAG, "HiddenApiBypass skipped: ${t.message}")
            }
        }

        if (context == null) {
            context = obtainSystemContext()
        }
        initInputInjection()
    }

    @SuppressLint("PrivateApi")
    private fun obtainSystemContext(): Context? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
            val thread = systemMain.invoke(null)
            val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
            getSystemContext.invoke(thread) as? Context
        } catch (t: Throwable) {
            lastError = "obtainSystemContext: ${t.message}"
            Log.e(TAG, lastError, t)
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun initInputInjection() {
        try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, Context.INPUT_SERVICE) as? IBinder
            if (binder != null) {
                val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                inputManagerObj = asInterface.invoke(null, binder)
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
            Log.w(TAG, "initInputInjection failed: ${t.message}")
        }
    }

    @Synchronized
    override fun createOrUpdateDisplay(
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int
    ): Int {
        ensureInitialized()

        val safeW = width.coerceAtLeast(320)
        val safeH = height.coerceAtLeast(320)
        val safeDpi = dpi.coerceIn(120, 640)

        if (surface == null || !surface.isValid) {
            lastError = "Surface is null or invalid"
            return -1
        }

        val existing = virtualDisplay
        if (existing != null && currentDisplayId > 0) {
            return try {
                existing.surface = surface
                if (safeW != currentWidth || safeH != currentHeight || safeDpi != currentDpi) {
                    existing.resize(safeW, safeH, safeDpi)
                    currentWidth = safeW
                    currentHeight = safeH
                    currentDpi = safeDpi
                }
                currentDisplayId
            } catch (t: Throwable) {
                Log.w(TAG, "Updating existing display failed, recreating: ${t.message}")
                releaseDisplayInternal()
                createFreshDisplay(surface, safeW, safeH, safeDpi)
            }
        }

        return createFreshDisplay(surface, safeW, safeH, safeDpi)
    }

    private fun createFreshDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val ctx = context ?: obtainSystemContext() ?: run {
            lastError = "Unable to obtain system context in Shizuku process"
            return -1
        }
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: run {
            lastError = "DisplayManager unavailable"
            return -1
        }

        val flagSets = listOf(
            // Best: trusted + touch + rotates + destroys content on removal
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED,
            // Without ADD_TRUSTED_DISPLAY
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL,
            // Presentation + touch
            FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH,
            // Minimal public presentation display
            FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY,
            // Ultra minimal fallback
            FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY
        )

        var lastException: Throwable? = null
        for (flags in flagSets) {
            try {
                val vd = dm.createVirtualDisplay(
                    "GeminiSplitVD",
                    width,
                    height,
                    dpi,
                    surface,
                    flags,
                    null,
                    null
                )
                if (vd != null) {
                    virtualDisplay = vd
                    currentDisplayId = vd.display?.displayId ?: -1
                    currentWidth = width
                    currentHeight = height
                    currentDpi = dpi
                    lastError = ""
                    Log.i(TAG, "Created VirtualDisplay id=$currentDisplayId (${width}x${height}@$dpi) flags=$flags")
                    return currentDisplayId
                }
            } catch (t: Throwable) {
                lastException = t
                Log.w(TAG, "createVirtualDisplay flags=$flags failed: ${t.message}")
            }
        }

        lastError = lastException?.message ?: "createVirtualDisplay returned null"
        return -1
    }

    @Synchronized
    override fun resizeDisplay(width: Int, height: Int, dpi: Int) {
        val vd = virtualDisplay ?: return
        val safeW = width.coerceAtLeast(320)
        val safeH = height.coerceAtLeast(320)
        val safeDpi = dpi.coerceIn(120, 640)
        if (safeW == currentWidth && safeH == currentHeight && safeDpi == currentDpi) return
        try {
            vd.resize(safeW, safeH, safeDpi)
            currentWidth = safeW
            currentHeight = safeH
            currentDpi = safeDpi
        } catch (t: Throwable) {
            lastError = "resizeDisplay: ${t.message}"
            Log.w(TAG, lastError)
        }
    }

    @Synchronized
    override fun updateSurface(surface: Surface?) {
        val vd = virtualDisplay ?: return
        try {
            vd.surface = if (surface != null && surface.isValid) surface else null
        } catch (t: Throwable) {
            lastError = "updateSurface: ${t.message}"
        }
    }

    @Synchronized
    override fun releaseDisplay() {
        releaseDisplayInternal()
    }

    private fun releaseDisplayInternal() {
        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "releaseDisplay error: ${t.message}")
        } finally {
            virtualDisplay = null
            currentDisplayId = -1
        }
    }

    override fun getDisplayId(): Int = currentDisplayId

    override fun launchApp(packageName: String?, componentName: String?): String {
        ensureInitialized()
        val displayId = currentDisplayId
        if (displayId <= 0) {
            return "ERROR: VirtualDisplay chưa sẵn sàng"
        }
        val pkg = packageName?.trim().orEmpty()
        val cmp = componentName?.trim().orEmpty()
        if (pkg.isEmpty() && cmp.isEmpty()) {
            return "ERROR: Thiếu tên gói ứng dụng"
        }

        val cmdPrimary = if (cmp.isNotEmpty()) {
            "am start --user 0 --display $displayId -f 0x10000000 -n ${shellQuote(cmp)}"
        } else {
            "am start --user 0 --display $displayId -f 0x10000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellQuote(pkg)}"
        }

        val res = runShellInternal(cmdPrimary)
        if (!res.contains("Error", ignoreCase = true) && !res.contains("Exception", ignoreCase = true)) {
            lastError = ""
            return "OK: $res"
        }

        val fallbackCmd = if (pkg.isNotEmpty()) {
            "am start --display $displayId -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellQuote(pkg)}"
        } else {
            cmdPrimary
        }
        val res2 = runShellInternal(fallbackCmd)
        lastError = res2
        return if (!res2.contains("Error", ignoreCase = true) && !res2.contains("Exception", ignoreCase = true)) {
            "OK: $res2"
        } else {
            "ERROR: $res2"
        }
    }

    override fun injectMotionEvent(event: MotionEvent?): Boolean {
        ensureInitialized()
        val displayId = currentDisplayId
        if (event == null || displayId <= 0) return false

        if (!inputInjectBlocked && inputManagerObj != null && injectInputEventMethod != null) {
            try {
                val copy = MotionEvent.obtain(event)
                copy.source = InputDevice.SOURCE_TOUCHSCREEN
                setEventDisplayId(copy, displayId)
                val ok = injectInputEventMethod?.invoke(
                    inputManagerObj,
                    copy,
                    INJECT_INPUT_EVENT_MODE_ASYNC
                ) as? Boolean ?: false
                copy.recycle()
                if (ok) return true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "injectMotionEvent failed (${cause.javaClass.simpleName}): ${cause.message}")
                if (cause is SecurityException) {
                    inputInjectBlocked = true
                }
            }
        }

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
                        runShellInternal("input -d $displayId tap $x2 $y2")
                    } else {
                        runShellInternal("input -d $displayId swipe $x1 $y1 $x2 $y2 $dur")
                    }
                }
            }
        }
        return true
    }

    override fun injectKeyEvent(keyCode: Int, action: Int): Boolean {
        ensureInitialized()
        val displayId = currentDisplayId
        if (displayId <= 0) return false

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
                setEventDisplayId(ev, displayId)
                val ok = injectInputEventMethod?.invoke(
                    inputManagerObj,
                    ev,
                    INJECT_INPUT_EVENT_MODE_ASYNC
                ) as? Boolean ?: false
                if (ok) return true
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "injectKeyEvent failed: ${cause.message}")
                if (cause is SecurityException) {
                    inputInjectBlocked = true
                }
            }
        }

        if (action == KeyEvent.ACTION_UP) {
            shellExecutor.execute {
                runShellInternal("input -d $displayId keyevent $keyCode")
            }
        }
        return true
    }

    private fun setEventDisplayId(event: InputEvent, displayId: Int) {
        try {
            setDisplayIdMethod?.invoke(event, displayId)
        } catch (t: Throwable) {
            Log.w(TAG, "setDisplayId failed: ${t.message}")
        }
    }

    override fun execShell(command: String?): String {
        if (command.isNullOrBlank()) return ""
        return runShellInternal(command)
    }

    override fun getLastError(): String = lastError

    override fun destroy() {
        releaseDisplayInternal()
        try {
            shellExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        exitProcess(0)
    }

    private fun runShellInternal(command: String): String {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    out.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            process.waitFor()
            out.toString().trim()
        } catch (t: Throwable) {
            "Exception: ${t.message}"
        }
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    companion object {
        private const val TAG = "GeminiSplitVD"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        private const val FLAG_PUBLIC = 1 shl 0 // 1
        private const val FLAG_PRESENTATION = 1 shl 1 // 2
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3 // 8
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6 // 64
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7 // 128
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8 // 256
        private const val FLAG_TRUSTED = 1 shl 10 // 1024
    }
}
