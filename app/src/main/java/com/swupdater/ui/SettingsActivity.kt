package com.swupdater.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import androidx.preference.DropDownPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.swupdater.BuildConfig
import com.swupdater.R
import com.swupdater.network.VersionCheckService
import com.swupdater.util.AppLog
import com.swupdater.util.AppInfoUtil
import com.swupdater.util.FileUtil
import com.swupdater.util.DynamicColorManager
import com.swupdater.util.ThemeManager
import com.swupdater.util.WallpaperManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : androidx.appcompat.app.AppCompatActivity() {

    companion object {
        const val EXTRA_TEST_SHOW_UPDATE_DIALOG = "sw_test_show_update_dialog"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeManager.applyTheme(this)) {
            recreate()
            return
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val toolbar = findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar_settings)
        toolbar.setNavigationOnClickListener { finish() }

        supportFragmentManager
            .beginTransaction()
            .replace(R.id.settings_container, SettingsFragment())
            .commit()
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val context = preferenceManager.context
            val screen = preferenceManager.createPreferenceScreen(context)

            // === 外观设置（Material 3 Expressive + 动态取色） ===
            val appearanceCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "外观与动态取色"
            }
            screen.addPreference(appearanceCategory)

            // 动态取色总开关
            SwitchPreferenceCompat(context).apply {
                key = "pref_dynamic_color"
                title = "动态取色（Material You）"
                summary = if (DynamicColorManager.isEnabled(requireContext())) {
                    DynamicColorManager.describeSeed(requireContext())
                } else {
                    "已关闭，使用下方静态主题"
                }
                setDefaultValue(true)
                setOnPreferenceChangeListener { _, newValue ->
                    DynamicColorManager.setEnabled(requireContext(), newValue as Boolean)
                    Toast.makeText(
                        requireContext(),
                        if (newValue) "已开启动态取色：${DynamicColorManager.describeSeed(requireContext())}" else "已关闭动态取色",
                        Toast.LENGTH_SHORT
                    ).show()
                    requireActivity().recreate()
                    true
                }
                appearanceCategory.addPreference(this)
            }

            // 立即重新从壁纸取色
            Preference(context).apply {
                key = "pref_recolor_now"
                title = "立即重新取色"
                summary = "重新从当前系统壁纸提取主题色并应用"
                setOnPreferenceClickListener {
                    val seed = DynamicColorManager.refreshSeed(requireContext())
                    Toast.makeText(
                        requireContext(),
                        "取色完成：${DynamicColorManager.describeSeed(requireContext())}",
                        Toast.LENGTH_SHORT
                    ).show()
                    AppLog.i("Settings", "手动重新取色: #${String.format("%06X", seed and 0xFFFFFF)}")
                    requireActivity().recreate()
                    true
                }
                appearanceCategory.addPreference(this)
            }

            // 深浅色模式
            DropDownPreference(context).apply {
                key = "pref_dark_mode"
                title = "深浅色模式"
                entries = arrayOf("跟随系统", "浅色模式", "深色模式")
                entryValues = arrayOf("0", "1", "2")
                setDefaultValue("0")
                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    DynamicColorManager.setDarkMode(requireContext(), (newValue as String).toIntOrNull() ?: 0)
                    requireActivity().recreate()
                    true
                }
                appearanceCategory.addPreference(this)
            }

            // 主题风格（动态取色关闭时生效）
            DropDownPreference(context).apply {
                key = "pref_theme_style"
                title = "静态主题风格"
                entries = ThemeManager.THEME_OPTIONS
                entryValues = ThemeManager.THEME_VALUES
                setDefaultValue(ThemeManager.THEME_DYNAMIC)
                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    val mode = newValue as String
                    ThemeManager.setThemeStyle(requireContext(), mode)
                    AppLog.i("Settings", "主题风格已切换为: ${ThemeManager.getThemeDisplayName(mode)}")
                    requireActivity().recreate()
                    true
                }
                appearanceCategory.addPreference(this)
            }

            // === 壁纸设置 ===
            val wallpaperCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "壁纸"
            }
            screen.addPreference(wallpaperCategory)

            // 启动时自动更换壁纸
            SwitchPreferenceCompat(context).apply {
                key = "pref_auto_change_wallpaper"
                title = getString(R.string.pref_auto_change_wallpaper)
                summary = getString(R.string.pref_auto_change_wallpaper_summary)
                setDefaultValue(true)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    WallpaperManager.setAutoChangeEnabled(requireContext(), enabled)
                    AppLog.i("Settings", "自动更换壁纸已${if (enabled) "开启" else "关闭"}")
                    true
                }
                wallpaperCategory.addPreference(this)
            }

            // 缓存壁纸数量
            DropDownPreference(context).apply {
                key = "pref_wallpaper_cache_count"
                title = getString(R.string.pref_wallpaper_cache_count)
                summary = getString(R.string.pref_wallpaper_cache_count_summary)
                entries = arrayOf("5张", "10张", "15张", "20张")
                entryValues = arrayOf("5", "10", "15", "20")
                setDefaultValue("10")
                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    val count = (newValue as String).toIntOrNull() ?: 10
                    WallpaperManager.setCacheCountPref(requireContext(), count)
                    true
                }
                wallpaperCategory.addPreference(this)
            }

            // 清除壁纸缓存
            Preference(context).apply {
                key = "pref_clear_wallpaper_cache"
                title = getString(R.string.pref_clear_wallpaper_cache)
                summary = getString(R.string.pref_clear_wallpaper_cache_summary)
                setOnPreferenceClickListener {
                    val count = WallpaperManager.clearCache(requireContext())
                    Toast.makeText(
                        requireContext(),
                        "${getString(R.string.wallpaper_cache_cleared)} ($count 张)",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                wallpaperCategory.addPreference(this)
            }

            // 壁纸下载目录
            androidx.preference.EditTextPreference(context).apply {
                key = "pref_custom_download_dir"
                title = getString(R.string.pref_wallpaper_download_dir)
                val currentDir = WallpaperManager.getCustomDownloadDir(requireContext())
                summary = currentDir ?: "默认（公用 Download/SWUpdater/wallpapers）"
                setDefaultValue("")
                setOnPreferenceChangeListener { _, newValue ->
                    val path = newValue.toString().trim()
                    if (path.isEmpty()) {
                        WallpaperManager.setCustomDownloadDir(requireContext(), null)
                        summary = "默认（公用 Download/SWUpdater/wallpapers）"
                    } else {
                        val dir = java.io.File(path)
                        if (dir.exists() && dir.isDirectory) {
                            WallpaperManager.setCustomDownloadDir(requireContext(), path)
                            summary = path
                        } else {
                            Toast.makeText(requireContext(), "目录不存在，请输入有效路径", Toast.LENGTH_SHORT).show()
                            return@setOnPreferenceChangeListener false
                        }
                    }
                    true
                }
                wallpaperCategory.addPreference(this)
            }

            // === 更新设置 ===
            val updateCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "更新设置"
            }
            screen.addPreference(updateCategory)

            SwitchPreferenceCompat(context).apply {
                key = "pref_auto_check_on_launch"
                title = getString(R.string.pref_auto_check_on_launch)
                summary = getString(R.string.pref_auto_check_on_launch_summary)
                setDefaultValue(true)
                updateCategory.addPreference(this)
            }

            SwitchPreferenceCompat(context).apply {
                key = "pref_auto_check"
                title = getString(R.string.pref_auto_check)
                summary = getString(R.string.pref_auto_check_summary)
                setDefaultValue(true)
                updateCategory.addPreference(this)
            }

            DropDownPreference(context).apply {
                key = "pref_check_interval"
                title = getString(R.string.pref_check_interval)
                entries = arrayOf(
                    getString(R.string.interval_1h),
                    getString(R.string.interval_3h),
                    getString(R.string.interval_6h),
                    getString(R.string.interval_12h),
                    getString(R.string.interval_24h)
                )
                entryValues = arrayOf("1", "3", "6", "12", "24")
                setDefaultValue("6")
                summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                updateCategory.addPreference(this)
            }

            SwitchPreferenceCompat(context).apply {
                key = "pref_auto_download"
                title = getString(R.string.pref_auto_download)
                summary = getString(R.string.pref_auto_download_summary)
                setDefaultValue(false)
                updateCategory.addPreference(this)
            }

            SwitchPreferenceCompat(context).apply {
                key = "pref_wifi_only"
                title = getString(R.string.pref_wifi_only)
                summary = getString(R.string.pref_wifi_only_summary)
                setDefaultValue(true)
                updateCategory.addPreference(this)
            }

            // === 后台保活设置 ===
            val keepAliveCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "后台保活"
            }
            screen.addPreference(keepAliveCategory)

            // 保活开关
            SwitchPreferenceCompat(context).apply {
                key = "pref_keep_alive_enabled"
                title = "启用后台保活"
                summary = "保持应用在后台运行，确保自动检查更新不被中断"
                setDefaultValue(false)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    com.swupdater.service.KeepAliveService.setEnabled(requireContext(), enabled)
                    AppLog.i("Settings", "后台保活已${if (enabled) "开启" else "关闭"}")
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // 开机自启动
            SwitchPreferenceCompat(context).apply {
                key = "pref_boot_auto_start"
                title = "开机自启动"
                summary = "设备重启后自动启动应用并开启保活服务"
                setDefaultValue(true)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    com.swupdater.service.KeepAliveService.setBootAutoStartEnabled(requireContext(), enabled)
                    AppLog.i("Settings", "开机自启已${if (enabled) "开启" else "关闭"}")
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // 电池优化白名单
            Preference(context).apply {
                key = "pref_battery_optimization"
                title = "忽略电池优化"
                summary = if (com.swupdater.service.KeepAliveService.isIgnoringBatteryOptimization(requireContext())) {
                    "已加入电池优化白名单 ✓"
                } else {
                    "未加入白名单，可能被系统限制后台运行，点击设置"
                }
                setOnPreferenceClickListener {
                    com.swupdater.service.KeepAliveService.requestIgnoreBatteryOptimization(requireContext())
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // Root保活
            SwitchPreferenceCompat(context).apply {
                key = "pref_root_keep_alive"
                title = "Root 保活"
                summary = if (com.swupdater.service.KeepAliveService.isDeviceRooted()) {
                    "已检测到Root权限，启用后可通过Root提升保活能力"
                } else {
                    "未检测到Root权限，此功能需要已Root的设备"
                }
                setDefaultValue(false)
                isEnabled = com.swupdater.service.KeepAliveService.isDeviceRooted()
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    com.swupdater.service.KeepAliveService.setRootKeepAliveEnabled(requireContext(), enabled)
                    AppLog.i("Settings", "Root保活已${if (enabled) "开启" else "关闭"}")
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // Root 自动安装
            SwitchPreferenceCompat(context).apply {
                key = "pref_root_auto_install"
                title = "Root 自动安装"
                val isRooted = com.swupdater.util.RootInstallHelper.isDeviceRooted()
                summary = if (isRooted) {
                    "已检测到Root权限，下载完成后自动静默安装，无需手动确认"
                } else {
                    "未检测到Root权限，此功能需要已Root的设备"
                }
                setDefaultValue(isRooted) // 有 Root 默认开启
                isEnabled = isRooted
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    AppLog.i("Settings", "Root自动安装已${if (enabled) "开启" else "关闭"}")
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // 安装后自动启动游戏
            SwitchPreferenceCompat(context).apply {
                key = "pref_auto_launch_game"
                title = "安装后自动启动游戏"
                summary = "安装完成后自动启动游戏，包括Root静默安装和系统安装"
                setDefaultValue(true)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    AppLog.i("Settings", "安装后自动启动游戏已${if (enabled) "开启" else "关闭"}")
                    true
                }
                keepAliveCategory.addPreference(this)
            }

            // 保活说明
            Preference(context).apply {
                key = "pref_keep_alive_info"
                title = "保活说明"
                summary = "后台保活采用前台服务通知栏、WakeLock防休眠、电量优化白名单、开机自启等多种方式保护应用后台运行。Root保活可通过降低OOM优先级提升存活率。"
                isSelectable = false
                keepAliveCategory.addPreference(this)
            }

            // === 安全设置 ===
            val securityCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "安全设置"
            }
            screen.addPreference(securityCategory)

            val captureCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "配置抓取"
            }
            screen.addPreference(captureCategory)

            val isRooted = com.swupdater.util.RootInstallHelper.isDeviceRooted()

            SwitchPreferenceCompat(context).apply {
                key = "pref_capture_auto_stop"
                title = "抓取后自动停止"
                summary = "捕获到游戏数据后自动停止代理服务，减少对网络的影响"
                setDefaultValue(true)
                isEnabled = isRooted
                setOnPreferenceChangeListener { _, newValue ->
                    com.swupdater.capture.CaptureService.setAutoStopEnabled(requireContext(), newValue as Boolean)
                    true
                }
                captureCategory.addPreference(this)
            }

            SwitchPreferenceCompat(context).apply {
                key = "pref_capture_keep_cert"
                title = "保留 CA 证书"
                summary = "停止抓取后保留系统 CA 证书，避免重复安装。关闭则停止时自动卸载证书"
                setDefaultValue(false)
                isEnabled = isRooted
                setOnPreferenceChangeListener { _, newValue ->
                    com.swupdater.capture.CaptureService.setKeepCertEnabled(requireContext(), newValue as Boolean)
                    true
                }
                captureCategory.addPreference(this)
            }

            Preference(context).apply {
                key = "pref_capture_cert_status"
                title = "CA 证书状态"
                summary = if (isRooted) {
                    if (com.swupdater.capture.CertificateManager.isCaInstalledInSystem()) {
                        "CA 证书已安装到系统目录 ✓"
                    } else {
                        "CA 证书未安装，开始抓取时将自动安装"
                    }
                } else {
                    "需要 Root 权限"
                }
                isEnabled = isRooted
                setOnPreferenceClickListener {
                    com.swupdater.capture.CertificateManager.initialize(requireContext())
                    val installed = com.swupdater.capture.CertificateManager.installCaToSystem(requireContext())
                    summary = if (installed) "CA 证书已安装到系统目录 ✓" else "CA 证书安装失败"
                    true
                }
                captureCategory.addPreference(this)
            }

            Preference(context).apply {
                key = "pref_capture_open_dir"
                title = "打开抓取数据目录"
                summary = "查看已导出的 JSON 配置文件（Download/SWUpdater/capture）"
                isEnabled = isRooted
                setOnPreferenceClickListener {
                    val captureDir = java.io.File(
                        com.swupdater.capture.CaptureRepository.getCaptureDir(requireContext()).absolutePath
                    )
                    if (!captureDir.exists()) captureDir.mkdirs()
                    try {
                        val relPath = captureDir.absolutePath
                            .substringAfter(android.os.Environment.getExternalStorageDirectory().absolutePath)
                            .trimStart('/')
                        val treeUri = android.provider.DocumentsContract.buildTreeDocumentUri(
                            "com.android.externalstorage.documents",
                            "primary:$relPath"
                        )
                        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, treeUri)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        android.widget.Toast.makeText(
                            requireContext(),
                            "目录: ${captureDir.absolutePath}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    true
                }
                captureCategory.addPreference(this)
            }

            Preference(context).apply {
                key = "pref_capture_clear"
                title = "清除抓取数据"
                summary = "删除所有已导出的 JSON 配置文件"
                isEnabled = isRooted
                setOnPreferenceClickListener {
                    val count = com.swupdater.capture.CaptureRepository.clearAllCaptures(requireContext())
                    android.widget.Toast.makeText(
                        requireContext(),
                        "已清除 $count 条抓取记录",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                captureCategory.addPreference(this)
            }

            SwitchPreferenceCompat(context).apply {
                key = "pref_verify_integrity"
                title = getString(R.string.pref_verify_integrity)
                summary = getString(R.string.pref_verify_integrity_summary)
                setDefaultValue(true)
                securityCategory.addPreference(this)
            }

            // === 调试设置 ===
            val debugCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "调试"
            }
            screen.addPreference(debugCategory)

            // 日志模式开关
            SwitchPreferenceCompat(context).apply {
                key = "pref_log_mode"
                title = "日志模式"
                summary = "开启后将记录详细日志，仅保留最近7天，便于排查问题"
                setDefaultValue(false)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    AppLog.setLogModeEnabled(requireContext(), enabled)
                    AppLog.i("Settings", "日志模式已${if (enabled) "开启" else "关闭"}")
                    true
                }
                debugCategory.addPreference(this)
            }

            // 测试自动下载
            Preference(context).apply {
                key = "pref_test_auto_download"
                title = "测试自动下载"
                summary = "立即触发一次后台版本检查，模拟自动下载流程。需开启「自动下载」且在WiFi环境下才会自动下载"
                setOnPreferenceClickListener {
                    com.swupdater.service.VersionCheckWorker.scheduleOneTimeCheck(requireContext())
                    Toast.makeText(requireContext(), "已触发后台版本检查，请查看通知栏", Toast.LENGTH_LONG).show()
                    AppLog.i("Settings", "手动触发自动下载测试")
                    true
                }
                debugCategory.addPreference(this)
            }

            // 查看日志
            Preference(context).apply {
                key = "pref_view_log"
                title = "查看日志"
                summary = "查看版本检测的详细日志信息"
                setOnPreferenceClickListener {
                    showLogDialog()
                    true
                }
                debugCategory.addPreference(this)
            }

            // 导出日志
            Preference(context).apply {
                key = "pref_export_log"
                title = "导出日志"
                summary = "将日志导出到文件，便于分享和排查问题"
                setOnPreferenceClickListener {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        AppLog.flushToFile(requireContext())
                        withContext(Dispatchers.Main) {
                            val logFile = AppLog.getLogFile(requireContext())
                            Toast.makeText(
                                requireContext(),
                                "日志已导出至: ${logFile.absolutePath}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    true
                }
                debugCategory.addPreference(this)
            }

            // === 其他 ===
            val otherCategory = androidx.preference.PreferenceCategory(context).apply {
                title = "其他"
            }
            screen.addPreference(otherCategory)

            Preference(context).apply {
                key = "pref_clear_cache"
                title = getString(R.string.pref_clear_cache)
                summary = getString(R.string.pref_clear_cache_summary)
                setOnPreferenceClickListener {
                    val count = FileUtil.clearDownloadCache(requireContext())
                    Toast.makeText(
                        requireContext(),
                        "${getString(R.string.cache_cleared)} ($count 个文件)",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                otherCategory.addPreference(this)
            }

            Preference(context).apply {
                key = "pref_version"
                title = getString(R.string.pref_version)
                summary = "v${BuildConfig.VERSION_NAME}"
                isSelectable = true
                setOnPreferenceClickListener {
                    // 检查应用自身的新版本
                    checkSelfUpdate(BuildConfig.VERSION_NAME)
                    true
                }
                otherCategory.addPreference(this)
            }

            preferenceScreen = screen

            // 自动化回归入口（Debug/Release 均可用）：显式 Intent extra 强制弹出更新确认与下载渠道对话框，
            // 用于在「当前已是最新版本」时也能覆盖正式包的弹窗主题/布局膨胀链路。
            val testIntent = requireActivity().intent
            if (testIntent.getBooleanExtra(EXTRA_TEST_SHOW_UPDATE_DIALOG, false)) {
                testIntent.removeExtra(EXTRA_TEST_SHOW_UPDATE_DIALOG)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (isAdded) {
                        showUpdateDialog(BuildConfig.VERSION_NAME, "9.9.9")
                    }
                }
            }
        }

        private fun showLogDialog() {
            val logText = AppLog.getLogText()
            val displayText = if (logText.isBlank()) "暂无日志，请先执行一次版本检查" else logText

            MaterialAlertDialogBuilder(requireContext())
                .setTitle("检测日志")
                .setMessage(displayText)
                .setPositiveButton("确定", null)
                .setNeutralButton("复制") { _, _ ->
                    val clipboard = requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("日志", displayText))
                    Toast.makeText(requireContext(), "日志已复制到剪贴板", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        /**
         * 检查本应用自身是否有新版本
         * 从 GitHub Release 获取最新版本号，与当前版本对比
         * 支持 GitHub API 镜像加速，国内可用
         */
        private fun checkSelfUpdate(currentVersion: String) {
            val pref = findPreference<Preference>("pref_version")
            pref?.summary = "正在检查更新…"

            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        // 检查版本前先清理旧安装包
                        val clearedCount = FileUtil.clearSelfUpdateCache(requireContext())
                        if (clearedCount > 0) {
                            AppLog.i("Settings", "已清除 $clearedCount 个旧安装包")
                        }

                        // GitHub API 镜像列表（原版 + 国内加速），依次尝试
                        val apiMirrors = listOf(
                            "https://api.github.com/repos/michaelggr/SWUpdater/releases/latest",
                            "https://ghgo.xyz/https://api.github.com/repos/michaelggr/SWUpdater/releases/latest",
                            "https://gh-proxy.com/https://api.github.com/repos/michaelggr/SWUpdater/releases/latest",
                            "https://mirror.ghproxy.com/https://api.github.com/repos/michaelggr/SWUpdater/releases/latest"
                        )

                        val client = okhttp3.OkHttpClient.Builder()
                            .dns(com.swupdater.network.NetworkUtil.Ipv4PreferredDns())
                            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                            .build()

                        for (url in apiMirrors) {
                            try {
                                val request = okhttp3.Request.Builder().url(url).build()
                                val response = client.newCall(request).execute()
                                if (!response.isSuccessful) {
                                    response.close()
                                    continue
                                }
                                val body = response.body?.string()
                                response.close()
                                if (body.isNullOrBlank()) continue

                                val json = com.google.gson.JsonParser.parseString(body).asJsonObject
                                val tagName = json.get("tag_name")?.asString ?: continue
                                // 同时提取下载页 URL（优先镜像）
                                val htmlUrl = json.get("html_url")?.asString
                                return@withContext tagName.removePrefix("v") to htmlUrl
                            } catch (_: Exception) {
                                continue // 当前镜像失败，尝试下一个
                            }
                        }
                        null // 所有镜像都失败
                    }

                    if (result == null) {
                        pref?.summary = "v$currentVersion（检查失败，稍后重试）"
                        Toast.makeText(requireContext(), "检查更新失败，请检查网络", Toast.LENGTH_SHORT).show()
                        return@launch
                    }

                    val (latestVersion, _) = result

                    if (com.swupdater.util.AppInfoUtil.isNewerVersion(latestVersion, currentVersion)) {
                        // 有新版本
                        pref?.summary = "v$currentVersion → v$latestVersion 有新版本！"
                        showUpdateDialog(currentVersion, latestVersion)
                    } else {
                        // 已是最新
                        pref?.summary = "v$currentVersion（已是最新版本）"
                        Toast.makeText(requireContext(), "当前已是最新版本 v$currentVersion", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    pref?.summary = "v$currentVersion（检查失败）"
                    Toast.makeText(requireContext(), "检查更新失败: ${e.message}", Toast.LENGTH_SHORT).show()
                    AppLog.e("Settings", "检查应用更新失败: ${e.message}")
                }
            }
        }

        /**
         * 显示更新对话框，提供多个下载镜像
         */
        private fun showUpdateDialog(currentVersion: String, latestVersion: String) {
            // 先显示明确的更新确认与「立即下载」按钮，再单独选择下载渠道
            // 注意：AppCompat AlertDialog 同时设置 message 与 items 时，部分机型/主题只渲染 message，
            // 导致下载渠道列表不可见，因此拆成两个对话框。
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("发现新版本 v$latestVersion")
                .setMessage("当前版本: v$currentVersion\n最新版本: v$latestVersion\n\n是否立即下载新版本？")
                .setPositiveButton("立即下载") { _, _ ->
                    showDownloadChannelDialog(latestVersion)
                }
                .setNegativeButton("稍后", null)
                .show()
        }

        private fun showDownloadChannelDialog(latestVersion: String) {
            val downloadMirrors = listOf(
                "gh-proxy 加速（推荐）" to "https://gh-proxy.com/https://github.com/michaelggr/SWUpdater/releases/download/v$latestVersion/app-release.apk",
                "GitHub 下载" to "https://github.com/michaelggr/SWUpdater/releases/download/v$latestVersion/app-release.apk",
                "ghgo 加速" to "https://ghgo.xyz/https://github.com/michaelggr/SWUpdater/releases/download/v$latestVersion/app-release.apk",
                "ghproxy 加速" to "https://mirror.ghproxy.com/https://github.com/michaelggr/SWUpdater/releases/download/v$latestVersion/app-release.apk"
            )

            val mirrorNames = downloadMirrors.map { it.first }.toTypedArray()

            MaterialAlertDialogBuilder(requireContext())
                .setTitle("选择下载方式")
                .setItems(mirrorNames) { _, which ->
                    val url = downloadMirrors[which].second
                    // 直接下载 APK，而不是打开页面
                    com.swupdater.service.DownloadService.start(
                        requireContext(),
                        url,
                        "SWUpdater v$latestVersion"
                    )
                    Toast.makeText(requireContext(), "开始下载: ${mirrorNames[which]}", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }
}