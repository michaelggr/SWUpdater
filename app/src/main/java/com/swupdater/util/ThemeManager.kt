package com.swupdater.util

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.swupdater.R

/**
 * 主题管理器
 * - 默认：Material 3 Expressive 动态取色（跟随壁纸，Android 12+ 系统原生，低版本壁纸主色提取）
 * - 经典静态风格：魔灵 / 简洁 / 暗夜 / 樱花
 * - 外观模式：跟随系统 / 浅色 / 深色
 */
object ThemeManager {

    private const val PREFS_NAME = "theme_prefs"
    private const val KEY_THEME_STYLE = "theme_style"

    const val THEME_DYNAMIC = "dynamic"
    const val THEME_GAME = "game"
    const val THEME_SIMPLE = "simple"
    const val THEME_NIGHT = "night"
    const val THEME_SAKURA = "sakura"

    fun getThemeStyle(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_THEME_STYLE, THEME_DYNAMIC) ?: THEME_DYNAMIC
    }

    fun setThemeStyle(context: Context, style: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME_STYLE, style).apply()
    }

    /** 静态主题资源（动态取色关闭时使用） */
    fun resolveStaticThemeRes(context: Context, dark: Boolean): Int {
        return when (getThemeStyle(context)) {
            THEME_SIMPLE -> if (dark) R.style.Theme_SWUpdater_Simple_Dark else R.style.Theme_SWUpdater_Simple_Light
            THEME_NIGHT -> if (dark) R.style.Theme_SWUpdater_Night_Dark else R.style.Theme_SWUpdater_Night_Light
            THEME_SAKURA -> if (dark) R.style.Theme_SWUpdater_Sakura_Dark else R.style.Theme_SWUpdater_Sakura_Light
            THEME_GAME -> if (dark) R.style.Theme_SWUpdater_Magic_Dark else R.style.Theme_SWUpdater_Magic_Light
            else -> if (dark) R.style.Theme_SWUpdater_DynHue30_Dark else R.style.Theme_SWUpdater_DynHue30_Light
        }
    }

    /**
     * 在 Activity 的 onCreate（setContentView 之前）调用。
     * 返回主题是否发生变化，变化时调用方应 recreate 以立即应用新配色。
     */
    fun applyTheme(activity: AppCompatActivity): Boolean {
        return DynamicColorManager.applyToActivity(activity)
    }

    /** 兼容旧调用 */
    fun applyTheme(activity: Activity) {
        DynamicColorManager.applyToActivity(activity)
    }

    fun getThemeDisplayName(style: String): String = when (style) {
        THEME_DYNAMIC -> "动态取色（Material You）"
        THEME_GAME -> "魔灵风格"
        THEME_SIMPLE -> "简洁风格"
        THEME_NIGHT -> "暗夜风格"
        THEME_SAKURA -> "樱花风格"
        else -> "动态取色（Material You）"
    }

    fun getThemeDescription(style: String): String = when (style) {
        THEME_DYNAMIC -> "跟随系统壁纸自动提取主题色"
        THEME_GAME -> "深蓝紫+金色，游戏元素"
        THEME_SIMPLE -> "深灰+蓝色，扁平化"
        THEME_NIGHT -> "纯黑+绿色，OLED 友好"
        THEME_SAKURA -> "深紫红+粉色，柔和温暖"
        else -> "跟随系统壁纸自动提取主题色"
    }

    val THEME_OPTIONS = arrayOf(
        "动态取色（Material You）", "魔灵风格", "简洁风格", "暗夜风格", "樱花风格"
    )

    val THEME_VALUES = arrayOf(
        THEME_DYNAMIC, THEME_GAME, THEME_SIMPLE, THEME_NIGHT, THEME_SAKURA
    )
}
