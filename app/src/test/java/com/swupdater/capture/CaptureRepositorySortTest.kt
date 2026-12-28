package com.swupdater.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRepositorySortTest {

    @Test
    fun sortUserDataMatchesSwExporterProfileExport() {
        val storageId = 900L
        val raw = mapOf<String, Any?>(
            "building_list" to listOf(
                mapOf("building_id" to 100L, "building_master_id" to 1),
                mapOf("building_id" to storageId, "building_master_id" to 25)
            ),
            "unit_list" to listOf(
                mapOf("unit_id" to 1L, "class" to 3, "unit_level" to 10, "attribute" to 2, "building_id" to 100L,
                    "runes" to mapOf("2" to mapOf("slot_no" to 2), "1" to mapOf("slot_no" to 1))),
                mapOf("unit_id" to 2L, "class" to 5, "unit_level" to 20, "attribute" to 1, "building_id" to 100L,
                    "runes" to listOf(mapOf("slot_no" to 6), mapOf("slot_no" to 4))),
                mapOf("unit_id" to 3L, "class" to 1, "unit_level" to 1, "attribute" to 1, "building_id" to storageId,
                    "runes" to emptyList<Any>()),
                mapOf("unit_id" to 4L, "class" to 5, "unit_level" to 30, "attribute" to 1, "building_id" to 100L,
                    "runes" to emptyList<Any>())
            ),
            "runes" to mapOf(
                "a" to mapOf("set_id" to 2, "slot_no" to 1),
                "b" to mapOf("set_id" to 1, "slot_no" to 5),
                "c" to mapOf("set_id" to 1, "slot_no" to 2)
            ),
            "rune_craft_item_list" to listOf(
                mapOf("craft_type" to 2, "craft_item_id" to 10L),
                mapOf("craft_type" to 1, "craft_item_id" to 30L),
                mapOf("craft_type" to 1, "craft_item_id" to 20L)
            )
        )

        val sorted = CaptureRepository.sortUserData(raw)

        @Suppress("UNCHECKED_CAST")
        val units = sorted["unit_list"] as List<Map<String, Any?>>
        // 与 sw-exporter profile-export.sortUserData 一致：仓库魔灵排在最后，其余按星级/等级降序
        assertEquals(listOf(4L, 2L, 1L, 3L), units.map { it["unit_id"] })
        assertEquals(listOf(1, 2), (units[2]["runes"] as List<Map<String, Any?>>).map { it["slot_no"] })
        @Suppress("UNCHECKED_CAST")
        val secondMonsterRunes = units[1]["runes"] as List<Map<String, Any?>>
        assertEquals(listOf(4, 6), secondMonsterRunes.map { it["slot_no"] })

        @Suppress("UNCHECKED_CAST")
        val runes = sorted["runes"] as List<Map<String, Any?>>
        assertEquals(listOf(1 to 2, 1 to 5, 2 to 1), runes.map { (it["set_id"] as Int) to (it["slot_no"] as Int) })

        @Suppress("UNCHECKED_CAST")
        val crafts = sorted["rune_craft_item_list"] as List<Map<String, Any?>>
        assertEquals(listOf(20L, 30L, 10L), crafts.map { it["craft_item_id"] })
    }

    @Test
    fun sanitizeValueRemovesTokensDeeplyWithoutMutatingSource() {
        val raw = mapOf<String, Any?>(
            "session_key" to "secret",
            "wizard_info" to mapOf("wizard_name" to "test", "access_token" to "tok"),
            "list" to listOf(mapOf("refresh_token" to "rt", "id" to 1))
        )
        @Suppress("UNCHECKED_CAST")
        val clean = CaptureRepository.sanitizeValue(raw) as Map<String, Any?>
        assertFalse(clean.containsKey("session_key"))
        @Suppress("UNCHECKED_CAST")
        val info = clean["wizard_info"] as Map<String, Any?>
        assertEquals("test", info["wizard_name"])
        assertFalse(info.containsKey("access_token"))
        @Suppress("UNCHECKED_CAST")
        val item = (clean["list"] as List<Map<String, Any?>>)[0]
        assertEquals(1, item["id"])
        assertFalse(item.containsKey("refresh_token"))
        // 原始 Map 不受影响，sw-exporter 单文件仍保留 session_key
        assertTrue((raw["wizard_info"] as Map<*, *>).containsKey("access_token"))
        assertEquals("secret", raw["session_key"])
    }

    @Test
    fun isGameDomainExcludesTelemetryAndAllowsApiHosts() {
        assertTrue(CaptureProxyServer.isGameDomain("summonerswar-cn-lb.qpyou.cn"))
        assertTrue(CaptureProxyServer.isGameDomain("dn.qpyou.cn"))
        assertTrue(CaptureProxyServer.isGameDomain("hub.qpyou.cn"))
        assertFalse(CaptureProxyServer.isGameDomain("analytics-ccu.qpyou.cn"))
        assertFalse(CaptureProxyServer.isGameDomain("activeuser.qpyou.cn"))
        assertFalse(CaptureProxyServer.isGameDomain("analytics-log.withhive.com"))
    }
}
