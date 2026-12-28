package com.swupdater.util

import android.app.Activity
import android.app.WallpaperManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import com.swupdater.R
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import com.google.android.material.color.utilities.Hct
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Material You 动态取色管理器
 *
 * - Android 12+（API 31+）且系统支持壁纸取色：直接使用官方 DynamicColors，
 *   实时跟随系统壁纸的 WallpaperColors（含深色/浅色与对比度）。
 * - Android 12 以下（含本机 Android 8.1）：从系统壁纸位图提取主色，
 *   通过 HCT 色相映射到预先用 Material HCT / SchemeTonalSpot 生成的
 *   12 色相 × 明暗完整 M3 Expressive 主题，同样实现「跟随壁纸换色」。
 */
object DynamicColorManager {

    private const val PREFS = "dynamic_color_prefs"
    private const val KEY_ENABLED = "dynamic_enabled"
    private const val KEY_DARK_MODE = "dark_mode"
    private const val KEY_SEED_COLOR = "seed_color"
    private const val KEY_WALLPAPER_SIGNATURE = "wallpaper_signature"

    const val DARK_SYSTEM = 0
    const val DARK_LIGHT = 1
    const val DARK_DARK = 2

    private val DEFAULT_SEED = Color.parseColor("#FF6750A4")

    private val appliedThemeRes = java.util.Collections.synchronizedMap(
        HashMap<String, Int>()
    )

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getDarkMode(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_DARK_MODE, DARK_SYSTEM)
    }

    fun setDarkMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_DARK_MODE, mode).apply()
    }

    fun isNativeDynamicAvailable(): Boolean {
        return try {
            DynamicColors.isDynamicColorAvailable()
        } catch (_: Throwable) {
            false
        }
    }

    fun isDarkTheme(context: Context): Boolean {
        return when (getDarkMode(context)) {
            DARK_LIGHT -> false
            DARK_DARK -> true
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }

    /** 上次保存的取色种子 */
    fun getSeedColor(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_SEED_COLOR, DEFAULT_SEED)
    }

    /**
     * 计算当前应使用的主题资源 ID；供 ThemeManager 与设置页预览共用
     */
    fun resolveThemeRes(context: Context): Int {
        val dark = isDarkTheme(context)
        if (!isEnabled(context)) {
            return ThemeManager.resolveStaticThemeRes(context, dark)
        }
        if (isNativeDynamicAvailable()) {
            return if (dark) R.style.Theme_SWUpdater_Dynamic_Dark else R.style.Theme_SWUpdater_Dynamic_Light
        }
        val seed = getOrExtractSeed(context)
        val hue = hueBucketOf(seed)
        val suffix = if (dark) "Dark" else "Light"
        return context.resources.getIdentifier(
            "Theme.SWUpdater.DynHue$hue.$suffix",
            "style",
            context.packageName
        ).let { if (it != 0) it else R.style.Theme_SWUpdater }
    }

    /**
     * 在 Activity onCreate 的 setContentView 之前调用。
     * 返回主题是否相对上一次发生变化（变化时调用方应 recreate 以刷新全局颜色）。
     */
    fun applyToActivity(activity: Activity): Boolean {
        val themeRes = resolveThemeRes(activity)
        // 先设置基础主题，再叠加系统原生动态色（API 31+）
        if (isEnabled(activity) && isNativeDynamicAvailable()) {
            try {
                DynamicColors.applyToActivityIfAvailable(
                    activity,
                    DynamicColorsOptions.Builder()
                        .setPrecondition { _, _ -> true }
                        .build()
                )
            } catch (e: Throwable) {
                AppLog.w("DynamicColor", "系统动态色叠加失败，回退主题: ${e.message}")
                activity.setTheme(themeRes)
            }
        } else {
            activity.setTheme(themeRes)
        }

        val key = activity.javaClass.name
        val previous = appliedThemeRes.put(key, themeRes)
        return previous != null && previous != themeRes
    }

    /** 首次或壁纸变化时提取壁纸主色并缓存 */
    private fun getOrExtractSeed(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val signature = wallpaperSignature(context)
        val savedSignature = prefs.getString(KEY_WALLPAPER_SIGNATURE, null)
        val savedColor = prefs.getInt(KEY_SEED_COLOR, 0)
        if (signature != null && signature == savedSignature && savedColor != 0) {
            return savedColor
        }
        val seed = extractWallpaperSeed(context)
        prefs.edit()
            .putString(KEY_WALLPAPER_SIGNATURE, signature)
            .putInt(KEY_SEED_COLOR, seed)
            .apply()
        return seed
    }

    /** 手动点击「重新取色」时强制重算壁纸主色 */
    fun refreshSeed(context: Context): Int {
        val seed = extractWallpaperSeed(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WALLPAPER_SIGNATURE, wallpaperSignature(context))
            .putInt(KEY_SEED_COLOR, seed)
            .apply()
        return seed
    }

    /** 取色结果描述，供设置页展示 */
    fun describeSeed(context: Context): String {
        val seed = getOrExtractSeed(context)
        val hue = hueBucketOf(seed)
        val source = if (isNativeDynamicAvailable()) "系统壁纸动态色" else "壁纸主色提取"
        return "$source · 色相 $hue° · #${String.format("%06X", seed and 0xFFFFFF)}"
    }

    private fun wallpaperSignature(context: Context): String? {
        return try {
            val drawable = WallpaperManager.getInstance(context).drawable ?: return null
            val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: return null
            val small = Bitmap.createScaledBitmap(bitmap, 8, 8, false)
            val sb = StringBuilder()
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val c = small.getPixel(x, y)
                    sb.append((c ushr 16) and 0xFF).append(',')
                }
            }
            if (small != bitmap) small.recycle()
            sb.toString()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从壁纸采样像素中挑选高饱和、亮度适中的主色（类似 Palette 的 Vibrant 筛选），
     * 避免取到大面积黑白背景导致动态主题灰暗无特色。
     */
    private fun extractWallpaperSeed(context: Context): Int {
        return try {
            val drawable = WallpaperManager.getInstance(context).drawable ?: return DEFAULT_SEED
            val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: return DEFAULT_SEED
            val sample = Bitmap.createScaledBitmap(bitmap, 64, 64, false)
            val buckets = HashMap<Int, Int>()
            var bestColor = DEFAULT_SEED
            var bestScore = -1.0
            for (y in 0 until 64 step 2) {
                for (x in 0 until 64 step 2) {
                    val argb = sample.getPixel(x, y)
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    val hsv = FloatArray(3)
                    Color.RGBToHSV(r, g, b, hsv)
                    val saturation = hsv[1]
                    val value = hsv[2]
                    if (saturation < 0.18f || value < 0.15f) continue
                    val hueBucket = ((hsv[0] * 360f) / 30f).roundToInt() * 30 % 360
                    val bucketKey = (hueBucket shl 16) or ((saturation * 100).toInt() shl 8) or (value * 100).toInt()
                    buckets[bucketKey] = (buckets[bucketKey] ?: 0) + 1
                    val score = saturation * saturation * (1.0 - abs(value - 0.6)) + 0.002 * (buckets[bucketKey] ?: 1)
                    if (score > bestScore) {
                        bestScore = score
                        bestColor = argb
                    }
                }
            }
            // 用出现频次最高的色相桶做 HCT 标准化，保证主题色稳定且明度合适
            val dominantHue = buckets.entries.maxByOrNull { it.value }?.key?.ushr(16) ?: hueBucketOf(bestColor)
            val hct = Hct.from(dominantHue.toDouble(), 48.0, 50.0)
            val result = hct.toInt()
            if (sample != bitmap) sample.recycle()
            if (result == 0) DEFAULT_SEED else result
        } catch (e: Throwable) {
            AppLog.w("DynamicColor", "壁纸取色失败: ${e.message}")
            DEFAULT_SEED
        }
    }

    /** 将任意 ARGB 映射到最近的 30° 色相桶（0..330） */
    fun hueBucketOf(argb: Int): Int {
        val hue = try {
            Hct.fromInt(argb).hue
        } catch (_: Throwable) {
            val hsv = FloatArray(3)
            Color.RGBToHSV((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF, hsv)
            (hsv[0] * 360f).toDouble()
        }
        return ((hue / 30.0).roundToInt() * 30 + 360) % 360
    }
}
