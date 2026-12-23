package com.geminisplit.app

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.geminisplit.app.data.Prefs
import com.geminisplit.app.databinding.ActivityMainBinding
import com.geminisplit.app.model.AppEntry
import com.geminisplit.app.service.SplitScreenAccessibilityService
import com.geminisplit.app.shizuku.ShizukuManager
import com.geminisplit.app.shizuku.ShizukuState
import com.geminisplit.app.ui.AppPaneController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var shizukuManager: ShizukuManager

    private lateinit var leftPaneController: AppPaneController
    private lateinit var rightPaneController: AppPaneController

    private val mainHandler = Handler(Looper.getMainLooper())
    private var fullscreenMode: FullscreenMode = FullscreenMode.SPLIT
    private var toolbarsHidden = false
    private var lastSplitRatio = 0.50f

    private val resizeRunnable = Runnable {
        leftPaneController.syncVirtualDisplaySize()
        rightPaneController.syncVirtualDisplaySize()
    }

    private enum class FullscreenMode { SPLIT, LEFT_ONLY, RIGHT_ONLY }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        lastSplitRatio = prefs.splitRatio

        applyInsetsHandling()
        applySplitRatio(lastSplitRatio, persist = false)

        shizukuManager = ShizukuManager(this) { state, msg ->
            leftPaneController.onShizukuStateChanged(state, msg)
            rightPaneController.onShizukuStateChanged(state, msg)
        }

        leftPaneController = AppPaneController(
            context = this,
            paneKey = "left",
            displayName = "DualSplitLeft",
            defaultTitle = getString(R.string.pane_left_default),
            defaultTintColorRes = R.color.accent_blue,
            showShizukuPill = false,
            binding = binding.leftPane,
            prefs = prefs,
            shizukuManager = shizukuManager,
            scope = lifecycleScope,
            onShizukuAction = { handleShizukuAction() },
            onShowShizukuHelp = { showShizukuHelpDialog() },
            onRefreshAllApps = { loadInstalledApps() },
            onAppsMetaChanged = { refreshBothPanesMeta() },
            onToggleFullscreen = {
                toggleFullscreenMode(
                    if (fullscreenMode == FullscreenMode.LEFT_ONLY) FullscreenMode.SPLIT
                    else FullscreenMode.LEFT_ONLY
                )
            },
            isThisPaneFullscreen = { fullscreenMode == FullscreenMode.LEFT_ONLY },
            onHideToolbars = { setToolbarsHidden(true) },
            getSplitRatio = { lastSplitRatio }
        )

        rightPaneController = AppPaneController(
            context = this,
            paneKey = "right",
            displayName = "DualSplitRight",
            defaultTitle = getString(R.string.pane_right_default),
            defaultTintColorRes = R.color.accent_purple,
            showShizukuPill = true,
            binding = binding.rightPane,
            prefs = prefs,
            shizukuManager = shizukuManager,
            scope = lifecycleScope,
            onShizukuAction = { handleShizukuAction() },
            onShowShizukuHelp = { showShizukuHelpDialog() },
            onRefreshAllApps = { loadInstalledApps() },
            onAppsMetaChanged = { refreshBothPanesMeta() },
            onToggleFullscreen = {
                toggleFullscreenMode(
                    if (fullscreenMode == FullscreenMode.RIGHT_ONLY) FullscreenMode.SPLIT
                    else FullscreenMode.RIGHT_ONLY
                )
            },
            isThisPaneFullscreen = { fullscreenMode == FullscreenMode.RIGHT_ONLY },
            onHideToolbars = { setToolbarsHidden(true) },
            getSplitRatio = { lastSplitRatio }
        )

        leftPaneController.init()
        rightPaneController.init()

        binding.btnRestoreToolbars.setOnClickListener { setToolbarsHidden(false) }

        setupDividerDragging()
        setupBackNavigation()

        shizukuManager.start()
        loadInstalledApps()
    }

    private fun applyInsetsHandling() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(bars.bottom, ime.bottom)
            v.setPadding(bars.left, bars.top, bars.right, bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        shizukuManager.refreshState()
        if (shizukuManager.state == ShizukuState.CONNECTED) {
            mainHandler.postDelayed({
                leftPaneController.syncVirtualDisplaySize()
                rightPaneController.syncVirtualDisplaySize()
            }, 150L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        leftPaneController.release()
        rightPaneController.release()
        shizukuManager.stop()
        super.onDestroy()
    }

    private fun loadInstalledApps() {
        leftPaneController.setLoading(true)
        rightPaneController.setLoading(true)
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val pinned = prefs.getPinnedPackages()
                pm.queryIntentActivities(intent, 0)
                    .asSequence()
                    .filter { it.activityInfo.packageName != packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .map { ri ->
                        AppEntry(
                            label = ri.loadLabel(pm)?.toString() ?: ri.activityInfo.packageName,
                            packageName = ri.activityInfo.packageName,
                            activityName = ri.activityInfo.name,
                            icon = try {
                                ri.loadIcon(pm)
                            } catch (_: Throwable) {
                                null
                            },
                            isPinned = pinned.contains(ri.activityInfo.packageName)
                        )
                    }
                    .sortedWith(compareByDescending<AppEntry> { it.isPinned }.thenBy { it.label.lowercase() })
                    .toList()
            }
            leftPaneController.setApps(loaded)
            rightPaneController.setApps(loaded)
        }
    }

    private fun refreshBothPanesMeta() {
        leftPaneController.refreshQuickAndFilter()
        rightPaneController.refreshQuickAndFilter()
    }

    private fun setToolbarsHidden(hidden: Boolean) {
        toolbarsHidden = hidden
        leftPaneController.setToolbarVisible(!hidden)
        rightPaneController.setToolbarVisible(!hidden)
        binding.btnRestoreToolbars.visibility = if (hidden) View.VISIBLE else View.GONE
        mainHandler.postDelayed(resizeRunnable, 150L)
    }

    private fun toggleFullscreenMode(mode: FullscreenMode) {
        fullscreenMode = mode
        val leftView = binding.leftPane.root
        val rightView = binding.rightPane.root
        when (mode) {
            FullscreenMode.SPLIT -> {
                leftView.visibility = View.VISIBLE
                binding.dividerTouchArea.visibility = View.VISIBLE
                rightView.visibility = View.VISIBLE
                applySplitRatio(lastSplitRatio, persist = false)
            }

            FullscreenMode.LEFT_ONLY -> {
                leftView.visibility = View.VISIBLE
                binding.dividerTouchArea.visibility = View.GONE
                rightView.visibility = View.GONE
                (leftView.layoutParams as LinearLayout.LayoutParams).weight = 100f
                leftView.requestLayout()
            }

            FullscreenMode.RIGHT_ONLY -> {
                leftView.visibility = View.GONE
                binding.dividerTouchArea.visibility = View.GONE
                rightView.visibility = View.VISIBLE
                (rightView.layoutParams as LinearLayout.LayoutParams).weight = 100f
                rightView.requestLayout()
            }
        }
        mainHandler.postDelayed(resizeRunnable, 200L)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDividerDragging() {
        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    lastSplitRatio = 0.50f
                    applySplitRatio(lastSplitRatio, persist = true)
                    showRatioBadge(lastSplitRatio)
                    mainHandler.postDelayed({ binding.tvRatioToast.visibility = View.GONE }, 650L)
                    scheduleDisplayResize()
                    return true
                }
            }
        )

        var startRawX = 0f
        var startRatio = lastSplitRatio

        binding.dividerTouchArea.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            val totalWidth = binding.splitContainer.width.coerceAtLeast(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRatio = lastSplitRatio
                    binding.dividerHandle.setBackgroundColor(
                        ContextCompat.getColor(this, R.color.accent_blue)
                    )
                    showRatioBadge(lastSplitRatio)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val delta = event.rawX - startRawX
                    val newRatio = (startRatio + delta / totalWidth).coerceIn(0.25f, 0.75f)
                    lastSplitRatio = newRatio
                    applySplitRatio(newRatio, persist = false)
                    showRatioBadge(newRatio)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    binding.dividerHandle.setBackgroundResource(R.drawable.bg_handle)
                    binding.tvRatioToast.visibility = View.GONE
                    applySplitRatio(lastSplitRatio, persist = true)
                    scheduleDisplayResize()
                    true
                }

                else -> false
            }
        }
    }

    private fun applySplitRatio(ratio: Float, persist: Boolean) {
        val leftWeight = (ratio * 100f).coerceIn(25f, 75f)
        val rightWeight = 100f - leftWeight
        val leftView = binding.leftPane.root
        val rightView = binding.rightPane.root
        val lpLeft = leftView.layoutParams as LinearLayout.LayoutParams
        val lpRight = rightView.layoutParams as LinearLayout.LayoutParams
        lpLeft.weight = leftWeight
        lpRight.weight = rightWeight
        leftView.layoutParams = lpLeft
        rightView.layoutParams = lpRight
        if (persist) {
            prefs.splitRatio = ratio
        }
    }

    private fun showRatioBadge(ratio: Float) {
        val l = (ratio * 100f).roundToInt()
        val r = 100 - l
        binding.tvRatioToast.text = "$l%  |  $r%"
        binding.tvRatioToast.visibility = View.VISIBLE
    }

    private fun scheduleDisplayResize() {
        mainHandler.removeCallbacks(resizeRunnable)
        mainHandler.postDelayed(resizeRunnable, 220L)
    }

    private fun handleShizukuAction() {
        when (shizukuManager.state) {
            ShizukuState.CONNECTED -> {
                Toast.makeText(
                    this,
                    "Shizuku đã sẵn sàng! Chạm bất kỳ app nào ở cột trái hoặc phải.",
                    Toast.LENGTH_SHORT
                ).show()
            }

            ShizukuState.NO_PERMISSION -> {
                shizukuManager.requestPermissionOrRefresh()
            }

            ShizukuState.NOT_RUNNING -> {
                val intent = packageManager.getLaunchIntentForPackage(ShizukuManager.SHIZUKU_PACKAGE)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } else {
                    showShizukuHelpDialog()
                }
            }

            ShizukuState.NOT_INSTALLED -> {
                showShizukuHelpDialog()
            }
        }
    }

    private fun showShizukuHelpDialog() {
        val accOn = SplitScreenAccessibilityService.isEnabled()
        val msg = buildString {
            append("Để nhúng 2 ứng dụng chạy sống song song bên trong DualSplit, máy cần Shizuku (không cần root, hỗ trợ Android 10+):\n\n")
            append("1. Cài app Shizuku (CH Play hoặc GitHub: RikkaApps/Shizuku).\n")
            append("2. Mở Shizuku → Gỡ lỗi không dây (Wireless Debugging) → Bắt đầu.\n")
            append("3. Quay lại DualSplit → bấm \"Cấp quyền\".\n\n")
            append("Không muốn dùng Shizuku?\n")
            append("• Bật dịch vụ Trợ năng DualSplit để mở cặp app bằng Split-Screen gốc của Android.\n")
            append("• Trạng thái Trợ năng hiện tại: ")
            append(if (accOn) "ĐÃ BẬT" else "Chưa bật")
        }
        AlertDialog.Builder(this)
            .setTitle("Hướng dẫn Shizuku & Split-Screen")
            .setMessage(msg)
            .setPositiveButton("Mở cài đặt Trợ năng") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Throwable) {
                }
            }
            .setNeutralButton("Tải Shizuku") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest")
                        )
                    )
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    toolbarsHidden -> setToolbarsHidden(false)
                    fullscreenMode != FullscreenMode.SPLIT -> toggleFullscreenMode(FullscreenMode.SPLIT)
                    leftPaneController.isPickerVisible && leftPaneController.hasActiveVdApp ->
                        leftPaneController.showEmbeddedSurface()
                    rightPaneController.isPickerVisible && rightPaneController.hasActiveVdApp ->
                        rightPaneController.showEmbeddedSurface()
                    else -> moveTaskToBack(true)
                }
            }
        })
    }
}
