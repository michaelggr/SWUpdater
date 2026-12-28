package com.swupdater.capture

import com.swupdater.util.AppLog
import com.swupdater.util.RootCommandUtil

object IptablesManager {

    private const val TAG = "IptablesMgr"
    private const val CHAIN_NAME = "SWUPDATER_CAPTURE"
    private const val IP6_CHAIN_NAME = "${CHAIN_NAME}_6"

    @Volatile
    private var rulesApplied = false

    fun setupRedirect(proxyPort: Int = 8080, gameUid: Int? = null): Boolean {
        if (rulesApplied) {
            AppLog.d(TAG, "iptables 规则已存在，跳过")
            return true
        }

        if (gameUid == null) {
            AppLog.e(TAG, "未定位到游戏 UID，拒绝设置全量 HTTPS 重定向以免影响其他应用")
            return false
        }

        // IPv4 规则：先清理历史遗留的链内容与重复 OUTPUT 跳转，再重建规则，
        // 避免上次异常退出残留的规则叠加导致游戏流量被重定向到不存在的端口
        val v4Commands = listOf(
            "iptables -t nat -N $CHAIN_NAME 2>/dev/null || true",
            "iptables -t nat -F $CHAIN_NAME 2>/dev/null || true",
            "while iptables -t nat -D OUTPUT -p tcp -j $CHAIN_NAME 2>/dev/null; do true; done",
            "iptables -t nat -A $CHAIN_NAME -m owner --uid-owner $gameUid -p tcp --dport 443 -j REDIRECT --to-port $proxyPort",
            "iptables -t nat -A OUTPUT -p tcp -j $CHAIN_NAME"
        )
        val (v4Success, v4Output) = RootCommandUtil.executeRootCommands(v4Commands)
        if (!v4Success) {
            AppLog.e(TAG, "iptables IPv4 规则设置失败: $v4Output")
            return false
        }
        AppLog.i(TAG, "iptables IPv4 规则设置成功（仅游戏 UID=$gameUid → 端口 $proxyPort）")

        // IPv6 规则（双栈网络环境下防止 IPv6 流量绕过代理）。
        // 部分旧内核（如 Android 8.1）没有 ip6tables nat 表，IPv6 重定向作为可选增强，
        // 不可用时不能阻断 IPv4 抓包。
        val (hasIp6Nat, _) = RootCommandUtil.executeRootCommand("ip6tables -t nat -L -n >/dev/null 2>&1")
        if (hasIp6Nat) {
            val v6Commands = listOf(
                "ip6tables -t nat -N $IP6_CHAIN_NAME 2>/dev/null || true",
                "ip6tables -t nat -F $IP6_CHAIN_NAME 2>/dev/null || true",
                "while ip6tables -t nat -D OUTPUT -p tcp -j $IP6_CHAIN_NAME 2>/dev/null; do true; done",
                "ip6tables -t nat -A $IP6_CHAIN_NAME -m owner --uid-owner $gameUid -p tcp --dport 443 -j REDIRECT --to-port $proxyPort",
                "ip6tables -t nat -A OUTPUT -p tcp -j $IP6_CHAIN_NAME"
            )
            val (v6Success, v6Output) = RootCommandUtil.executeRootCommands(v6Commands)
            if (v6Success) {
                AppLog.i(TAG, "ip6tables 规则设置成功")
            } else {
                AppLog.w(TAG, "ip6tables 规则设置失败，IPv4 规则仍生效: $v6Output")
            }
        } else {
            AppLog.w(TAG, "当前内核不支持 ip6tables nat 表，跳过 IPv6 流量重定向")
        }

        rulesApplied = true
        return true
    }

    fun cleanupRedirect(): Boolean {
        // 不依赖 rulesApplied 提前返回：历史版本在 IPv6 设置失败时可能留下部分 IPv4 规则，
        // 必须无条件尝试清理，命令全部带容错不会因不存在而失败。
        val commands = listOf(
            // 清理 IPv4 规则（循环删除所有重复的 OUTPUT 跳转）
            "while iptables -t nat -D OUTPUT -p tcp -j $CHAIN_NAME 2>/dev/null; do true; done",
            "iptables -t nat -F $CHAIN_NAME 2>/dev/null || true",
            "iptables -t nat -X $CHAIN_NAME 2>/dev/null || true",
            // 清理 IPv6 规则（无 nat 表的内核上由 2>/dev/null 容错）
            "while ip6tables -t nat -D OUTPUT -p tcp -j $IP6_CHAIN_NAME 2>/dev/null; do true; done",
            "ip6tables -t nat -F $IP6_CHAIN_NAME 2>/dev/null || true",
            "ip6tables -t nat -X $IP6_CHAIN_NAME 2>/dev/null || true"
        )

        val (success, output) = RootCommandUtil.executeRootCommands(commands)
        rulesApplied = false
        if (success) {
            AppLog.i(TAG, "iptables/ip6tables 规则清理成功")
        } else {
            AppLog.e(TAG, "iptables 规则清理失败: $output")
        }
        return success
    }

    fun getGameUid(): Int? {
        for (pkg in com.swupdater.util.AppInfoUtil.POSSIBLE_PACKAGE_NAMES) {
            val (success, output) = RootCommandUtil.executeRootCommand("dumpsys package $pkg | grep userId=")
            if (success && output.contains("userId=")) {
                val uid = output.substringAfter("userId=").trim().substringBefore(" ").toIntOrNull()
                if (uid != null) {
                    AppLog.i(TAG, "游戏 UID: $uid (包名: $pkg)")
                    return uid
                }
            }
        }

        AppLog.w(TAG, "未找到游戏 UID，抓取功能需要精确定位游戏进程")
        return null
    }

    fun isRulesApplied(): Boolean = rulesApplied
}
