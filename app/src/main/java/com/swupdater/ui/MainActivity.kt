package com.swupdater.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.snackbar.Snackbar
import com.swupdater.R
import com.swupdater.databinding.ActivityMainBinding
import com.swupdater.model.*
import com.swupdater.capture.CaptureRepository
import com.swupdater.capture.CaptureService
import com.swupdater.capture.CertificateManager
import com.swupdater.network.DownloadManager
import com.swupdater.util.AppLog
import com.swupdater.util.FileUtil
import com.swupdater.util.RootInstallHelper
import com.swupdater.util.ThemeManager
import com.swupdater.util.WallpaperManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val PREF_PENDING_CAPTURE_SUCCESS = "pending_capture_success"
    }

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private var captureGuideJob: kotlinx.coroutines.Job? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.all { it.value }
        if (!allGranted) {
            showPermissionDeniedDialog()
        }
        // 版本检查只依赖网络，不应被存储/通知权限的授予结果绑死
        checkUpdateIfEnabled()
    }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (packageManager.canRequestPackageInstalls()) {
                viewModel.installApk()
            } else {
                Toast.makeText(this, R.string.dialog_install_permission_message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 权限请求返回后，直接尝试下载
        lifecycleScope.launch {
            performDownloadWallpaper()
        }
    }

    // 悬浮窗权限设置页返回监听
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (android.provider.Settings.canDrawOverlays(this)) {
            SnackbarHelper.success(binding.root, "悬浮窗权限已授予").show()
        } else {
            SnackbarHelper.warning(binding.root, "未授予悬浮窗权限，抓取时将无法显示状态悬浮窗").show()
        }
    }

    private val captureStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CaptureService.ACTION_CAPTURE_STATE) return
            updateCaptureUI()
            val error = intent.getStringExtra(CaptureService.EXTRA_ERROR)
            if (!error.isNullOrBlank()) {
                // 服务启动失败时立刻中止引导流程，避免误拉起游戏
                captureGuideJob?.cancel()
                captureGuideJob = null
                binding.root.post {
                    SnackbarHelper.error(binding.root, "❌ $error", Snackbar.LENGTH_LONG).show()
                }
                updateCaptureUI()
                return
            }
            if (intent.getBooleanExtra(CaptureService.EXTRA_READY, false)) {
                // 服务真正就绪后才拉起游戏，避免固定延时的竞态
                captureGuideJob?.cancel()
                captureGuideJob = lifecycleScope.launch {
                    binding.tvCaptureStatus.text = getString(R.string.capture_step3)
                    SnackbarHelper.info(binding.root, "📋 步骤3：设置iptables流量重定向").show()
                    delay(500)
                    binding.tvCaptureStatus.text = getString(R.string.capture_step4)
                    SnackbarHelper.info(binding.root, "📋 步骤4：启动魔灵召唤").show()
                    delay(300)
                    if (CaptureService.isRunning) launchGame()
                    delay(1500)
                    binding.tvCaptureStatus.text = getString(R.string.capture_in_progress_hint)
                    SnackbarHelper.success(binding.root, "✅ 抓取服务已就绪，请在游戏中操作").show()
                }
                return
            }
            val success = intent.getBooleanExtra(CaptureService.EXTRA_SUCCESS, false)
            if (success) {
                val path = intent.getStringExtra(CaptureService.EXTRA_SAVED_PATH)
                if (!path.isNullOrBlank()) {
                    // 抓取完成时游戏通常在前台，先持久化成功提示与分享路径，待用户切回 APP 时再展示
                    PreferenceManager.getDefaultSharedPreferences(context ?: this@MainActivity)
                        .edit().putString(PREF_PENDING_CAPTURE_SUCCESS, path).apply()
                    showPendingCaptureSuccess()
                }
            }
        }
    }

    private fun showPendingCaptureSuccess() {
        if (!::binding.isInitialized) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val path = prefs.getString(PREF_PENDING_CAPTURE_SUCCESS, null) ?: return
        prefs.edit().remove(PREF_PENDING_CAPTURE_SUCCESS).apply()
        val name = path.substringAfterLast('/')
        refreshExportHistory()
        android.util.Log.i(TAG, "抓取成功提示已展示: $name")
        binding.root.post {
            SnackbarHelper.success(binding.root, "抓取成功，已保存：$name", Snackbar.LENGTH_LONG)
                .setAction(R.string.export_share) {
                    if (!CaptureRepository.shareCaptureFile(this@MainActivity, path)) {
                        Toast.makeText(this@MainActivity, R.string.export_share_failed, Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            if (ThemeManager.applyTheme(this)) {
                recreate()
                return
            }
        } catch (e: Exception) {
            setTheme(R.style.Theme_SWUpdater)
        }
        super.onCreate(savedInstanceState)
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                captureStateReceiver,
                android.content.IntentFilter(CaptureService.ACTION_CAPTURE_STATE),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            AppLog.e(TAG, "注册抓取状态广播失败", e)
        }
        
        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (e: Exception) {
            AppLog.e(TAG, "初始化布局失败: ${e.javaClass.simpleName}: ${e.message}", e)
            android.util.Log.e(TAG, "布局初始化失败", e)
            try {
                val textView = android.widget.TextView(this)
                textView.text = getString(R.string.app_start_failed, e.javaClass.simpleName, e.message)
                textView.gravity = android.view.Gravity.CENTER
                setContentView(textView)
            } catch (_: Exception) {}
            return
        }

        try { setupTabs() } catch (e: Exception) { AppLog.e(TAG, "setupTabs失败", e) }
        try { setupToolbar() } catch (e: Exception) { AppLog.e(TAG, "setupToolbar失败", e) }
        try { setupSwipeRefresh() } catch (e: Exception) { AppLog.e(TAG, "setupSwipeRefresh失败", e) }
        try { setupButtons() } catch (e: Exception) { AppLog.e(TAG, "setupButtons失败", e) }
        try { setupWallpaper() } catch (e: Exception) { AppLog.e(TAG, "setupWallpaper失败", e) }
        try { setupCapture() } catch (e: Exception) { AppLog.e(TAG, "setupCapture失败", e) }
        try { setupFooterButtons() } catch (e: Exception) { AppLog.e(TAG, "setupFooterButtons失败", e) }
        try { observeViewModel() } catch (e: Exception) { AppLog.e(TAG, "observeViewModel失败", e) }

        // 延迟执行可能导致崩溃的操作
        binding.root.postDelayed({
            try { checkAndRequestPermissions() } catch (e: Exception) { AppLog.e(TAG, "checkAndRequestPermissions失败", e) }
            try { loadWallpaperOnStart() } catch (e: Exception) { AppLog.e(TAG, "loadWallpaperOnStart失败", e) }
        }, 300)
    }

    // ========== 分段导航 ==========

    private fun setupTabs() {
        binding.tabGroup.check(R.id.tab_update)
        showPage(R.id.tab_update)
        binding.tabGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) showPage(checkedId)
        }
    }

    private fun showPage(tabId: Int) {
        AppLog.i(TAG, "切换分区: $tabId")
        binding.pageUpdate.visibility = if (tabId == R.id.tab_update) View.VISIBLE else View.GONE
        binding.pageWallpaper.visibility = if (tabId == R.id.tab_wallpaper) View.VISIBLE else View.GONE
        binding.pageCapture.visibility = if (tabId == R.id.tab_capture) View.VISIBLE else View.GONE
        binding.mainScroll.scrollTo(0, 0)
        AppLog.i(TAG, "页面可见性: update=${binding.pageUpdate.visibility} wallpaper=${binding.pageWallpaper.visibility} capture=${binding.pageCapture.visibility}")
    }

    // ========== 壁纸功能 ==========

    private fun setupCapture() {
        updateCaptureUI()
        refreshExportHistory()

        binding.btnStartCapture.setOnClickListener {
            // 先做环境检测，有问题就不启动
            val checkResult = checkCaptureEnvironment()
            if (!checkResult.canStart) {
                SnackbarHelper.error(binding.root, checkResult.message).show()
                return@setOnClickListener
            }

            // 有警告但可以继续
            if (checkResult.hasWarning) {
                SnackbarHelper.warning(binding.root, checkResult.message).show()
            }

            // 开始抓取，显示步骤引导
            startCaptureWithGuide()
        }

        binding.btnStopCapture.setOnClickListener {
            CaptureService.stop(this)
            updateCaptureUI()
            // 停止后服务会异步落盘，稍等再刷新「最近抓取」统计
            lifecycleScope.launch {
                delay(1500)
                updateCaptureUI()
                refreshExportHistory()
            }
        }
    }

    /**
     * 抓取前环境检测
     * 检测Root权限、CA证书、系统代理、VPN等可能影响抓取的因素
     */
    private fun checkCaptureEnvironment(): CaptureCheckResult {
        // 0. Android 版本检测（Android 14+ 系统 CA 位于 APEX，无法可靠注入）
        if (!CertificateManager.supportsSystemCaInstall()) {
            return CaptureCheckResult(
                canStart = false,
                hasWarning = false,
                message = getString(R.string.capture_unsupported_android, Build.VERSION.SDK_INT)
            )
        }

        // 1. Root权限检测
        if (!RootInstallHelper.isDeviceRooted()) {
            return CaptureCheckResult(
                canStart = false,
                hasWarning = false,
                message = "❌ 设备未Root，无法使用抓取功能"
            )
        }

        // 2. 系统代理检测（使用系统属性，兼容所有版本）
        val proxyHost = System.getProperty("http.proxyHost") ?: ""
        val proxyPort = System.getProperty("http.proxyPort")?.toIntOrNull() ?: 0
        if (proxyHost.isNotEmpty() && proxyPort > 0) {
            return CaptureCheckResult(
                canStart = false,
                hasWarning = false,
                message = "❌ 检测到系统代理($proxyHost:$proxyPort)，请先关闭系统代理再抓取"
            )
        }

        // 3. VPN检测
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val activeNetwork = connectivityManager?.activeNetwork
        val networkCapabilities = connectivityManager?.getNetworkCapabilities(activeNetwork)
        if (networkCapabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) {
            return CaptureCheckResult(
                canStart = false,
                hasWarning = false,
                message = "❌ 检测到VPN连接中，请先关闭VPN再抓取，否则流量无法被拦截"
            )
        }

        // 4. CA证书状态检测（警告级别，不阻止启动）
        val certInstalled = com.swupdater.capture.CertificateManager.isCaInstalledInSystem()
        val certWarning = if (!certInstalled) {
            "⚠️ CA证书未安装，将在启动时自动安装"
        } else null

        // 5. 游戏是否已安装
        val gameInstalled = try {
            packageManager.getLaunchIntentForPackage(com.swupdater.util.AppInfoUtil.PACKAGE_NAME_CN) != null
        } catch (e: Exception) {
            false
        }
        if (!gameInstalled) {
            return CaptureCheckResult(
                canStart = false,
                hasWarning = false,
                message = "❌ 未检测到魔灵召唤，请先安装游戏"
            )
        }

        // 6. 悬浮窗权限检测（警告级别，不影响抓取，引导用户授权）
        var overlayWarning: String? = null
        if (!android.provider.Settings.canDrawOverlays(this)) {
            // 弹窗引导用户去设置页面授权
            showOverlayPermissionDialog()
            overlayWarning = "⚠️ 未授予悬浮窗权限，无法在游戏上显示抓取状态"
        }

        val allWarnings = listOfNotNull(certWarning, overlayWarning)

        return CaptureCheckResult(
            canStart = true,
            hasWarning = allWarnings.isNotEmpty(),
            message = if (allWarnings.isNotEmpty()) allWarnings.joinToString("\n") else "环境检测通过"
        )
    }

    /**
     * 带步骤引导的抓取启动
     */
    private fun startCaptureWithGuide() {
        binding.btnStartCapture.visibility = View.GONE
        binding.btnStopCapture.visibility = View.VISIBLE

        captureGuideJob?.cancel()
        captureGuideJob = lifecycleScope.launch {
            // 步骤1：初始化证书
            binding.tvCaptureStatus.text = getString(R.string.capture_step1)
            SnackbarHelper.info(binding.root, "📋 步骤1：初始化CA证书").show()
            delay(500)

            // 步骤2：安装证书
            binding.tvCaptureStatus.text = getString(R.string.capture_step2)
            SnackbarHelper.info(binding.root, "📋 步骤2：安装CA证书到系统").show()

            // 启动抓取服务；后续由服务的 ready/error 广播驱动步骤 3/4 或失败提示
            CaptureService.start(this@MainActivity)

            // 兜底超时：15 秒内既未就绪也未报错，提示启动失败
            delay(15_000)
            if (CaptureService.isRunning && binding.tvCaptureStatus.text != getString(R.string.capture_in_progress_hint)) {
                binding.tvCaptureStatus.text = getString(R.string.capture_service_start_failed)
                SnackbarHelper.error(binding.root, "抓取服务启动失败，请查看日志").show()
                CaptureService.stop(this@MainActivity)
                updateCaptureUI()
            }
        }
    }

    data class CaptureCheckResult(
        val canStart: Boolean,
        val hasWarning: Boolean,
        val message: String
    )

    /**
     * 引导用户授予悬浮窗权限
     * Android 6.0+ 需要用户手动在系统设置中授权
     * Android 8.0+ 严格限制 TYPE_APPLICATION_OVERLAY 必须有此权限
     */
    private fun showOverlayPermissionDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_overlay_permission_title)
            .setMessage(R.string.dialog_overlay_permission_message)
            .setPositiveButton(R.string.dialog_btn_go_settings) { _, _ ->
                val intent = Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            }
            .setNegativeButton(R.string.dialog_btn_later_again, null)
            .show()
    }

    private fun setPrimaryAction(button: MaterialButton, primary: Boolean) {
        val fillAttr = if (primary) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorSecondaryContainer
        val textAttr = if (primary) com.google.android.material.R.attr.colorOnPrimary else com.google.android.material.R.attr.colorOnSecondaryContainer
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(
            MaterialColors.getColor(button, fillAttr)
        )
        button.setTextColor(MaterialColors.getColor(button, textAttr))
    }

    private fun updateCaptureUI() {
        if (!::binding.isInitialized) return
        val running = CaptureService.isRunning
        binding.btnStartCapture.visibility = if (running) View.GONE else View.VISIBLE
        binding.btnStopCapture.visibility = if (running) View.VISIBLE else View.GONE
        setPrimaryAction(binding.btnStartCapture, false)
        setPrimaryAction(binding.btnStopCapture, true)

        val caSupported = CertificateManager.supportsSystemCaInstall()
        val isRooted = if (caSupported) RootInstallHelper.isDeviceRooted() else false
        binding.btnStartCapture.isEnabled = isRooted
        binding.btnStartCapture.alpha = if (isRooted) 1.0f else 0.45f

        if (running) {
            binding.tvCaptureStatus.text = getString(R.string.capture_running_hint)
        } else {
            binding.tvCaptureStatus.text = when {
                !caSupported -> getString(R.string.capture_unsupported_android, Build.VERSION.SDK_INT)
                !isRooted -> getString(R.string.capture_no_root)
                else -> getString(R.string.capture_ready_hint)
            }
        }

        val latest = CaptureRepository.getLatestCapture(this)
        if (latest != null) {
            val date = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(latest.timestamp))
            binding.tvCaptureLastResult.text = getString(
                R.string.capture_last_result, date, latest.unitCount, latest.runeCount, latest.artifactCount
            )
            binding.tvCaptureLastResult.visibility = View.VISIBLE
        }
    }

    /** 刷新 sw-exporter 导出文件历史列表，每项均可一键分享 */
    private fun refreshExportHistory() {
        if (!::binding.isInitialized) return
        val files = CaptureRepository.getExportFiles(this)
        val container = binding.llExportList
        container.removeAllViews()
        binding.tvExportEmpty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE

        val dateFormat = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        for (record in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 10, 0, 10)
                isClickable = true
                val out = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                if (out.resourceId != 0) setBackgroundResource(out.resourceId)
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameView = TextView(this).apply {
                text = record.fileName
                setTextAppearance(this@MainActivity, R.style.TextAppearance_SWUpdater_LabelLarge)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val metaView = TextView(this).apply {
                text = "${dateFormat.format(java.util.Date(record.timestamp))} · ${record.sizeBytes / 1024} KB"
                setTextAppearance(this@MainActivity, R.style.TextAppearance_SWUpdater_LabelSmall)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            }
            info.addView(nameView)
            info.addView(metaView)
            val shareBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                text = getString(R.string.export_share)
                insetTop = 0
                insetBottom = 0
                minimumHeight = (36 * resources.displayMetrics.density).toInt()
            }
            row.addView(info)
            row.addView(shareBtn)
            val share: () -> Unit = {
                if (!CaptureRepository.shareCaptureFile(this, record.filePath)) {
                    Toast.makeText(this, R.string.export_share_failed, Toast.LENGTH_SHORT).show()
                }
            }
            shareBtn.setOnClickListener { share() }
            row.setOnClickListener { share() }
            container.addView(row)
        }
    }

    /**
     * 启动魔灵召唤游戏
     * 优先使用包管理器启动，失败则尝试am命令
     */
    private fun launchGame() {
        try {
            val packageName = com.swupdater.util.AppInfoUtil.PACKAGE_NAME_CN
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                SnackbarHelper.info(binding.root, "游戏已启动，抓取服务正在后台运行").show()
                AppLog.i("MainActivity", "游戏已启动: $packageName")
            } else {
                // 尝试通过am命令启动
                try {
                    val process = Runtime.getRuntime().exec(
                        arrayOf("su", "-c", "am start -n $packageName/com.com2us.smon.normal.freefull.google.kr.android.common.ActivityMain")
                    )
                    process.waitFor()
                    process.destroy()
                    SnackbarHelper.info(binding.root, "游戏已通过Root启动").show()
                    AppLog.i("MainActivity", "游戏已通过Root启动: $packageName")
                } catch (e: Exception) {
                    SnackbarHelper.warning(binding.root, "无法启动游戏，请手动打开").show()
                    AppLog.e("MainActivity", "Root启动游戏失败: ${e.message}")
                }
            }
        } catch (e: Exception) {
            AppLog.e("MainActivity", "启动游戏失败: ${e.message}")
            SnackbarHelper.warning(binding.root, "启动游戏失败，请手动打开游戏").show()
        }
    }

    private fun setupWallpaper() {
        binding.btnRandomWallpaper.setOnClickListener {
            applyRandomWallpaper()
        }
        binding.btnDownloadWallpaper.setOnClickListener {
            downloadCurrentWallpaper()
        }
        binding.btnApplyWallpaper.setOnClickListener {
            applyWallpaperToSystem()
        }
        binding.btnOpenFolder.setOnClickListener {
            openWallpaperFolder()
        }
    }

    private fun loadWallpaperOnStart() {
        lifecycleScope.launch {
            if (WallpaperManager.isAutoChangeEnabled(this@MainActivity)) {
                applyRandomWallpaper()
            } else {
                restoreWallpaper()
            }
        }
    }

    private fun applyRandomWallpaper() {
        binding.btnRandomWallpaper.isEnabled = false
        SnackbarHelper.info(binding.root, getString(R.string.wallpaper_changing)).show()

        lifecycleScope.launch {
            try {
                WallpaperManager.ensureDefaultWallpaper(this@MainActivity)
                val wallpaperFile = WallpaperManager.randomWallpaper(this@MainActivity)
                if (wallpaperFile != null) {
                    val bitmap = withContext(Dispatchers.IO) {
                        loadWallpaperThumbnail(wallpaperFile)
                    }
                    if (bitmap != null) {
                        showWallpaperBitmap(bitmap)
                        SnackbarHelper.success(binding.root, getString(R.string.wallpaper_changed)).show()
                    } else {
                        SnackbarHelper.error(binding.root, getString(R.string.wallpaper_change_failed)).show()
                    }
                } else {
                    SnackbarHelper.error(binding.root, getString(R.string.wallpaper_change_failed)).show()
                }
            } catch (e: Exception) {
                AppLog.e("MainActivity", "更换壁纸失败: ${e.message}")
                SnackbarHelper.error(binding.root, getString(R.string.wallpaper_change_failed)).show()
            } finally {
                binding.btnRandomWallpaper.isEnabled = true
            }
        }
    }

    private fun restoreWallpaper() {
        lifecycleScope.launch {
            var wallpaperFile = WallpaperManager.getCurrentWallpaperFile(this@MainActivity)
            if (wallpaperFile == null) {
                wallpaperFile = WallpaperManager.ensureDefaultWallpaper(this@MainActivity)
            }
            if (wallpaperFile != null) {
                val bitmap = withContext(Dispatchers.IO) {
                    loadWallpaperThumbnail(wallpaperFile)
                }
                if (bitmap != null) {
                    showWallpaperBitmap(bitmap)
                }
            }
        }
    }

    /**
     * 显示壁纸缩略图到卡片内
     */
    private var currentWallpaperBitmap: Bitmap? = null

    /**
     * 按缩略图尺寸采样解码，避免把整张 4K 壁纸直接解码进内存导致 OOM。
     * 应在 Dispatchers.IO 中调用。
     */
    private fun loadWallpaperThumbnail(file: java.io.File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val maxDimension = 1080
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (longest / sampleSize > maxDimension) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return try {
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (e: OutOfMemoryError) {
            AppLog.w(TAG, "壁纸缩略图解码内存不足，提高采样率重试")
            options.inSampleSize = sampleSize * 2
            BitmapFactory.decodeFile(file.absolutePath, options)
        }
    }

    private fun showWallpaperBitmap(bitmap: Bitmap) {
        binding.ivWallpaper.setImageBitmap(null)
        currentWallpaperBitmap?.recycle()
        currentWallpaperBitmap = bitmap
        binding.ivWallpaper.setImageBitmap(bitmap)
        binding.ivWallpaper.visibility = View.VISIBLE
        binding.tvNoWallpaper.visibility = View.GONE
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(captureStateReceiver)
        } catch (_: Exception) {}
        binding.ivWallpaper.setImageBitmap(null)
        currentWallpaperBitmap?.recycle()
        currentWallpaperBitmap = null
    }

    private fun applyWallpaperToSystem() {
        if (binding.ivWallpaper.visibility != View.VISIBLE) {
            SnackbarHelper.warning(binding.root, getString(R.string.wallpaper_apply_no_wallpaper)).show()
            return
        }

        lifecycleScope.launch {
            try {
                val wallpaperFile = WallpaperManager.getCurrentWallpaperFile(this@MainActivity)
                if (wallpaperFile == null || !wallpaperFile.exists()) {
                    SnackbarHelper.warning(binding.root, getString(R.string.wallpaper_apply_no_wallpaper)).show()
                    return@launch
                }

                val result = withContext(Dispatchers.IO) {
                    val bitmap = BitmapFactory.decodeFile(wallpaperFile.absolutePath)
                    if (bitmap == null) return@withContext false
                    val wm = android.app.WallpaperManager.getInstance(this@MainActivity)
                    wm.setBitmap(bitmap)
                    bitmap.recycle()
                    true
                }

                if (result) {
                    SnackbarHelper.success(binding.root, getString(R.string.wallpaper_apply_success)).show()
                    AppLog.i("MainActivity", "壁纸已应用到手机系统壁纸")
                } else {
                    SnackbarHelper.error(binding.root, getString(R.string.wallpaper_apply_failed)).show()
                }
            } catch (e: Exception) {
                SnackbarHelper.error(binding.root, "${getString(R.string.wallpaper_apply_failed)}: ${e.message}").show()
                AppLog.e("MainActivity", "应用壁纸失败: ${e.message}")
            }
        }
    }

    private fun downloadCurrentWallpaper() {
        // 检查是否有存储权限
        if (!WallpaperManager.hasStoragePermission(this)) {
            // 提示需要权限，然后去请求
            MaterialAlertDialogBuilder(this)
                .setTitle("需要存储权限")
                .setMessage("保存壁纸到公共目录需要存储权限，请授权")
                .setPositiveButton("去授权") { _, _ ->
                    val intent = WallpaperManager.getStoragePermissionIntent(this)
                    if (intent != null) {
                        storagePermissionLauncher.launch(intent)
                    } else {
                        // 如果无法获取权限Intent，直接尝试下载（保存到私有目录）
                        lifecycleScope.launch {
                            performDownloadWallpaper()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } else {
            lifecycleScope.launch {
                performDownloadWallpaper()
            }
        }
    }

    private suspend fun performDownloadWallpaper() {
        try {
            val result = WallpaperManager.downloadCurrentWallpaper(this@MainActivity)
            if (result.success) {
                AppLog.i("MainActivity", "壁纸已保存: ${result.filePath}")
                SnackbarHelper.success(binding.root, "壁纸已保存: ${result.fileName}", Snackbar.LENGTH_LONG)
                    .setAction("查看") { openWallpaperFolder() }
                    .show()
            } else {
                SnackbarHelper.error(binding.root, "壁纸保存失败: ${result.error}").show()
            }
        } catch (e: Exception) {
            SnackbarHelper.error(binding.root, "壁纸保存失败: ${e.message}").show()
            AppLog.e("MainActivity", "壁纸保存失败: ${e.message}")
        }
    }

    private fun openWallpaperFolder() {
        try {
            val dir = WallpaperManager.getWallpaperDownloadDir(this@MainActivity)
            if (!dir.exists()) dir.mkdirs()
            AppLog.i("MainActivity", "打开壁纸目录: ${dir.absolutePath}")

            var opened = false

            // 方式1: 使用 Storage Access Framework 打开下载目录
            if (!opened) {
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(
                            android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload"),
                            "vnd.android.document/directory"
                        )
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(intent)
                        opened = true
                        AppLog.i("MainActivity", "通过 SAF 打开下载目录成功")
                    } catch (e: Exception) {
                        AppLog.d("MainActivity", "SAF 方式失败: ${e.message}")
                    }
                } catch (e: Exception) {
                    AppLog.d("MainActivity", "SAF 方式失败: ${e.message}")
                }
            }

            // 方式2: 尝试各品牌文件管理器，并传入目录路径
            if (!opened) {
                val dirPath = dir.absolutePath
                val fileManagers = listOf(
                    Triple(
                        "com.google.android.apps.nbu.files",
                        "com.google.android.apps.nbu.files.home.HomeActivity",
                        dirPath
                    ),
                    Triple(
                        "com.sec.android.app.myfiles",
                        "com.sec.android.app.myfiles.common.MainActivity",
                        dirPath
                    ),
                    Triple(
                        "com.huawei.hidisk",
                        "com.huawei.hidisk.HomeActivity",
                        dirPath
                    ),
                    Triple(
                        "com.xiaomi.fileexplorer",
                        "com.xiaomi.fileexplorer.FileExplorerActivity",
                        dirPath
                    ),
                    Triple(
                        "com.oppo.filemanager",
                        "com.coloros.filemanager.main.MainActivity",
                        dirPath
                    ),
                    Triple(
                        "com.vivo.filemanager",
                        "com.vivo.filemanager.activity.MainActivity",
                        dirPath
                    )
                )
                for ((pkg, activity, path) in fileManagers) {
                    try {
                        val intent = Intent().apply {
                            component = ComponentName(pkg, activity)
                            putExtra("dir_path", path)
                            putExtra("folder_path", path)
                            putExtra("current_dir", path)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                        opened = true
                        AppLog.i("MainActivity", "通过文件管理器打开: $pkg")
                        break
                    } catch (_: Exception) { continue }
                }
            }

            // 所有方式都失败，显示路径并支持复制（Android 11+ 无法直接打开应用私有目录）
            if (!opened) {
                AppLog.w("MainActivity", "无法打开目录，显示路径: ${dir.absolutePath}")
                SnackbarHelper.info(binding.root, "壁纸目录: ${dir.absolutePath}", Snackbar.LENGTH_LONG)
                    .setAction("复制路径") {
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("壁纸目录", dir.absolutePath))
                        Toast.makeText(this@MainActivity, "路径已复制", Toast.LENGTH_SHORT).show()
                    }.show()
            }
        } catch (e: Exception) {
            AppLog.e("MainActivity", "打开目录失败: ${e.message}")
            SnackbarHelper.error(binding.root, "无法打开目录: ${e.message}").show()
        }
    }

    // ========== 底部功能 ==========

    private fun setupFooterButtons() {
        binding.btnToolbox.setOnClickListener {
            openUrl("https://www.ggrmm.top/%E6%B8%B8%E6%88%8F/%E9%AD%94%E7%81%B5%E5%8F%AC%E5%94%A4/")
        }
        binding.btnFeedback.setOnClickListener {
            openUrl("https://message.bilibili.com/")
        }
        binding.tvDesignBy.setOnClickListener {
            openUrl("https://b23.tv/pZjkolF")
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show()
            AppLog.e("MainActivity", "无法打开链接: $url, ${e.message}")
        }
    }

    // ========== 原有功能 ==========

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setColorSchemeColors(
            com.google.android.material.color.MaterialColors.getColor(
                binding.swipeRefresh,
                androidx.appcompat.R.attr.colorPrimary
            )
        )
        binding.swipeRefresh.setOnRefreshListener {
            viewModel.refreshInstalledInfo()
            viewModel.checkUpdate()
        }
    }

    private fun setupButtons() {
        binding.btnCheckUpdate.setOnClickListener {
            viewModel.checkUpdate()
        }
        binding.btnDownload.setOnClickListener { showDownloadChannelDialog() }
        binding.btnOpenStore.setOnClickListener { viewModel.startDownload() }
        binding.btnStopDownload.setOnClickListener { viewModel.cancelDownload() }
        binding.btnInstall.setOnClickListener { attemptInstall() }
        binding.btnOpenGame.setOnClickListener {
            if (!viewModel.launchGame()) Toast.makeText(this, "无法启动游戏", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 显示下载渠道选择对话框
     */
    private fun showDownloadChannelDialog() {
        if (viewModel.latestVersion.value == null) return
        val channels = viewModel.getDownloadChannels()
        if (channels.isEmpty()) {
            Toast.makeText(this, "没有可用的下载渠道", Toast.LENGTH_SHORT).show()
            return
        }

        val channelNames = channels.map { it.name }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("选择下载渠道")
            .setItems(channelNames) { _, which ->
                val selectedChannel = channels[which]
                viewModel.downloadViaChannel(selectedChannel)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            viewModel.installedInfo.collect { info ->
                info?.let {
                    binding.tvCurrentVersion.text = if (it.isInstalled) it.versionName else getString(R.string.version_not_installed)
                    binding.btnOpenGame.visibility = if (it.isInstalled) View.VISIBLE else View.GONE
                }
            }
        }

        lifecycleScope.launch {
            viewModel.checkResult.collect { result ->
                binding.swipeRefresh.isRefreshing = false
                when (result) {
                    is UpdateCheckResult.Checking -> {
                        binding.tvStatus.text = getString(R.string.status_checking)
                        binding.viewStatusDot.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.status_info)
                        binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_info))
                        binding.btnDownload.visibility = View.GONE
                        binding.btnOpenStore.visibility = View.GONE
                        setPrimaryAction(binding.btnCheckUpdate, true)
                    }
                    is UpdateCheckResult.UpToDate -> {
                        binding.tvLatestVersion.text = result.currentVersion
                        binding.tvStatus.text = getString(R.string.status_up_to_date)
                        binding.viewStatusDot.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.status_success)
                        binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_success))
                        binding.btnDownload.visibility = View.GONE
                        binding.btnOpenStore.visibility = View.GONE
                        setPrimaryAction(binding.btnCheckUpdate, true)
                    }
                    is UpdateCheckResult.UpdateAvailable -> {
                        binding.tvLatestVersion.text = result.latestVersion.versionName
                        binding.tvStatus.text = getString(R.string.status_update_available)
                        binding.viewStatusDot.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.status_warning)
                        binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_warning))
                        binding.btnDownload.visibility = View.VISIBLE
                        binding.btnDownload.text = getString(R.string.btn_download_update)
                        setPrimaryAction(binding.btnCheckUpdate, false)
                        setPrimaryAction(binding.btnDownload, true)
                        binding.btnOpenStore.visibility = View.GONE
                        if (result.latestVersion.changelog.isNotEmpty()) {
                            binding.cardChangelog.visibility = View.VISIBLE
                            binding.tvChangelog.text = result.latestVersion.changelog
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        binding.tvStatus.text = getString(R.string.status_error_detail, getString(R.string.status_error), result.message)
                        binding.viewStatusDot.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.status_error)
                        binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_error))
                        binding.btnDownload.visibility = View.GONE
                        binding.btnOpenStore.visibility = View.GONE
                        setPrimaryAction(binding.btnCheckUpdate, true)
                    }
                }
            }
        }

        lifecycleScope.launch {
            viewModel.downloadProgress.collect { progress ->
                when (progress.state) {
                    DownloadState.IDLE -> {
                        binding.cardDownload.visibility = View.GONE
                        binding.btnStopDownload.visibility = View.GONE
                        binding.btnInstall.visibility = View.GONE
                    }
                    DownloadState.DOWNLOADING -> {
                        binding.cardDownload.visibility = View.VISIBLE
                        binding.btnStopDownload.visibility = View.VISIBLE
                        binding.btnDownload.visibility = View.GONE
                        binding.btnInstall.visibility = View.GONE
                        binding.tvDownloadTitle.text = getString(R.string.download_progress)
                        binding.progressDownload.progress = progress.progressPercent
                        binding.tvDownloadSize.text = String.format("%s / %s",
                            FileUtil.formatFileSize(progress.downloadedBytes),
                            FileUtil.formatFileSize(progress.totalBytes))
                        binding.tvDownloadSpeed.text = FileUtil.formatSpeed(progress.speed)
                        binding.tvVerifyStatus.visibility = View.GONE
                    }
                    DownloadState.DOWNLOADED -> {
                        binding.tvDownloadTitle.text = getString(R.string.status_downloaded)
                        binding.btnStopDownload.visibility = View.GONE
                        binding.progressDownload.progress = 100
                    }
                    DownloadState.VERIFYING -> {
                        binding.tvVerifyStatus.visibility = View.VISIBLE
                        binding.tvVerifyStatus.text = getString(R.string.verifying_integrity)
                        binding.tvVerifyStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_info))
                    }
                    DownloadState.VERIFIED -> {
                        AppLog.i("MainActivity", "下载校验通过")
                        binding.tvVerifyStatus.visibility = View.VISIBLE
                        binding.tvVerifyStatus.text = getString(R.string.integrity_pass)
                        binding.tvVerifyStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_success))
                        binding.btnInstall.visibility = View.VISIBLE

                        // 与 DownloadService 竞争一次自动安装权，避免重复静默安装
                        if (DownloadManager.claimAutoInstall()) {
                            val rootAutoInstallEnabled = PreferenceManager.getDefaultSharedPreferences(this@MainActivity)
                                .getBoolean("pref_root_auto_install", false)
                            val isRooted = com.swupdater.util.RootInstallHelper.isDeviceRooted()

                            if (rootAutoInstallEnabled && isRooted) {
                                AppLog.i("MainActivity", "Root自动安装已启用，开始静默安装...")
                                Toast.makeText(this@MainActivity, "已启用Root自动安装，正在后台安装…", Toast.LENGTH_SHORT).show()
                                binding.cardDownload.visibility = View.GONE
                                viewModel.installApk()
                            } else {
                                AppLog.i("MainActivity", "Root自动安装未启用，显示安装对话框")
                                showInstallDialog()
                            }
                        }
                    }
                    DownloadState.VERIFY_FAILED -> {
                        AppLog.e("MainActivity", "下载校验失败")
                        binding.tvVerifyStatus.visibility = View.VISIBLE
                        binding.tvVerifyStatus.text = getString(R.string.integrity_fail)
                        binding.tvVerifyStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_error))
                    }
                    DownloadState.INSTALLING -> {
                        AppLog.i("MainActivity", "正在安装中...")
                        binding.tvStatus.text = getString(R.string.status_installing)
                    }
                    DownloadState.FAILED -> {
                        AppLog.e("MainActivity", "下载失败")
                        binding.tvStatus.text = getString(R.string.status_error)
                        binding.viewStatusDot.backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.status_error)
                        binding.tvStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_error))
                    }
                    else -> {}
                }
            }
        }

        lifecycleScope.launch {
            viewModel.isChecking.collect { isChecking ->
                binding.btnCheckUpdate.isEnabled = !isChecking
            }
        }
    }

    private fun showInstallDialog() {
        val latest = viewModel.latestVersion.value
        val progress = viewModel.downloadProgress.value
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_install_title)
            .setMessage(getString(R.string.dialog_install_message,
                latest?.versionName ?: "未知",
                FileUtil.formatFileSize(progress.totalBytes)))
            .setPositiveButton(R.string.dialog_btn_install) { _, _ -> attemptInstall() }
            .setNegativeButton(R.string.dialog_btn_cancel, null)
            .show()
    }

    private fun attemptInstall() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!packageManager.canRequestPackageInstalls()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialog_permission_title)
                    .setMessage(R.string.dialog_install_permission_message)
                    .setPositiveButton(R.string.dialog_btn_go_settings) { _, _ ->
                        installPermissionLauncher.launch(viewModel.requestInstallPermission())
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                return
            }
        }
        if (!viewModel.installApk()) Toast.makeText(this, "安装失败", Toast.LENGTH_SHORT).show()
    }

    private fun checkUpdateIfEnabled() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (prefs.getBoolean("pref_auto_check_on_launch", true)) {
            viewModel.checkUpdate()
        }
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf<String>()
        // WRITE_EXTERNAL_STORAGE 在 Manifest 中 maxSdkVersion=28，仅 API 24-28 需要且可申请
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissions.isNotEmpty()) {
            permissionLauncher.launch(permissions.toTypedArray())
        } else {
            checkUpdateIfEnabled()
        }
    }

    private fun showPermissionDeniedDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_permission_title)
            .setMessage(R.string.dialog_storage_permission_message)
            .setPositiveButton(R.string.dialog_btn_go_settings) { _, _ ->
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshInstalledInfo()
        if (::binding.isInitialized) {
            updateCaptureUI()
            refreshExportHistory()
            showPendingCaptureSuccess()
        }
    }
}
