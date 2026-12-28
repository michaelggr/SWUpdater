package com.swupdater.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.swupdater.model.DownloadState
import com.swupdater.network.DownloadManager
import com.swupdater.util.AppLog
import com.swupdater.util.FileUtil
import com.swupdater.util.RootInstallHelper
import kotlinx.coroutines.*

class DownloadService : Service() {

    companion object {
        const val NOTIFICATION_ID = 1001

        const val ACTION_START_DOWNLOAD = "com.swupdater.action.START_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.swupdater.action.CANCEL_DOWNLOAD"

        const val EXTRA_DOWNLOAD_URL = "download_url"
        const val EXTRA_VERSION_NAME = "version_name"
        const val EXTRA_VERIFY_ENABLED = "verify_enabled"
        const val EXTRA_EXPECTED_SIZE = "expected_size"
        const val EXTRA_EXPECTED_MD5 = "expected_md5"
        const val EXTRA_EXPECTED_SHA256 = "expected_sha256"

        @Volatile
        var isDownloading = false
            private set

        fun start(
            context: Context,
            url: String,
            versionName: String,
            spec: DownloadManager.VerificationSpec = DownloadManager.VerificationSpec()
        ) {
            if (isDownloading) {
                AppLog.i(TAG, "已有下载任务进行中，跳过")
                return
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_DOWNLOAD_URL, url)
                putExtra(EXTRA_VERSION_NAME, versionName)
                putExtra(EXTRA_VERIFY_ENABLED, spec.enabled)
                putExtra(EXTRA_EXPECTED_SIZE, spec.fileSize)
                putExtra(EXTRA_EXPECTED_MD5, spec.md5)
                putExtra(EXTRA_EXPECTED_SHA256, spec.sha256)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun isWifiConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // minSdk=24 (Android 7.0) 起始终支持 NetworkCapabilities
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        }

        private const val TAG = "DownloadSvc"
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var progressJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        DownloadNotificationHelper.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_DOWNLOAD -> {
                val url = intent.getStringExtra(EXTRA_DOWNLOAD_URL) ?: return START_NOT_STICKY
                val versionName = intent.getStringExtra(EXTRA_VERSION_NAME) ?: "unknown"

                val initialNotification = DownloadNotificationHelper.createInitialNotification(this)
                // Android 14+ 必须指定前台服务类型
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIFICATION_ID, initialNotification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIFICATION_ID, initialNotification)
                }

                val spec = DownloadManager.VerificationSpec(
                    enabled = intent.getBooleanExtra(EXTRA_VERIFY_ENABLED, true),
                    fileSize = intent.getLongExtra(EXTRA_EXPECTED_SIZE, 0L),
                    md5 = intent.getStringExtra(EXTRA_EXPECTED_MD5).orEmpty(),
                    sha256 = intent.getStringExtra(EXTRA_EXPECTED_SHA256).orEmpty()
                )
                isDownloading = true
                AppLog.section(TAG, "前台下载服务启动")
                AppLog.i(TAG, "版本: $versionName, URL: ${url.take(80)}...")
                startDownload(url, versionName, spec)
            }
            ACTION_CANCEL_DOWNLOAD -> {
                DownloadManager.cancelDownload()
                isDownloading = false
                AppLog.w(TAG, "用户取消下载")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startDownload(url: String, versionName: String, spec: DownloadManager.VerificationSpec) {
        val cleared = FileUtil.clearDownloadCache(this)
        if (cleared > 0) {
            AppLog.i(TAG, "已清理 $cleared 个旧安装包")
        }

        val targetFile = FileUtil.getApkFile(this, versionName)
        AppLog.i(TAG, "下载目标: ${targetFile.name}")
        // 先清空旧进度，避免 collector 立即收到上一次下载的终态而误触发安装
        DownloadManager.updateProgress(com.swupdater.model.DownloadProgress())

        progressJob?.cancel()
        progressJob = serviceScope.launch {
            DownloadManager.progress.collect { progress ->
                DownloadNotificationHelper.updateProgress(this@DownloadService, progress)

                when (progress.state) {
                    DownloadState.VERIFIED -> {
                        isDownloading = false
                        AppLog.i(TAG, "下载校验通过，准备安装")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(false)
                        }

                        val prefs = PreferenceManager.getDefaultSharedPreferences(this@DownloadService)
                        val rootAutoInstall = prefs.getBoolean("pref_root_auto_install", false)
                        val isRooted = RootInstallHelper.isDeviceRooted()

                        if (rootAutoInstall && isRooted && progress.filePath.isNotEmpty() &&
                            DownloadManager.claimAutoInstall()
                        ) {
                            AppLog.i(TAG, "Root 自动安装模式，开始静默安装")
                            DownloadNotificationHelper.updateProgress(this@DownloadService,
                                progress.copy(state = DownloadState.INSTALLING))

                            serviceScope.launch(Dispatchers.IO) {
                                val result = RootInstallHelper.installSilently(progress.filePath)
                                if (result.success) {
                                    AppLog.i(TAG, "Root 自动安装成功")
                                    DownloadNotificationHelper.showInstallCompleteNotification(this@DownloadService)
                                    val apkFile = java.io.File(progress.filePath)
                                    if (apkFile.exists()) apkFile.delete()
                                    AppLog.i(TAG, "安装包已清理: ${apkFile.name}")
                                    // 根据设置决定是否自动启动游戏
                                    val autoLaunch = PreferenceManager
                                        .getDefaultSharedPreferences(this@DownloadService)
                                        .getBoolean("pref_auto_launch_game", true)
                                    if (autoLaunch) {
                                        AppLog.i(TAG, "自动启动游戏已开启，正在启动...")
                                        com.swupdater.util.AppInfoUtil.launchGame(this@DownloadService)
                                    }
                                } else {
                                    AppLog.e(TAG, "Root 自动安装失败: ${result.message}")
                                    DownloadNotificationHelper.showInstallFailedNotification(this@DownloadService, result.message)
                                }
                                stopSelf()
                            }
                        } else {
                            AppLog.i(TAG, "等待用户手动安装，显示通知")
                            DownloadNotificationHelper.updateProgress(this@DownloadService, progress)
                            stopSelf()
                        }
                    }
                    DownloadState.FAILED,
                    DownloadState.VERIFY_FAILED -> {
                        isDownloading = false
                        if (progress.state == DownloadState.FAILED) {
                            AppLog.e(TAG, "下载失败")
                        } else {
                            AppLog.e(TAG, "校验失败，已保留安装包供排查")
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(false)
                        }
                        stopSelf()
                    }
                    else -> {}
                }
            }
        }
        DownloadManager.startDownload(url, targetFile, serviceScope, spec)
    }

    override fun onDestroy() {
        super.onDestroy()
        progressJob?.cancel()
        serviceScope.cancel()
        isDownloading = false
        AppLog.i(TAG, "下载服务已销毁")
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
