package com.swupdater.capture

/**
 * 抓取数据缓冲区：限制内存占用并按 LRU 淘汰最旧的非关键命令。
 *
 * 游戏登录包（HubUserLogin）本身可达数 MB，加上大量活动/统计接口，长时间抓取
 * 若无限制地累积会让前台服务逼近堆上限。这里用 32MB（pretty JSON 估算）作预算，
 * 并始终保留 sw-exporter / SWOP 所需的关键命令。
 */
internal class CaptureBuffer(
    private val maxBytes: Int = DEFAULT_MAX_BYTES
) {
    private data class Entry(val value: Any?, val size: Int)

    private val entries = LinkedHashMap<String, Entry>()
    private var currentBytes = 0
    private var changeVersion = 0

    @Synchronized
    fun put(command: String, value: Map<String, Any?>): Boolean {
        val size = CaptureRepository.estimateBytes(value)
        if (size > maxBytes) return false

        val old = entries.remove(command)
        if (old != null) currentBytes -= old.size
        entries[command] = Entry(value, size)
        currentBytes += size

        val iterator = entries.iterator()
        while (currentBytes > maxBytes && iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key in CRITICAL_COMMANDS) continue
            iterator.remove()
            currentBytes -= entry.value.size
        }
        // 即使所有条目都是关键命令且超预算，也不回收这些数据，避免账号资料缺失
        changeVersion++
        return true
    }

    @Synchronized
    fun snapshot(): Map<String, Any?> = entries.mapValues { it.value.value }

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    fun version(): Int = changeVersion

    companion object {
        const val DEFAULT_MAX_BYTES = 32 * 1024 * 1024

        /** 与 sw-exporter / SWOP 直接相关的命令，任何情况下都不淘汰 */
        val CRITICAL_COMMANDS = setOf(
            "HubUserLogin",
            "HubUnitList",
            "HubUserRunes",
            "HubGetRuneList",
            "HubGetArtifactList",
            "Summon",
            "BattleDungeonResult",
            "BattleDungeonResult_V2"
        )
    }
}
