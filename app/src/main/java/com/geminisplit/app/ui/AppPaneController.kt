package com.geminisplit.app.ui

import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.geminisplit.app.R
import com.geminisplit.app.data.Prefs
import com.geminisplit.app.databinding.ViewAppPaneBinding
import com.geminisplit.app.model.AppEntry
import com.geminisplit.app.service.SplitScreenAccessibilityService
import com.geminisplit.app.shizuku.DirectShizukuVirtualDisplay
import com.geminisplit.app.shizuku.ShizukuManager
import com.geminisplit.app.shizuku.ShizukuState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Self-contained controller for one split-screen column.
 * Hosts its own App Picker, TextureView surface, touch/key forwarding,
 * and an independent DirectShizukuVirtualDisplay instance.
 */
class AppPaneController(
    private val context: Context,
    val paneKey: String,
    private val displayName: String,
    private val defaultTitle: String,
    private val defaultTintColorRes: Int,
    private val showShizukuPill: Boolean,
    private val binding: ViewAppPaneBinding,
    private val prefs: Prefs,
    private val shizukuManager: ShizukuManager,
    private val scope: LifecycleCoroutineScope,
    private val onShizukuAction: () -> Unit,
    private val onShowShizukuHelp: () -> Unit,
    private val onRefreshAllApps: () -> Unit,
    private val onAppsMetaChanged: () -> Unit,
    private val onToggleFullscreen: () -> Unit,
    private val isThisPaneFullscreen: () -> Boolean,
    private val onHideToolbars: () -> Unit,
    private val getSplitRatio: () -> Float
) {
    private val gridAdapter = AppGridAdapter(
        onClick = { entry -> onAppClicked(entry) },
        onLongClick = { entry -> showAppOptionsDialog(entry) }
    )
    private val quickAdapter = AppChipAdapter(
        onClick = { entry -> onAppClicked(entry) },
        onLongClick = { entry -> showAppOptionsDialog(entry) }
    )

    private var allApps: List<AppEntry> = emptyList()
    private var virtualDisplay: DirectShizukuVirtualDisplay? = null
    private var vdSurface: Surface? = null
    private var vdWidth = 0
    private var vdHeight = 0

    var currentApp: AppEntry? = null
        private set

    var hasActiveVdApp: Boolean = false
        private set

    val isPickerVisible: Boolean
        get() = binding.appPickerPanel.visibility == View.VISIBLE

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun init() {
        binding.tvAppName.text = defaultTitle
        binding.ivAppIcon.imageTintList =
            ContextCompat.getColorStateList(context, defaultTintColorRes)
        binding.tvShizukuStatus.visibility = if (showShizukuPill) View.VISIBLE else View.GONE

        binding.rvAppsGrid.layoutManager = GridLayoutManager(context, 3)
        binding.rvAppsGrid.adapter = gridAdapter

        binding.rvQuickApps.layoutManager =
            LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        binding.rvQuickApps.adapter = quickAdapter

        binding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterApps(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.tvShizukuStatus.setOnClickListener { onShizukuAction() }
        binding.btnBannerAction.setOnClickListener { onShizukuAction() }

        binding.btnBack.setOnClickListener {
            if (isPickerVisible && hasActiveVdApp) {
                showEmbeddedSurface()
            } else if (hasActiveVdApp && shizukuManager.state == ShizukuState.CONNECTED) {
                sendKey(KeyEvent.KEYCODE_BACK)
            } else {
                showAppPicker()
            }
        }

        binding.btnApps.setOnClickListener {
            if (isPickerVisible && hasActiveVdApp) {
                showEmbeddedSurface()
            } else {
                showAppPicker()
            }
        }

        binding.btnReturnToApp.setOnClickListener {
            if (hasActiveVdApp) showEmbeddedSurface()
        }

        binding.btnMenu.setOnClickListener { anchor ->
            showMenu(anchor)
        }

        binding.vdTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                vdSurface?.release()
                vdSurface = Surface(surfaceTexture)
                vdWidth = width
                vdHeight = height
                if (hasActiveVdApp && shizukuManager.state == ShizukuState.CONNECTED) {
                    syncVirtualDisplaySize()
                }
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                vdWidth = width
                vdHeight = height
                if (hasActiveVdApp && shizukuManager.state == ShizukuState.CONNECTED) {
                    binding.vdTextureView.postDelayed({ syncVirtualDisplaySize() }, 120L)
                }
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                val vd = virtualDisplay
                if (vd != null) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            vd.updateSurface(null)
                        } catch (_: Throwable) {
                        }
                    }
                }
                vdSurface?.release()
                vdSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
        }

        binding.vdTextureView.setOnTouchListener { _, event ->
            val vd = virtualDisplay ?: return@setOnTouchListener false
            if (!hasActiveVdApp || shizukuManager.state != ShizukuState.CONNECTED) {
                return@setOnTouchListener false
            }
            val copy = MotionEvent.obtain(event)
            scope.launch(Dispatchers.IO) {
                try {
                    vd.injectMotionEvent(copy)
                } catch (_: Throwable) {
                } finally {
                    copy.recycle()
                }
            }
            true
        }
    }

    fun setToolbarVisible(visible: Boolean) {
        binding.paneToolbar.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun setLoading(loading: Boolean) {
        binding.pbAppsLoading.visibility = if (loading) View.VISIBLE else View.GONE
    }

    fun setApps(apps: List<AppEntry>) {
        allApps = apps
        setLoading(false)
        refreshQuickRow()
        filterApps(binding.etSearchApps.text?.toString().orEmpty())

        if (currentApp == null) {
            val lastPkg = prefs.getLastAppPackage(paneKey)
            if (!lastPkg.isNullOrBlank()) {
                currentApp = allApps.firstOrNull { it.packageName == lastPkg }
            }
        }
    }

    fun refreshQuickAndFilter() {
        refreshQuickRow()
        filterApps(binding.etSearchApps.text?.toString().orEmpty())
    }

    fun onShizukuStateChanged(state: ShizukuState, message: String?) {
        when (state) {
            ShizukuState.CONNECTED -> {
                if (showShizukuPill) {
                    binding.tvShizukuStatus.text = context.getString(R.string.shizuku_connected)
                    binding.tvShizukuStatus.setTextColor(
                        ContextCompat.getColor(context, R.color.status_green)
                    )
                    binding.tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
                }
                binding.shizukuBanner.visibility = View.GONE
            }

            ShizukuState.NO_PERMISSION -> {
                if (showShizukuPill) {
                    binding.tvShizukuStatus.text = context.getString(R.string.shizuku_no_perm)
                    binding.tvShizukuStatus.setTextColor(
                        ContextCompat.getColor(context, R.color.status_amber)
                    )
                    binding.tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_amber)
                }
                binding.shizukuBanner.visibility = View.VISIBLE
                binding.tvBannerText.text = message ?: context.getString(R.string.banner_no_perm)
                binding.btnBannerAction.text = "Cấp quyền"
            }

            ShizukuState.NOT_RUNNING -> {
                if (showShizukuPill) {
                    binding.tvShizukuStatus.text = context.getString(R.string.shizuku_off)
                    binding.tvShizukuStatus.setTextColor(
                        ContextCompat.getColor(context, R.color.status_amber)
                    )
                    binding.tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_amber)
                }
                binding.shizukuBanner.visibility = View.VISIBLE
                binding.tvBannerText.text = message ?: context.getString(R.string.banner_not_running)
                binding.btnBannerAction.text = "Mở Shizuku"
            }

            ShizukuState.NOT_INSTALLED -> {
                if (showShizukuPill) {
                    binding.tvShizukuStatus.text = context.getString(R.string.shizuku_missing)
                    binding.tvShizukuStatus.setTextColor(
                        ContextCompat.getColor(context, R.color.status_amber)
                    )
                    binding.tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_amber)
                }
                binding.shizukuBanner.visibility = View.VISIBLE
                binding.tvBannerText.text = message ?: context.getString(R.string.banner_missing)
                binding.btnBannerAction.text = "Hướng dẫn"
            }
        }
    }

    fun syncVirtualDisplaySize() {
        val vd = virtualDisplay ?: return
        val surface = vdSurface
        if (surface == null || !surface.isValid || !hasActiveVdApp) return
        if (shizukuManager.state != ShizukuState.CONNECTED) return

        val w = binding.vdTextureView.width.takeIf { it >= 320 } ?: vdWidth
        val h = binding.vdTextureView.height.takeIf { it >= 320 } ?: vdHeight
        if (w < 320 || h < 320) return
        val dpi = (context.resources.displayMetrics.densityDpi * prefs.getDpiScale(paneKey)).roundToInt()

        scope.launch(Dispatchers.IO) {
            try {
                vd.createOrUpdateDisplay(surface, w, h, dpi)
            } catch (_: Throwable) {
            }
        }
    }

    fun showEmbeddedSurface() {
        binding.vdTextureView.visibility = View.VISIBLE
        binding.appPickerPanel.visibility = View.GONE
    }

    fun showAppPicker() {
        binding.appPickerPanel.visibility = View.VISIBLE
        binding.btnReturnToApp.visibility = if (hasActiveVdApp) View.VISIBLE else View.GONE
        binding.tvVdHint.visibility = View.GONE
    }

    fun release() {
        val vd = virtualDisplay
        virtualDisplay = null
        hasActiveVdApp = false
        try {
            vd?.destroy()
        } catch (_: Throwable) {
        }
        vdSurface?.release()
        vdSurface = null
    }

    private fun refreshQuickRow() {
        val pinned = prefs.getPinnedPackages()
        val recents = prefs.getRecentPackages()
        val byPkg = allApps.associateBy { it.packageName }
        val quick = mutableListOf<AppEntry>()
        val seen = mutableSetOf<String>()

        pinned.forEach { pkg ->
            byPkg[pkg]?.let {
                if (seen.add(pkg)) quick.add(it.copy(isPinned = true))
            }
        }
        recents.forEach { pkg ->
            byPkg[pkg]?.let {
                if (seen.add(pkg)) quick.add(it)
            }
        }
        if (quick.isNotEmpty()) {
            binding.rvQuickApps.visibility = View.VISIBLE
            quickAdapter.submitList(quick)
        } else {
            binding.rvQuickApps.visibility = View.GONE
        }
    }

    private fun filterApps(query: String) {
        val q = query.trim().lowercase()
        val pinned = prefs.getPinnedPackages()
        val filtered = allApps
            .filter {
                q.isEmpty() ||
                    it.label.lowercase().contains(q) ||
                    it.packageName.lowercase().contains(q)
            }
            .map { it.copy(isPinned = pinned.contains(it.packageName)) }
            .sortedWith(compareByDescending<AppEntry> { it.isPinned }.thenBy { it.label.lowercase() })
        gridAdapter.submitList(filtered)
    }

    private fun onAppClicked(entry: AppEntry) {
        prefs.pushRecent(entry.packageName)
        prefs.setLastApp(paneKey, entry.packageName, entry.activityName)
        onAppsMetaChanged()

        if (shizukuManager.state == ShizukuState.CONNECTED) {
            launchInVirtualDisplay(entry)
        } else {
            showFallbackLaunchDialog(entry)
        }
    }

    private fun launchInVirtualDisplay(entry: AppEntry) {
        if (shizukuManager.state != ShizukuState.CONNECTED) {
            onShizukuAction()
            return
        }

        val vd = virtualDisplay ?: shizukuManager.createVirtualDisplay(displayName).also {
            virtualDisplay = it
        }

        currentApp = entry
        binding.tvAppName.text = entry.label
        binding.ivAppIcon.imageTintList = null
        binding.ivAppIcon.setImageDrawable(entry.icon)

        showEmbeddedSurface()
        binding.tvVdHint.text = "Đang mở ${entry.label}…"
        binding.tvVdHint.visibility = View.VISIBLE

        binding.vdTextureView.post {
            val w = binding.vdTextureView.width.coerceAtLeast(360)
            val h = binding.vdTextureView.height.coerceAtLeast(360)
            vdWidth = w
            vdHeight = h
            val dpi = (context.resources.displayMetrics.densityDpi * prefs.getDpiScale(paneKey)).roundToInt()

            val st = binding.vdTextureView.surfaceTexture
            if (st == null) {
                binding.tvVdHint.text = "Surface chưa sẵn sàng, hãy thử lại."
                return@post
            }
            if (vdSurface == null || vdSurface?.isValid == false) {
                vdSurface?.release()
                vdSurface = Surface(st)
            }
            val surface = vdSurface ?: return@post

            scope.launch(Dispatchers.IO) {
                val displayId = try {
                    vd.createOrUpdateDisplay(surface, w, h, dpi)
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        binding.tvVdHint.text = "Lỗi tạo VirtualDisplay: ${t.message}"
                    }
                    return@launch
                }

                if (displayId <= 0) {
                    val err = try { vd.lastError } catch (_: Throwable) { "Không xác định" }
                    withContext(Dispatchers.Main) {
                        binding.tvVdHint.text = "Không tạo được VirtualDisplay:\n$err"
                    }
                    return@launch
                }

                val result = try {
                    vd.launchApp(entry.packageName, entry.componentName)
                } catch (t: Throwable) {
                    "ERROR: ${t.message}"
                }

                withContext(Dispatchers.Main) {
                    if (result.startsWith("OK")) {
                        hasActiveVdApp = true
                        binding.tvVdHint.visibility = View.GONE
                        binding.btnReturnToApp.visibility = View.VISIBLE
                    } else {
                        hasActiveVdApp = false
                        binding.tvVdHint.text = "Không mở được ${entry.label}:\n$result"
                    }
                }
            }
        }
    }

    private fun sendKey(keyCode: Int) {
        val vd = virtualDisplay ?: return
        if (!hasActiveVdApp) return
        scope.launch(Dispatchers.IO) {
            try {
                vd.injectKeyEvent(keyCode, KeyEvent.ACTION_DOWN)
                vd.injectKeyEvent(keyCode, KeyEvent.ACTION_UP)
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseCurrentVirtualDisplay() {
        val vd = virtualDisplay
        hasActiveVdApp = false
        currentApp = null
        binding.btnReturnToApp.visibility = View.GONE
        binding.tvAppName.text = defaultTitle
        binding.ivAppIcon.setImageResource(R.drawable.ic_apps)
        binding.ivAppIcon.imageTintList =
            ContextCompat.getColorStateList(context, defaultTintColorRes)
        if (vd != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    vd.releaseDisplay()
                } catch (_: Throwable) {
                }
            }
        }
        showAppPicker()
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(context, anchor)
        val app = currentApp
        val dpiPct = (prefs.getDpiScale(paneKey) * 100f).roundToInt()

        menu.menu.add(0, 1, 0, "Về màn hình chính của app (HOME)")
        menu.menu.add(0, 2, 1, "Khởi chạy lại app hiện tại")
        menu.menu.add(0, 3, 2, "Mở app ở Split-Screen Android")
        menu.menu.add(0, 4, 3, "Mở app Toàn màn hình")
        menu.menu.add(0, 5, 4, "Chỉnh độ phóng đại (DPI): hiện $dpiPct%")
        menu.menu.add(
            0, 6, 5,
            if (isThisPaneFullscreen()) "Hiện lại 2 cột" else "Phóng rộng cột này toàn màn hình"
        )
        menu.menu.add(0, 7, 6, "Ẩn thanh công cụ (toàn màn hình gọn)")
        menu.menu.add(0, 8, 7, "Cài đặt / Hướng dẫn Shizuku")
        menu.menu.add(0, 9, 8, "Làm mới danh sách ứng dụng")
        if (app != null && hasActiveVdApp) {
            menu.menu.add(0, 10, 9, "Đóng màn hình ảo cột này")
        }

        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> sendKey(KeyEvent.KEYCODE_HOME)
                2 -> app?.let { launchInVirtualDisplay(it) }
                3 -> app?.let { launchFallbackSplitScreen(it) }
                4 -> app?.let { launchFallbackFullscreen(it) }
                5 -> showDpiDialog()
                6 -> onToggleFullscreen()
                7 -> onHideToolbars()
                8 -> onShowShizukuHelp()
                9 -> onRefreshAllApps()
                10 -> releaseCurrentVirtualDisplay()
            }
            true
        }
        menu.show()
    }

    private fun showDpiDialog() {
        val labels = arrayOf(
            "Nhỏ gọn (70% - hiển thị nhiều)",
            "Cân đối (85% - khuyên dùng)",
            "Tiêu chuẩn (100%)",
            "Lớn dễ đọc (120%)"
        )
        val values = floatArrayOf(0.70f, 0.85f, 1.00f, 1.20f)
        val current = prefs.getDpiScale(paneKey)
        val currentIdx = values.indices.minByOrNull { abs(values[it] - current) } ?: 1
        AlertDialog.Builder(context)
            .setTitle("Tỉ lệ hiển thị — $defaultTitle")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                prefs.setDpiScale(paneKey, values[which])
                syncVirtualDisplaySize()
                dialog.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showAppOptionsDialog(entry: AppEntry) {
        val isPinned = prefs.getPinnedPackages().contains(entry.packageName)
        val options = arrayOf(
            if (isPinned) "Bỏ ghim khỏi thanh nhanh" else "Ghim lên thanh nhanh",
            "Nhúng vào $defaultTitle (Shizuku VirtualDisplay)",
            "Mở chia đôi màn hình gốc (Split-Screen)",
            "Mở cửa sổ nổi (Freeform)",
            "Mở toàn màn hình"
        )
        AlertDialog.Builder(context)
            .setTitle(entry.label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val now = prefs.togglePinned(entry.packageName)
                        Toast.makeText(
                            context,
                            if (now) "Đã ghim ${entry.label}" else "Đã bỏ ghim ${entry.label}",
                            Toast.LENGTH_SHORT
                        ).show()
                        onAppsMetaChanged()
                    }
                    1 -> launchInVirtualDisplay(entry)
                    2 -> launchFallbackSplitScreen(entry)
                    3 -> launchFallbackFreeform(entry)
                    4 -> launchFallbackFullscreen(entry)
                }
            }
            .show()
    }

    private fun showFallbackLaunchDialog(entry: AppEntry) {
        val options = arrayOf(
            "Mở chia đôi màn hình (Split-Screen Android)",
            "Mở dạng cửa sổ nổi (Freeform)",
            "Mở toàn màn hình",
            "Cấp quyền / Bật Shizuku để nhúng trực tiếp"
        )
        AlertDialog.Builder(context)
            .setTitle("Mở ${entry.label}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> launchFallbackSplitScreen(entry)
                    1 -> launchFallbackFreeform(entry)
                    2 -> launchFallbackFullscreen(entry)
                    3 -> onShizukuAction()
                }
            }
            .show()
    }

    private fun buildLaunchIntent(entry: AppEntry): Intent {
        return context.packageManager.getLaunchIntentForPackage(entry.packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(entry.packageName, entry.activityName)
            }
    }

    private fun launchFallbackSplitScreen(entry: AppEntry) {
        val intent = buildLaunchIntent(entry)
        val acc = SplitScreenAccessibilityService.instance
        if (acc != null && acc.openInNativeSplitScreen(intent)) return

        AlertDialog.Builder(context)
            .setTitle("Bật hỗ trợ Split-Screen?")
            .setMessage(
                "Để tự động chia đôi màn hình mà không cần Shizuku, hãy bật dịch vụ trợ năng \"DualSplit – Chia đôi màn hình\" trong Cài đặt → Hỗ trợ tiếp cận (Trợ năng)."
            )
            .setPositiveButton("Mở Cài đặt") { _, _ ->
                try {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Throwable) {
                }
            }
            .setNeutralButton("Mở toàn màn hình") { _, _ ->
                launchFallbackFullscreen(entry)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun launchFallbackFreeform(entry: AppEntry) {
        val intent = buildLaunchIntent(entry).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        try {
            val dm = context.resources.displayMetrics
            val splitX = (dm.widthPixels * getSplitRatio()).toInt()
            val bounds = if (paneKey == "left") {
                Rect(0, 0, splitX, dm.heightPixels)
            } else {
                Rect(splitX, 0, dm.widthPixels, dm.heightPixels)
            }
            val opts = ActivityOptions.makeBasic()
            opts.launchBounds = bounds
            try {
                val method = ActivityOptions::class.java.getMethod(
                    "setLaunchWindowingMode",
                    Int::class.javaPrimitiveType
                )
                method.invoke(opts, 5) // WINDOWING_MODE_FREEFORM
            } catch (_: Throwable) {
            }
            context.startActivity(intent, opts.toBundle())
        } catch (_: Throwable) {
            launchFallbackFullscreen(entry)
        }
    }

    private fun launchFallbackFullscreen(entry: AppEntry) {
        try {
            val intent = buildLaunchIntent(entry).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(context, "Không mở được ${entry.label}: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
