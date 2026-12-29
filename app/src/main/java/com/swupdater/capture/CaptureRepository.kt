package com.swupdater.capture

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.google.gson.GsonBuilder
import com.swupdater.util.AppLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CaptureRepository {

    private const val TAG = "CaptureRepo"
    private const val CAPTURE_DIR = "capture"
    private const val LEGACY_CAPTURE_DIR = "SWUpdater/capture"

    private val gson = GsonBuilder()
        .setPrettyPrinting()
        .serializeNulls()
        .create()

    internal fun estimateBytes(value: Any?): Int = gson.toJson(value).length

    /**
     * 聚合抓包文件中必须剔除的会话/令牌字段。
     * 注意：sw-exporter 单文件 <昵称>-<wizardId>.json 与用户参考导出文件一致，
     * 保留 session_key；脱敏仅作用于本软件自用的 capture_时间戳.json 聚合文件。
     */
    private val SENSITIVE_KEYS = setOf(
        "session_key", "access_token", "refresh_token", "auth_token",
        "sessionkey", "accesstoken", "refreshtoken"
    )

    /** sw-exporter 单文件仅需剔除的令牌字段（保留 session_key 以对齐参考导出格式） */
    private val EXPORTER_SENSITIVE_KEYS = setOf(
        "access_token", "refresh_token", "auth_token", "accesstoken", "refreshtoken"
    )

    /** 脱敏深拷贝，避免修改 capturedData 中供 sw-exporter 导出的原始 Map */
    internal fun sanitizeValue(value: Any?): Any? = sanitizeValue(value, SENSITIVE_KEYS)

    /** 按指定敏感键集合做深拷贝，用于区分聚合文件与 sw-exporter 单文件的脱敏策略 */
    internal fun sanitizeValue(value: Any?, sensitiveKeys: Set<String>): Any? = when (value) {
        is Map<*, *> -> value.entries
            .filter { (k, _) -> (k as? String)?.lowercase() !in sensitiveKeys }
            .associate { (k, v) -> k to sanitizeValue(v, sensitiveKeys) }
        is List<*> -> value.map { sanitizeValue(it, sensitiveKeys) }
        else -> value
    }

    fun saveCapture(context: Context, data: Map<String, Any?>, fileName: String? = null): File? {
        val captureDir = getCaptureDir(context)
        if (!captureDir.exists()) captureDir.mkdirs()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val file = File(captureDir, fileName ?: "capture_$timestamp.json")

        return try {
            // 输出格式兼容 sw-exporter，方便第三方工具（swop、swarfarm等）使用
            val wrapper = mutableMapOf<String, Any?>(
                "timestamp" to System.currentTimeMillis(),
                "date" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
                "source" to "SWUpdater",
                // sw-exporter 兼容字段
                "installer" to "SWUpdater-Android",
                "version" to getAppVersion(context)
            )
            for ((cmd, payload) in data) {
                wrapper[cmd] = sanitizeValue(payload)
            }

            file.writeText(gson.toJson(wrapper))
            AppLog.i(TAG, "抓取数据已保存: ${file.absolutePath}")
            file
        } catch (e: Exception) {
            AppLog.e(TAG, "保存抓取数据失败: ${e.message}")
            null
        }
    }

    /**
     * 导出与 sw-exporter 完全一致的单个账号文件：<昵称>-<wizardId>.json
     * 对齐 Xzandro/sw-exporter 的 ProfileExport 插件默认行为：
     * - 仅导出 HubUserLogin 原始 JSON（2 空格缩进）
     * - checkData：缺少 building_list 时拒绝导出
     * - sortData（默认 true）：按游戏内顺序重排 unit_list、怪物符文、背包符文、符文炼金道具
     */
    fun saveSwExporterCapture(context: Context, data: Map<String, Any?>): File? {
        val login = data["HubUserLogin"] as? Map<String, Any?> ?: return null
        val wizardId = (login["wizard_id"] as? Number)?.toLong()
            ?: (login["wizardId"] as? Number)?.toLong() ?: return null
        val wizardInfo = login["wizard_info"] as? Map<String, Any?>
        val wizardName = (wizardInfo?.get("wizard_name") as? String)
            ?: (login["wizard_name"] as? String) ?: "unknown"

        // 与上游 checkData 一致：缺少 building_list 时不生成文件
        if (!login.containsKey("building_list") || login["building_list"] == null) {
            AppLog.w(TAG, "sw-exporter 跳过导出：HubUserLogin 缺少 building_list")
            return null
        }

        // 与用户提供的 sw-exporter 参考文件保持一致：保留 session_key 等原始字段，
        // 只剔除本软件派生键与明确的非参考令牌字段。
        @Suppress("UNCHECKED_CAST")
        val raw = (sanitizeValue(login, EXPORTER_SENSITIVE_KEYS) as? Map<*, *>)
            ?.filterKeys { (it as? String) !in DERIVED_KEYS } as? Map<String, Any?> ?: emptyMap()
        val sorted = sortUserData(raw)
        val safeName = wizardName.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim('.', ' ')
        val fileName = "$safeName-$wizardId.json"
        val file = File(getCaptureDir(context), fileName)

        return try {
            val captureDir = file.parentFile
            if (captureDir != null && !captureDir.exists()) captureDir.mkdirs()
            file.writeText(gson.toJson(sorted))
            AppLog.i(TAG, "sw-exporter 格式已保存: ${file.absolutePath}")
            file
        } catch (e: Exception) {
            AppLog.e(TAG, "保存 sw-exporter 格式失败: ${e.message}")
            null
        }
    }

    /**
     * 复现 sw-exporter ProfileExport.sortUserData 的排序规则（sortData 默认 true）。
     */
    internal fun sortUserData(src: Map<String, Any?>): Map<String, Any?> {
        val data = LinkedHashMap<String, Any?>(src)
        val buildingList = data["building_list"] as? List<*> ?: return data

        // 仓库建筑 building_master_id == 25
        var storageId: Any? = null
        for (b in buildingList) {
            val bm = (b as? Map<*, *>)?.get("building_master_id") as? Number ?: continue
            if (bm.toLong() == 25L) storageId = (b as Map<*, *>)["building_id"]
        }
        val storageIdNum = num(storageId)

        // 魔灵：仓库中的排最后，其余按星级降序、等级降序、属性升序、unit_id 升序
        asValueList(data["unit_list"])?.let { source ->
            val units = source.toMutableList()
            units.sortWith { a, b ->
                val ma = a as? Map<*, *>
                val mb = b as? Map<*, *>
                if (ma == null || mb == null) return@sortWith 0
                val aStorage = if (num(ma["building_id"]) == storageIdNum) 1 else 0
                val bStorage = if (num(mb["building_id"]) == storageIdNum) 1 else 0
                cmpJsArrays(
                    listOf(
                        jsCmp(aStorage, bStorage),
                        -jsCmp(num(ma["class"]), num(mb["class"])),
                        -jsCmp(num(ma["unit_level"]), num(mb["unit_level"])),
                        jsCmp(num(ma["attribute"]), num(mb["attribute"])),
                        jsCmp(num(ma["unit_id"]), num(mb["unit_id"]))
                    ),
                    listOf(
                        jsCmp(bStorage, aStorage),
                        -jsCmp(num(mb["class"]), num(ma["class"])),
                        -jsCmp(num(mb["unit_level"]), num(ma["unit_level"])),
                        jsCmp(num(mb["attribute"]), num(ma["attribute"])),
                        jsCmp(num(mb["unit_id"]), num(ma["unit_id"]))
                    )
                )
            }
            for (m in units) {
                if (m !is MutableMap<*, *>) continue
                val monsterRunes = asValueList(m["runes"]) ?: continue
                val sortedRunes = monsterRunes.toMutableList()
                sortedRunes.sortWith { a, b ->
                    val sa = num((a as? Map<*, *>)?.get("slot_no"))
                    val sb = num((b as? Map<*, *>)?.get("slot_no"))
                    cmpJsArrays(listOf(jsCmp(sa, sb)), listOf(jsCmp(sb, sa)))
                }
                @Suppress("UNCHECKED_CAST")
                (m as MutableMap<String, Any?>)["runes"] = sortedRunes
            }
            data["unit_list"] = units
        }

        // 背包符文：若服务端返回对象则转为数组，按 set_id、slot_no 升序
        asValueList(data["runes"])?.let { source ->
            val runes = source.toMutableList()
            runes.sortWith { a, b ->
                val ma = a as? Map<*, *>
                val mb = b as? Map<*, *>
                val aSet = num(ma?.get("set_id"))
                val bSet = num(mb?.get("set_id"))
                val aSlot = num(ma?.get("slot_no"))
                val bSlot = num(mb?.get("slot_no"))
                cmpJsArrays(
                    listOf(jsCmp(aSet, bSet), jsCmp(aSlot, bSlot)),
                    listOf(jsCmp(bSet, aSet), jsCmp(bSlot, aSlot))
                )
            }
            data["runes"] = runes
        }

        // 符文炼金道具：按 craft_type、craft_item_id 升序
        asValueList(data["rune_craft_item_list"])?.let { source ->
            val crafts = source.toMutableList()
            crafts.sortWith { a, b ->
                val ma = a as? Map<*, *>
                val mb = b as? Map<*, *>
                val aType = num(ma?.get("craft_type"))
                val bType = num(mb?.get("craft_type"))
                val aId = num(ma?.get("craft_item_id"))
                val bId = num(mb?.get("craft_item_id"))
                cmpJsArrays(
                    listOf(jsCmp(aType, bType), jsCmp(aId, bId)),
                    listOf(jsCmp(bType, aType), jsCmp(bId, aId))
                )
            }
            data["rune_craft_item_list"] = crafts
        }

        return data
    }

    private fun asValueList(value: Any?): List<*>? = when (value) {
        is List<*> -> value
        is Map<*, *> -> value.values.toList()
        else -> null
    }

    private fun num(value: Any?): Double? = (value as? Number)?.toDouble()

    private fun jsCmp(a: Int, b: Int): Int = when {
        a > b -> 1
        a < b -> -1
        else -> 0
    }

    private fun jsCmp(a: Double?, b: Double?): Int {
        if (a == null || b == null) return 0
        return when {
            a > b -> 1
            a < b -> -1
            else -> 0
        }
    }

    // JS 数组关系比较会先 toString()（逗号拼接），此处按同样规则比较
    private fun cmpJsArrays(a: List<Int>, b: List<Int>): Int {
        val sa = a.joinToString(",")
        val sb = b.joinToString(",")
        return when {
            sa > sb -> 1
            sa < sb -> -1
            else -> 0
        }
    }

    private val DERIVED_KEYS = setOf(
        "wizardId", "wizardName", "wizardLevel", "wizardMug", "mana", "crystal",
        "socialPoint", "guildId", "vipLevel", "energy", "arenaScore",
        "unitCount", "runeCount", "artifactCount", "relicCount"
    )

    /**
     * 列出 sw-exporter 单文件导出历史（<昵称>-<wizardId>.json），按修改时间倒序。
     * 与聚合抓包文件 capture_*.json 分开，便于用户直接查看和分享。
     */
    fun getExportFiles(context: Context): List<ExportFileRecord> {
        val dir = getCaptureDir(context)
        if (!dir.exists()) return emptyList()
        val pattern = Regex("^(.+)-(\\d+)\\.json$")
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith("capture_") && pattern.matches(it.name) }
            ?.mapNotNull { file ->
                val m = pattern.matchEntire(file.name) ?: return@mapNotNull null
                ExportFileRecord(
                    fileName = file.name,
                    filePath = file.absolutePath,
                    timestamp = file.lastModified(),
                    sizeBytes = file.length(),
                    wizardName = m.groupValues[1],
                    wizardId = m.groupValues[2]
                )
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    /** 通过系统分享面板发送导出文件（FileProvider 授权，兼容 Android 7+） */
    fun shareCaptureFile(context: Context, filePath: String): Boolean {
        return try {
            val file = java.io.File(filePath)
            if (!file.exists()) {
                AppLog.w(TAG, "分享文件不存在: $filePath")
                return false
            }
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "分享抓取数据")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            AppLog.i(TAG, "已打开分享: ${file.name}")
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "分享失败: ${e.message}", e)
            false
        }
    }

    fun getCaptureHistory(context: Context): List<CaptureRecord> {
        val captureDir = getCaptureDir(context)
        if (!captureDir.exists()) return emptyList()

        return captureDir.listFiles()
            ?.filter { it.name.startsWith("capture_") && it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { parseRecord(it) }
            ?: emptyList()
    }

    fun getLatestCapture(context: Context): CaptureRecord? {
        return getCaptureHistory(context).firstOrNull()
    }

    fun deleteCapture(context: Context, filePath: String): Boolean {
        return try {
            val file = File(filePath)
            val deleted = file.delete()
            if (deleted) {
                AppLog.i(TAG, "已删除抓取记录: $filePath")
            }
            deleted
        } catch (e: Exception) {
            AppLog.e(TAG, "删除抓取记录失败: ${e.message}")
            false
        }
    }

    fun clearAllCaptures(context: Context): Int {
        val captureDir = getCaptureDir(context)
        if (!captureDir.exists()) return 0

        val files = captureDir.listFiles()
            ?.filter { it.name.startsWith("capture_") && it.name.endsWith(".json") }
            ?: emptyList()

        var count = 0
        for (file in files) {
            if (file.delete()) count++
        }
        AppLog.i(TAG, "已清理 $count 条抓取记录")
        return count
    }

    fun readCaptureFile(file: File): String? {
        return try {
            file.readText()
        } catch (e: Exception) {
            AppLog.e(TAG, "读取抓取文件失败: ${e.message}")
            null
        }
    }

    private fun parseRecord(file: File): CaptureRecord? {
        return try {
            val content = file.readText()
            val json = gson.fromJson(content, Map::class.java) as? Map<String, Any?> ?: return null

            val login = json["HubUserLogin"] as? Map<String, Any?>
            val unitCount = extractCount(json, "HubUnitList", "count") +
                    extractListSize(login, "unit_list")
            val runeCount = extractCount(json, "HubUserRunes", "count") +
                    extractCount(json, "HubGetRuneList", "count") +
                    extractListSize(login, "runes", "rune_list")
            val artifactCount = extractCount(json, "HubGetArtifactList", "count") +
                    extractListSize(login, "artifacts", "artifact_list", "relics")

            CaptureRecord(
                timestamp = file.lastModified(),
                filePath = file.absolutePath,
                fileName = file.name,
                unitCount = unitCount,
                runeCount = runeCount,
                artifactCount = artifactCount
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun extractCount(json: Map<String, Any?>, commandKey: String, countKey: String): Int {
        val commandData = json[commandKey] as? Map<String, Any?> ?: return 0
        return (commandData[countKey] as? Number)?.toInt() ?: 0
    }

    private fun extractListSize(data: Map<String, Any?>?, vararg keys: String): Int {
        if (data == null) return 0
        for (key in keys) {
            val list = data[key] as? List<*> ?: continue
            if (list.isNotEmpty()) return list.size
        }
        return 0
    }

    fun getCaptureDir(context: Context): File {
        val dir = File(FileUtil.getCaptureBaseDir(context), CAPTURE_DIR)
        migrateLegacyCaptures(context, dir)
        return dir
    }

    /** 把旧版重复路径 SWUpdater/SWUpdater/capture 中的历史抓取文件迁移到新目录 */
    private fun migrateLegacyCaptures(context: Context, newDir: File) {
        val legacy = File(FileUtil.getCaptureBaseDir(context), LEGACY_CAPTURE_DIR)
        if (!legacy.exists() || legacy.absolutePath == newDir.absolutePath) return
        val files = legacy.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.isEmpty()) return
        if (!newDir.exists()) newDir.mkdirs()
        for (f in files) {
            val target = File(newDir, f.name)
            if (!target.exists() && f.renameTo(target)) {
                AppLog.i(TAG, "已迁移历史抓取文件: ${f.name}")
            }
        }
    }

    private fun getAppVersion(context: Context): String {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.versionName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
    }

    private object FileUtil {
        fun getCaptureBaseDir(context: Context): File {
            return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val baseDir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                    ?: context.filesDir
                val dir = java.io.File(baseDir, "SWUpdater")
                if (!dir.exists()) dir.mkdirs()
                dir
            } else {
                @Suppress("DEPRECATION")
                val externalDir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                java.io.File(externalDir, "SWUpdater")
            }
        }
    }
}

data class CaptureRecord(
    val timestamp: Long,
    val filePath: String,
    val fileName: String,
    val unitCount: Int,
    val runeCount: Int,
    val artifactCount: Int
)

data class ExportFileRecord(
    val fileName: String,
    val filePath: String,
    val timestamp: Long,
    val sizeBytes: Long,
    val wizardName: String,
    val wizardId: String
)
