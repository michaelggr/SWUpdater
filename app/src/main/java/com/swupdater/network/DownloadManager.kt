package com.swupdater.network

import com.swupdater.model.DownloadProgress
import com.swupdater.model.DownloadState
import com.swupdater.util.AppLog
import com.swupdater.util.ChecksumUtil
import com.swupdater.util.FileUtil
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object DownloadManager {

    private const val TAG = "DownloadMgr"
    private const val BUFFER_SIZE = 8192
    private const val SPEED_SAMPLE_INTERVAL = 1000L
    private const val PROGRESS_EMIT_INTERVAL = 200L

    /** 下载完成后的完整性校验参数，与 UI/Service 生命周期解耦 */
    data class VerificationSpec(
        val enabled: Boolean = true,
        val fileSize: Long = 0,
        val md5: String = "",
        val sha256: String = ""
    )

    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress

    fun updateProgress(value: DownloadProgress) {
        _progress.value = value
    }

    private var downloadJob: Job? = null
    private var activeCall: Call? = null
    @Volatile
    private var isCancelled = false
    private val autoInstallClaimed = AtomicBoolean(false)

    /** 保证同一次下载只触发一次自动安装，避免 Service 与 Activity 重复安装 */
    fun claimAutoInstall(): Boolean = autoInstallClaimed.compareAndSet(false, true)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(NetworkUtil.Ipv4PreferredDns())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var verificationSpec: VerificationSpec = VerificationSpec()

    fun startDownload(
        url: String,
        targetFile: File,
        coroutineScope: CoroutineScope,
        spec: VerificationSpec = VerificationSpec()
    ) {
        if (downloadJob?.isActive == true) {
            AppLog.w(TAG, "已有下载任务进行中，忽略重复启动")
            return
        }
        isCancelled = false
        autoInstallClaimed.set(false)
        verificationSpec = spec
        AppLog.section(TAG, "启动下载任务")
        AppLog.i(TAG, "目标文件: ${targetFile.name}, 完整性校验: ${if (spec.enabled) "开启" else "关闭"}")
        downloadJob = coroutineScope.launch(Dispatchers.IO) {
            downloadFile(url, targetFile)
        }
    }

    fun cancelDownload() {
        isCancelled = true
        activeCall?.cancel()
        activeCall = null
        downloadJob?.cancel()
        _progress.value = DownloadProgress(state = DownloadState.IDLE)
        AppLog.w(TAG, "下载任务已取消")
    }

    private fun normalizeUrl(url: String): String = NetworkUtil.normalizeUrl(url)

    private suspend fun downloadFile(url: String, targetFile: File, allowRetry: Boolean = true) {
        var response: Response? = null
        try {
            _progress.value = DownloadProgress(state = DownloadState.DOWNLOADING)

            val actualUrl = normalizeUrl(url)
            if (actualUrl != url) {
                AppLog.i(TAG, "URL 协议修正: HTTP( dn.qpyou.cn 不支持 HTTPS)")
            }

            val spec = verificationSpec
            val prevMeta = readResumeMeta(targetFile)
            val canResume = targetFile.exists() && targetFile.length() > 0 &&
                prevMeta != null && prevMeta.url == actualUrl &&
                (spec.fileSize <= 0 || (targetFile.length() <= spec.fileSize && prevMeta.expectedSize == spec.fileSize))

            if (!canResume && targetFile.exists()) {
                AppLog.i(TAG, "本地缓存与当前版本/来源不匹配，删除旧文件重新下载")
                targetFile.delete()
                deleteResumeMeta(targetFile)
            }

            var downloadedBytes = if (canResume) targetFile.length() else 0L
            val requestBuilder = Request.Builder()
                .url(actualUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")

            if (downloadedBytes > 0L) {
                requestBuilder.header("Range", "bytes=$downloadedBytes-")
                // 服务器上 APK 更新时返回 200（而非 206），避免新旧数据拼接成坏包
                val ifRange = prevMeta?.etag?.takeIf { it.isNotEmpty() }
                    ?: prevMeta?.lastModified?.takeIf { it.isNotEmpty() }
                if (!ifRange.isNullOrEmpty()) {
                    requestBuilder.header("If-Range", ifRange)
                }
                AppLog.i(TAG, "断点续传: 已有 ${downloadedBytes / 1024} KB，从断点继续")
            }

            val call = client.newCall(requestBuilder.build())
            activeCall = call
            response = call.execute()
            val currentResponse = response

            val responseCode = currentResponse.code
            val totalBytes: Long

            when {
                responseCode == 200 -> {
                    totalBytes = currentResponse.body?.contentLength() ?: -1L
                    downloadedBytes = 0L
                    if (targetFile.exists()) targetFile.delete()
                    deleteResumeMeta(targetFile)
                    AppLog.i(TAG, "服务器响应 200，全新下载，总大小: ${formatSize(totalBytes)}")
                }
                responseCode == 206 -> {
                    val remoteEtag = currentResponse.header("ETag").orEmpty()
                    val remoteLastModified = currentResponse.header("Last-Modified").orEmpty()
                    val metaChanged = prevMeta != null &&
                        ((remoteEtag.isNotEmpty() && prevMeta.etag.isNotEmpty() && remoteEtag != prevMeta.etag) ||
                         (remoteLastModified.isNotEmpty() && prevMeta.lastModified.isNotEmpty() && remoteLastModified != prevMeta.lastModified))
                    if (metaChanged) {
                        AppLog.w(TAG, "续传期间服务器资源已变更，丢弃旧分片重新下载")
                        response.close()
                        response = null
                        targetFile.delete()
                        deleteResumeMeta(targetFile)
                        if (allowRetry) {
                            downloadFile(url, targetFile, allowRetry = false)
                        }
                        return
                    }
                    val remainingBytes = currentResponse.body?.contentLength() ?: -1L
                    totalBytes = if (remainingBytes > 0) downloadedBytes + remainingBytes else -1L
                    AppLog.i(TAG, "服务器响应 206，续传成功，剩余: ${formatSize(remainingBytes)}")
                }
                else -> {
                    _progress.value = DownloadProgress(
                        state = DownloadState.FAILED,
                        filePath = targetFile.absolutePath
                    )
                    AppLog.e(TAG, "下载失败: HTTP $responseCode, URL: $actualUrl")
                    return
                }
            }

            val finalUrl = currentResponse.request.url.toString()
            AppLog.i(TAG, "下载源: $finalUrl")

            val body = currentResponse.body
            if (body == null) {
                _progress.value = DownloadProgress(
                    state = DownloadState.FAILED,
                    filePath = targetFile.absolutePath
                )
                AppLog.e(TAG, "下载失败: 响应 body 为空")
                return
            }

            val speedTracker = SpeedTracker(downloadedBytes)
            var lastEmitTime = System.currentTimeMillis()
            body.byteStream().use { input ->
                FileOutputStream(targetFile, downloadedBytes > 0L).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var bytesRead: Int
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        if (isCancelled || !currentCoroutineContext().isActive) {
                            _progress.value = DownloadProgress(state = DownloadState.IDLE)
                            AppLog.w(TAG, "下载已取消")
                            return
                        }

                        output.write(buffer, 0, bytesRead)
                        downloadedBytes += bytesRead

                        val now = System.currentTimeMillis()
                        speedTracker.update(downloadedBytes, now)

                        // 节流进度更新，避免每 8KB 触发一次 StateFlow 刷新
                        if (now - lastEmitTime >= PROGRESS_EMIT_INTERVAL) {
                            lastEmitTime = now
                            _progress.value = DownloadProgress(
                                state = DownloadState.DOWNLOADING,
                                downloadedBytes = downloadedBytes,
                                totalBytes = totalBytes,
                                speed = speedTracker.bytesPerSecond,
                                filePath = targetFile.absolutePath
                            )
                        }
                    }
                }
            }

            if (!isCancelled) {
                val fileSize = targetFile.length()
                if (fileSize == 0L) {
                    AppLog.e(TAG, "下载失败: 文件大小为 0")
                    _progress.value = DownloadProgress(
                        state = DownloadState.FAILED,
                        filePath = targetFile.absolutePath
                    )
                    targetFile.delete()
                    return
                }

                AppLog.section(TAG, "下载完成")
                AppLog.i(TAG, "文件: ${targetFile.name}, 大小: ${formatSize(fileSize)}")
                writeResumeMeta(
                    targetFile,
                    ResumeMeta(
                        url = actualUrl,
                        etag = currentResponse.header("ETag").orEmpty(),
                        lastModified = currentResponse.header("Last-Modified").orEmpty(),
                        expectedSize = verificationSpec.fileSize
                    )
                )
                // 校验在当前 IO 协程内同步完成，不依赖 Activity/ViewModel 存活
                val verified = verifyDownloadedFile(targetFile)
                if (!verified) {
                    targetFile.delete()
                    deleteResumeMeta(targetFile)
                }
                _progress.value = DownloadProgress(
                    state = if (verified) DownloadState.VERIFIED else DownloadState.VERIFY_FAILED,
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    speed = 0,
                    filePath = targetFile.absolutePath
                )
                AppLog.i(TAG, "校验结果: ${if (verified) "✓ 通过" else "✗ 失败"}")
            }

        } catch (e: CancellationException) {
            _progress.value = DownloadProgress(state = DownloadState.IDLE)
            AppLog.w(TAG, "下载被协程取消")
        } catch (e: Exception) {
            AppLog.e(TAG, "下载异常: ${e.message}")
            // 直连 GitHub 资源域名在部分网络下会被限速/污染，自动切换可用镜像
            if (allowRetry && !isCancelled) {
                for (fallback in NetworkUtil.fallbackUrls(url)) {
                    if (isCancelled) break
                    AppLog.w(TAG, "切换备用下载镜像: ${fallback.substringBefore("/https://")}")
                    targetFile.delete()
                    deleteResumeMeta(targetFile)
                    downloadFile(fallback, targetFile, allowRetry = false)
                    val state = _progress.value.state
                    if (state == DownloadState.VERIFIED || state == DownloadState.IDLE) return
                }
            }
            if (targetFile.exists() && targetFile.length() == 0L) {
                targetFile.delete()
            }
            _progress.value = DownloadProgress(
                state = DownloadState.FAILED,
                filePath = targetFile.absolutePath
            )
        } finally {
            response?.close()
            activeCall = null
        }
    }

    /** 在调用方已处于 Dispatchers.IO 的下载协程中执行，避免阻塞主线程 */
    private fun verifyDownloadedFile(file: File): Boolean {
        val spec = verificationSpec
        if (!spec.enabled) {
            AppLog.i(TAG, "完整性校验已关闭，跳过")
            return true
        }
        AppLog.section(TAG, "文件校验")
        AppLog.i(TAG, "文件: ${file.name}, 大小: ${FileUtil.formatFileSize(file.length())}")
        var verified = true
        try {
            if (spec.fileSize > 0) {
                val sizeMatch = ChecksumUtil.verifyFileSize(file, spec.fileSize)
                AppLog.i(TAG, "大小校验: 期望=${spec.fileSize}, 实际=${file.length()}, 结果=${if (sizeMatch) "通过" else "不匹配"}")
                if (!sizeMatch) verified = false
            }
            if (verified && spec.md5.isNotEmpty()) {
                val md5Match = ChecksumUtil.verifyMd5(file, spec.md5)
                AppLog.i(TAG, "MD5 校验: ${if (md5Match) "通过" else "不匹配"}")
                if (!md5Match) verified = false
            }
            if (verified && spec.sha256.isNotEmpty()) {
                val sha256Match = ChecksumUtil.verifySha256(file, spec.sha256)
                AppLog.i(TAG, "SHA256 校验: ${if (sha256Match) "通过" else "不匹配"}")
                if (!sha256Match) verified = false
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "校验异常: ${e.message}")
            verified = false
        }
        return verified
    }

    fun reset() {
        cancelDownload()
        _progress.value = DownloadProgress()
    }

    private data class ResumeMeta(
        val url: String,
        val etag: String,
        val lastModified: String,
        val expectedSize: Long
    )

    private fun resumeMetaFile(targetFile: File): File =
        File(targetFile.parentFile, "${targetFile.name}.resume")

    private fun readResumeMeta(targetFile: File): ResumeMeta? {
        val file = resumeMetaFile(targetFile)
        if (!file.exists()) return null
        return try {
            val lines = file.readLines()
            if (lines.size < 4) return null
            ResumeMeta(lines[0], lines[1], lines[2], lines[3].toLongOrNull() ?: 0L)
        } catch (e: Exception) {
            AppLog.w(TAG, "读取续传元数据失败: ${e.message}")
            null
        }
    }

    private fun writeResumeMeta(targetFile: File, meta: ResumeMeta) {
        try {
            resumeMetaFile(targetFile).writeText(
                listOf(meta.url, meta.etag, meta.lastModified, meta.expectedSize.toString())
                    .joinToString("\n")
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "写入续传元数据失败: ${e.message}")
        }
    }

    private fun deleteResumeMeta(targetFile: File) {
        resumeMetaFile(targetFile).delete()
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "未知"
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) "${"%.2f".format(mb / 1024)} GB" else "${"%.1f".format(mb)} MB"
    }

    private class SpeedTracker(initialBytes: Long) {
        private var lastBytes = initialBytes
        private var lastTime = System.currentTimeMillis()
        var bytesPerSecond: Long = 0L
            private set

        fun update(totalBytes: Long, now: Long) {
            val elapsed = now - lastTime
            if (elapsed < SPEED_SAMPLE_INTERVAL) return
            bytesPerSecond = (totalBytes - lastBytes) * 1000 / elapsed
            lastBytes = totalBytes
            lastTime = now
        }
    }
}
