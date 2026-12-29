package com.swupdater.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 资源静态回归：拦截主题/样式中的自引用或循环属性引用。
 *
 * 背景：v2.9.0 的 `ThemeOverlay.SWUpdater.Dialog` 曾写
 * `<item name="colorOnSurface">?attr/colorOnSurface</item>`，
 * 在 API 27 上触发 "Too many attribute references"，导致更新弹窗膨胀 TextView 崩溃，
 * 表现为「检查更新失败」。这类问题编译期不报错，只能靠静态扫描或真机弹窗用例拦截。
 */
class ThemeResourceTest {

    @Test
    fun valuesResourcesHaveNoSelfReferencingAttributes() {
        val files = valuesXmlFiles()
        assertTrue("未找到 res/values XML 资源", files.isNotEmpty())
        val problems = mutableListOf<String>()
        for (file in files) {
            problems += findAttributeCycles(file.readText(Charsets.UTF_8))
                .map { "${file.name}: $it" }
        }
        assertTrue("发现主题/样式属性循环引用:\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun dialogThemeDoesNotOverrideColorOnSurface() {
        val themes = valuesXmlFiles().firstOrNull { it.name == "themes.xml" }
        assertTrue("未找到 themes.xml", themes != null)
        val text = themes!!.readText(Charsets.UTF_8)
        val dialogBlock = Regex(
            """<style\s+name="ThemeOverlay\.SWUpdater\.Dialog"[\s\S]*?</style>"""
        ).find(text)?.value
        assertTrue("themes.xml 缺少 ThemeOverlay.SWUpdater.Dialog", dialogBlock != null)
        assertTrue(
            "ThemeOverlay.SWUpdater.Dialog 不应覆盖 colorOnSurface（旧版自引用会导致更新弹窗崩溃）",
            !dialogBlock!!.contains("""name="colorOnSurface"""")
        )
    }

    @Test
    fun cycleDetectorCatchesLegacySelfReference() {
        // 还原 v2.9.0 的缺陷写法，确认扫描器确实能报出来
        val legacy = """
            <resources>
                <style name="ThemeOverlay.SWUpdater.Dialog" parent="ThemeOverlay.Material3Expressive.MaterialAlertDialog">
                    <item name="colorSurface">?attr/colorSurfaceContainerHigh</item>
                    <item name="colorOnSurface">?attr/colorOnSurface</item>
                </style>
            </resources>
        """.trimIndent()
        val cycles = findAttributeCycles(legacy)
        assertTrue("扫描器未能识别旧版自引用缺陷", cycles.any { "colorOnSurface" in it })

        val indirect = """
            <resources>
                <style name="Broken">
                    <item name="colorA">?attr/colorB</item>
                    <item name="colorB">?colorA</item>
                </style>
            </resources>
        """.trimIndent()
        assertTrue("扫描器未能识别间接循环引用", findAttributeCycles(indirect).isNotEmpty())

        val fine = """
            <resources>
                <style name="Fine">
                    <item name="colorSurface">?attr/colorSurfaceContainerHigh</item>
                    <item name="android:textColor">?attr/colorOnSurface</item>
                </style>
            </resources>
        """.trimIndent()
        assertTrue("正常引用被误报", findAttributeCycles(fine).isEmpty())
    }

    private fun valuesXmlFiles(): List<File> {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res")
        )
        val resDir = candidates.firstOrNull { it.isDirectory }
            ?: error("工作目录下未找到 src/main/res: ${File(".").absolutePath}")
        return resDir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.flatMap { dir -> dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.toList().orEmpty() }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun findAttributeCycles(xml: String): List<String> {
        val factory = DocumentBuilderFactory.newInstance()
        val doc = factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
        val styles = doc.getElementsByTagName("style")
        val problems = mutableListOf<String>()
        for (i in 0 until styles.length) {
            val style = styles.item(i) as org.w3c.dom.Element
            val styleName = style.getAttribute("name")
            val edges = mutableMapOf<String, String>()
            val items = style.getElementsByTagName("item")
            for (j in 0 until items.length) {
                val item = items.item(j) as org.w3c.dom.Element
                val attrName = item.getAttribute("name")
                val value = item.textContent.trim()
                val m = Regex("""^\?(?:attr/)?([A-Za-z0-9_.]+)$""").matchEntire(value) ?: continue
                val ref = m.groupValues[1]
                if (attrName == ref) {
                    problems += "style $styleName 自引用: $attrName -> ?$value"
                } else {
                    edges[attrName] = ref
                }
            }
            // 在“自身覆盖的属性”范围内寻找环：A -> B -> A
            for (start in edges.keys) {
                val visited = mutableSetOf<String>()
                var cur: String? = start
                val path = mutableListOf<String>()
                while (cur != null && edges.containsKey(cur)) {
                    if (!visited.add(cur)) {
                        if (cur == start) {
                            path += cur
                            problems += "style $styleName 循环引用: " + path.joinToString(" -> ")
                        }
                        break
                    }
                    path += cur
                    cur = edges[cur]
                }
            }
        }
        return problems.distinct()
    }
}
