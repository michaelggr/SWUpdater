package com.swupdater.util

import android.os.Build
import java.io.File

object RootInstallHelper {

    private const val TAG = "RootInstall"

    // Root 检测需要 fork su 进程，缓存结果避免在主线程反复阻塞
    @Volatile
    private var cachedRootResult: Boolean? = null

    fun isDeviceRooted(): Boolean {
        cachedRootResult?.let { return it }
        val result = detectRoot()
        cachedRootResult = result
        return result
    }

    fun resetRootCache() {
        cachedRootResult = null
    }

    private fun detectRoot(): Boolean {
        val (success, output) = RootCommandUtil.executeRootCommand("id", 5_000L)
        if (success && output.contains("uid=0")) {
            AppLog.i(TAG, "Root 检测: su 可执行 → $output")
            return true
        }
        AppLog.d(TAG, "Root 检测: su 执行失败 → $output")

        // 方式2：检查常见 su 路径
        val suPaths = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su"
        )
        for (path in suPaths) {
            if (File(path).exists()) {
                AppLog.i(TAG, "Root 检测: 发现 su → $path")
                return true
            }
        }
        AppLog.i(TAG, "Root 检测: 设备未 Root")
        return false
    }

    fun installSilently(apkPath: String): InstallResult {
        val file = File(apkPath)
        if (!file.exists()) {
            AppLog.e(TAG, "Root 安装失败: APK 文件不存在 $apkPath")
            return InstallResult(false, "APK 文件不存在: $apkPath")
        }

        return try {
            val size = file.length()
            if (size <= 0L) {
                return InstallResult(false, "APK 文件为空")
            }

            if (Build.VERSION.SDK_INT >= 34) {
                installViaSession(apkPath, size)
            } else {
                val command = "pm install -r -g \"$apkPath\""
                AppLog.i(TAG, "Root 静默安装命令: $command")
                val (success, output) = RootCommandUtil.executeRootCommand(command, 180_000L)
                AppLog.i(TAG, "Root 安装结果: success=$success, output=$output")
                if (success && isPmSuccess(output)) {
                    AppLog.i(TAG, "Root 静默安装成功: $apkPath")
                    InstallResult(true, "安装成功")
                } else {
                    val msg = output.ifEmpty { "pm install 执行失败" }
                    AppLog.e(TAG, "Root 静默安装失败: $msg")
                    InstallResult(false, msg)
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "Root 静默安装异常: ${e.message}")
            InstallResult(false, e.message ?: "安装异常")
        }
    }

    /** pm install 即使 exitCode=0 也可能输出 Failure（INSTALL_FAILED_...），必须校验输出 */
    private fun isPmSuccess(output: String): Boolean {
        return !output.contains("Failure", ignoreCase = true) &&
            (output.contains("Success", ignoreCase = true) || output.isBlank())
    }

    /**
     * Android 14+ 会话安装：分步执行 pm install-create / write / commit，
     * 避免用 grep|xargs 拼 shell 命令导致会话 ID 解析或引号转义出错。
     */
    private fun installViaSession(apkPath: String, size: Long): InstallResult {
        val escapedPath = apkPath.replace("\"", "\\\"")
        val createCmd = "pm install-create -S $size"
        val (createOk, createOut) = RootCommandUtil.executeRootCommand(createCmd, 60_000L)
        AppLog.i(TAG, "install-create: $createOut")
        if (!createOk || !isPmSuccess(createOut)) {
            return InstallResult(false, "创建安装会话失败: $createOut")
        }

        val sessionId = Regex("""\[(\d+)\]""").find(createOut)?.groupValues?.get(1)
        if (sessionId == null) {
            return InstallResult(false, "无法解析安装会话 ID: $createOut")
        }

        val writeCmd = "pm install-write -S $size $sessionId \"$escapedPath\""
        val (writeOk, writeOut) = RootCommandUtil.executeRootCommand(writeCmd, 180_000L)
        AppLog.i(TAG, "install-write: $writeOut")
        if (!writeOk || !isPmSuccess(writeOut)) {
            RootCommandUtil.executeRootCommand("pm install-abandon $sessionId", 30_000L)
            return InstallResult(false, "写入安装会话失败: $writeOut")
        }

        val commitCmd = "pm install-commit $sessionId"
        val (commitOk, commitOut) = RootCommandUtil.executeRootCommand(commitCmd, 180_000L)
        AppLog.i(TAG, "install-commit: $commitOut")
        if (!commitOk || !isPmSuccess(commitOut)) {
            RootCommandUtil.executeRootCommand("pm install-abandon $sessionId", 30_000L)
            return InstallResult(false, "提交安装会话失败: $commitOut")
        }

        AppLog.i(TAG, "Root 静默安装成功(会话 $sessionId): $apkPath")
        return InstallResult(true, "安装成功")
    }

    data class InstallResult(
        val success: Boolean,
        val message: String
    )
}
