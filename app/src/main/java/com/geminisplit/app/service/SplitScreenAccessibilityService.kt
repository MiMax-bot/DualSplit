package com.geminisplit.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import java.lang.ref.WeakReference

/**
 * Optional fallback AccessibilityService for devices without Shizuku.
 * Triggers Android's native split-screen mode and launches the selected app alongside GeminiSplit.
 */
class SplitScreenAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed; only used for global split-screen action.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
    }

    fun openInNativeSplitScreen(targetIntent: Intent): Boolean {
        val toggled = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        if (!toggled) return false
        handler.postDelayed({
            try {
                targetIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                )
                startActivity(targetIntent)
            } catch (_: Throwable) {
            }
        }, 420L)
        return true
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<SplitScreenAccessibilityService>? = null

        val instance: SplitScreenAccessibilityService?
            get() = instanceRef?.get()

        fun isEnabled(): Boolean = instanceRef?.get() != null
    }
}
