package com.swupdater.capture.handler

import com.swupdater.capture.GameCommandHandler

/**
 * 国服 9.x 的 HubUserLogin 把 wizard_info、unit_list、runes、artifacts、relics
 * 等全部账号数据放在同一个响应中。保留原始字段以兼容 sw-exporter / swop 等工具，
 * 同时补充 camelCase 别名与数量统计供界面展示。
 */
class LoginHandler : GameCommandHandler {

    override fun handle(data: Map<String, Any?>): Map<String, Any?> {
        val result = data.toMutableMap()
        val wizardInfo = data["wizard_info"] as? Map<String, Any?>

        fun addAlias(camel: String, vararg snakes: String, fromWizardInfo: Boolean = false) {
            if (result[camel] != null) return
            val source = if (fromWizardInfo) wizardInfo else data
            for (snake in snakes) {
                val value = source?.get(snake)
                if (value != null) {
                    result[camel] = value
                    return
                }
            }
        }

        addAlias("wizardId", "wizard_id")
        addAlias("wizardName", "wizard_name", fromWizardInfo = true)
        addAlias("wizardLevel", "wizard_level", fromWizardInfo = true)
        addAlias("wizardMug", "wizard_mug", fromWizardInfo = true)
        addAlias("mana", "wizard_mana", "mana", fromWizardInfo = true)
        addAlias("crystal", "wizard_crystal", "crystal", fromWizardInfo = true)
        addAlias("socialPoint", "social_point", fromWizardInfo = true)
        addAlias("guildId", "guild_id", fromWizardInfo = true)
        addAlias("vipLevel", "vip_level", fromWizardInfo = true)
        addAlias("energy", "wizard_energy", "energy", fromWizardInfo = true)
        addAlias("arenaScore", "arena_score", fromWizardInfo = true)

        result["unitCount"] = listSize(data, "unit_list")
        result["runeCount"] = listSize(data, "runes", "rune_list")
        result["artifactCount"] = listSize(data, "artifacts", "artifact_list")
        result["relicCount"] = listSize(data, "relics")

        return result
    }

    private fun listSize(data: Map<String, Any?>, vararg keys: String): Int {
        for (key in keys) {
            val list = data[key] as? List<*> ?: continue
            if (list.isNotEmpty()) return list.size
        }
        return 0
    }
}
