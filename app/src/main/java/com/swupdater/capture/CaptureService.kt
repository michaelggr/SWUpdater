package com.swupdater.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.swupdater.R
import com.swupdater.ui.MainActivity
import com.swupdater.util.AppLog
import com.swupdater.util.RootInstallHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetSocketAddress

class CaptureService : Service() {

    companion object {
        private const val TAG = "CaptureService"
        private const val NOTIFICATION_ID = 20001
        private const val CHANNEL_ID = "capture_channel"
        private const val CHANNEL_NAME = "配置抓取"

        private const val ACTION_START = "com.swupdater.action.START_CAPTURE"
        private const val ACTION_STOP = "com.swupdater.action.STOP_CAPTURE"
        const val ACTION_CAPTURE_STATE = "com.swupdater.action.CAPTURE_STATE"
        const val EXTRA_RUNNING = "extra_running"
        const val EXTRA_SUCCESS = "extra_success"
        const val EXTRA_SAVED_PATH = "extra_saved_path"
        const val EXTRA_ERROR = "extra_error"
        const val EXTRA_READY = "extra_ready"

        private const val PREFS_NAME = "sw_updater_capture"
        private const val PREF_AUTO_STOP = "capture_auto_stop"
        private const val PREF_KEEP_CERT = "capture_keep_cert"

        // 自动停止策略：等到 HubUserLogin 后再留 8 秒收尾；若始终未收到登录包，最多等 90 秒
        private const val LOGIN_GRACE_MS = 8_000L
        private const val MAX_WAIT_LOGIN_MS = 90_000L

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, CaptureService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun broadcastState(
            context: Context,
            running: Boolean,
            success: Boolean = false,
            savedPath: String? = null,
            error: String? = null,
            ready: Boolean = false
        ) {
            val intent = Intent(ACTION_CAPTURE_STATE).setPackage(context.packageName)
                .putExtra(EXTRA_RUNNING, running)
                .putExtra(EXTRA_SUCCESS, success)
                .putExtra(EXTRA_SAVED_PATH, savedPath)
                .putExtra(EXTRA_ERROR, error)
                .putExtra(EXTRA_READY, ready)
            context.sendBroadcast(intent)
        }

        fun isAutoStopEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(PREF_AUTO_STOP, true)
        }

        fun setAutoStopEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(PREF_AUTO_STOP, enabled).apply()
        }

        fun isKeepCertEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(PREF_KEEP_CERT, false)
        }

        fun setKeepCertEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(PREF_KEEP_CERT, enabled).apply()
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var proxyServer: CaptureProxyServer? = null
    private var captureJob: Job? = null

    private var capturedData = CaptureBuffer()
    private var lastSavedVersion = -1
    private var lastSavedPath: String? = null
    @Volatile
    private var hasLoginData = false
    @Volatile
    private var hasGameData = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture()
            ACTION_STOP -> stopCapture(saveData = true)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        cleanupCapture()
    }

    private fun startCapture() {
        if (isRunning) return

        if (!CertificateManager.supportsSystemCaInstall()) {
            AppLog.e(TAG, "Android ${android.os.Build.VERSION.SDK_INT} 不支持系统 CA 注入，拒绝启动抓取")
            stopSelf()
            return
        }

        if (!RootInstallHelper.isDeviceRooted()) {
            AppLog.e(TAG, "设备未 Root，无法启动抓取")
            stopSelf()
            return
        }

        // Android 14+ 必须指定前台服务类型，否则抛 SecurityException
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification("正在启动抓取服务..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification("正在启动抓取服务..."))
        }
        isRunning = true
        broadcastState(this, running = true)

        serviceScope.launch {
            try {
                // 初始化证书管理器
                CertificateManager.initialize(this@CaptureService)

                // 安装 CA 证书到系统目录
                if (!CertificateManager.isCaInstalledInSystem()) {
                    val installed = CertificateManager.installCaToSystem(this@CaptureService)
                    if (!installed) {
                        AppLog.e(TAG, "CA 证书安装失败")
                        updateNotification("CA 证书安装失败")
                        stopCapture(error = "CA 证书安装失败")
                        return@launch
                    }
                    AppLog.i(TAG, "CA 证书安装成功")
                }

                // 注入当前网络 DNS + 公共 DNS 兜底，再启动代理服务器（每条连接由代理内部创建独立解析器）
                CaptureProxyServer.configureDnsServers(collectDnsServers())
                proxyServer = CaptureProxyServer(8080, CertificateManager) { command, data ->
                    onGameDataParsed(command, data)
                }.apply {
                    onGameTrafficDetected = { hostname ->
                        AppLog.d(TAG, "检测到游戏流量: $hostname")
                    }
                }

                val started = proxyServer!!.start()
                if (!started) {
                    AppLog.e(TAG, "代理服务器启动失败")
                    updateNotification("代理服务器启动失败")
                    stopCapture(error = "代理服务器启动失败（端口 8080 可能被占用）")
                    return@launch
                }

                // 设置 iptables 规则
                val gameUid = IptablesManager.getGameUid()
                val redirectOk = IptablesManager.setupRedirect(8080, gameUid)
                if (!redirectOk) {
                    AppLog.e(TAG, "iptables 规则设置失败")
                    updateNotification("流量重定向设置失败")
                    stopCapture(error = "流量重定向设置失败")
                    return@launch
                }

                AppLog.i(TAG, "抓取服务启动成功")
                updateNotification("抓取服务运行中，启动游戏即可抓取配置")

                // 显示悬浮窗
                CaptureOverlayService.show(this@CaptureService)
                CaptureOverlayService.updateStatus(this@CaptureService, CaptureOverlayService.STATUS_WAITING, "等待游戏数据...")

                // 代理与 iptables 全部就绪后通知 UI 拉起游戏（避免固定延时竞态）
                broadcastState(this@CaptureService, running = true, ready = true)

                // 启动监控循环
                startMonitoring()

            } catch (e: Exception) {
                Log.e(TAG, "抓取服务启动异常", e)
                AppLog.e(TAG, "抓取服务启动异常: ${e.message}")
                updateNotification("启动异常: ${e.message}")
                stopCapture(saveData = hasGameData, error = "启动异常: ${e.message}")
            }
        }
    }

    /**
     * 收集当前网络下发的 IPv4 DNS，并混入公共 DNS 兜底。
     * 系统解析偶发把域名解析到 fe80::1 等不可用地址，导致游戏连接超时掉线；
     * 使用「系统 DNS 优先 + 公共 DNS 兜底 + IPv4_ONLY」可显著降低解析故障率。
     */
    private fun collectDnsServers(): List<InetSocketAddress> {
        val systemDns = mutableListOf<InetSocketAddress>()
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val active = cm?.activeNetwork
            val dnsServers = active?.let { cm.getLinkProperties(it)?.dnsServers }.orEmpty()
            AppLog.d(TAG, "系统下发 DNS: ${dnsServers.joinToString { it.hostAddress ?: "?" }}")
            dnsServers.forEach { addr ->
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
                    !addr.isAnyLocalAddress && !addr.isMulticastAddress
                ) {
                    systemDns.add(InetSocketAddress(addr, 53))
                }
            }
        }.onFailure { AppLog.w(TAG, "读取系统 DNS 失败: ${it.message}") }

        val publicDns = listOf("223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8")
            .map { InetSocketAddress(it, 53) }
        val merged = (systemDns.take(2) + publicDns).distinctBy { it.hostString }.take(4)
        AppLog.i(TAG, "代理 DNS 列表: ${merged.joinToString { it.hostString }}")
        return merged
    }

    private fun startMonitoring() {
        var firstDataAt = 0L
        captureJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                if (!isAutoStopEnabled(this@CaptureService)) continue
                if (!hasGameData) continue
                if (firstDataAt == 0L) firstDataAt = System.currentTimeMillis()
                val elapsed = System.currentTimeMillis() - firstDataAt
                // 优先等到 HubUserLogin 后再留 8 秒收尾；始终拿不到登录包时最多等 90 秒
                val shouldStop = hasLoginData && elapsed >= LOGIN_GRACE_MS ||
                        !hasLoginData && elapsed >= MAX_WAIT_LOGIN_MS
                if (shouldStop) {
                    AppLog.i(TAG, "已捕获游戏数据，自动停止抓取 (登录包=${hasLoginData}, 等待=${elapsed}ms)")
                    stopCapture(saveData = true)
                    break
                }
            }
        }
    }

    @Synchronized
    private fun onGameDataParsed(command: String, data: Map<String, Any?>) {
        hasGameData = true
        capturedData.put(command, data)
        if (command == "HubUserLogin") hasLoginData = true

        val summary = when (command) {
            "HubUserLogin" -> {
                val units = (data["unitCount"] as? Number)?.toInt()
                val runes = (data["runeCount"] as? Number)?.toInt()
                val artifacts = (data["artifactCount"] as? Number)?.toInt()
                if (units != null && runes != null && artifacts != null) {
                    "登录数据 (魔灵:$units 符文:$runes 遗物:$artifacts)"
                } else {
                    "登录数据"
                }
            }
            "HiveAuthToken", "HiveUserMe", "HiveUserProfile", "HiveAuthIndex" -> "登录数据"
            "HubUnitList" -> "魔灵列表 (${(data["count"] as? Number)?.toInt() ?: "?"}个)"
            "HubUserRunes", "HubGetRuneList" -> "符文列表 (${(data["count"] as? Number)?.toInt() ?: "?"}个)"
            "HubGetArtifactList" -> "遗物列表 (${(data["count"] as? Number)?.toInt() ?: "?"}个)"
            "BattleDungeonResult", "BattleDungeonResult_V2" -> "副本结果"
            "Summon" -> "召唤结果"
            else -> command
        }

        AppLog.i(TAG, "已抓取: $summary")
        updateNotification("已抓取: $summary")

        // 更新悬浮窗状态
        CaptureOverlayService.updateStatus(this, CaptureOverlayService.STATUS_CAPTURING, "已抓取: $summary")

        // 关键登录包到达后立刻增量落盘，避免进程被系统回收导致整次抓取丢失
        if (command == "HubUserLogin") {
            serviceScope.launch { saveCapturedData(finalSave = false) }
        }
    }

    @Synchronized
    private fun saveCapturedData(finalSave: Boolean = true, notifySuccess: Boolean = false) {
        if (capturedData.isEmpty()) return
        val version = capturedData.version()
        // 与增量落盘/停止落盘去重；内容有更新时仍会重新写盘
        if (version == lastSavedVersion && lastSavedPath != null) {
            if (finalSave) {
                CaptureOverlayService.showSuccess(this, lastSavedPath!!)
                if (notifySuccess) broadcastState(this, running = false, success = true, savedPath = lastSavedPath)
            }
            return
        }

        val snapshot = capturedData.snapshot()
        val repository = CaptureRepository
        // 增量落盘写固定文件 capture_latest.json，避免多次登录包产生一堆时间戳文件
        val file = repository.saveCapture(this, snapshot, if (finalSave) null else "capture_latest.json")
        val exporterFile = repository.saveSwExporterCapture(this, snapshot)
        val shareFile = exporterFile ?: file
        if (shareFile != null) {
            lastSavedVersion = version
            lastSavedPath = shareFile.absolutePath
            if (finalSave) {
                AppLog.i(TAG, "抓取数据已保存: ${shareFile.absolutePath}")
                // 悬浮窗显示成功+分享按钮
                CaptureOverlayService.showSuccess(this, shareFile.absolutePath)
                if (notifySuccess) broadcastState(this, running = false, success = true, savedPath = shareFile.absolutePath)
            } else {
                AppLog.i(TAG, "登录数据增量快照已保存: ${shareFile.absolutePath}")
            }
        } else {
            AppLog.e(TAG, "抓取数据保存失败")
        }
    }

    private fun stopCapture(saveData: Boolean = false, error: String? = null) {
        if (!isRunning) return

        // 立即把状态置为停止并通知界面，避免落盘耗时长导致「停止抓取」按钮卡住
        isRunning = false
        broadcastState(this, running = false, error = error)

        serviceScope.launch {
            if (saveData && hasGameData) {
                saveCapturedData(finalSave = true, notifySuccess = true)
            }
            cleanupCapture()
            // stopForeground(int) 从 API 33 才有，低版本用 stopForeground(boolean)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        }
    }

    private fun cleanupCapture() {
        captureJob?.cancel()
        captureJob = null

        IptablesManager.cleanupRedirect()

        proxyServer?.stop()
        proxyServer = null

        if (!isKeepCertEnabled(this)) {
            CertificateManager.uninstallCaFromSystem()
        }

        // 延迟隐藏悬浮窗（给用户时间查看结果和分享）
        if (!hasGameData) {
            CaptureOverlayService.hide(this)
        }

        capturedData = CaptureBuffer()
        lastSavedVersion = -1
        lastSavedPath = null
        hasLoginData = false
        hasGameData = false
        isRunning = false

        AppLog.i(TAG, "抓取服务已停止")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "游戏配置抓取服务状态"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("魔灵召唤 · 配置抓取")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .addAction(0, "停止", stopPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
