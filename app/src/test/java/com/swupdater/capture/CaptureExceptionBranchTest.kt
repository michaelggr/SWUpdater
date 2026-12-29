package com.swupdater.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.msgpack.core.MessagePack

/**
 * 异常分支与兼容性门禁回归：
 * - Android 系统 CA 版本边界
 * - 导出脱敏策略与参考格式对齐
 * - 解析器对非法/残损/超长帧的容错恢复
 * - 缓冲区单条超预算拒绝
 */
class CaptureExceptionBranchTest {

    @Test
    fun caSdkGateAllowsAndroid7Through13Only() {
        assertFalse(CertificateManager.isSupportedCaSdk(23)) // Android 6.0：用户 CA 已受信任，无需系统注入
        assertTrue(CertificateManager.isSupportedCaSdk(24))  // Android 7.0
        assertTrue(CertificateManager.isSupportedCaSdk(27))  // Android 8.1（真机 1+5）
        assertTrue(CertificateManager.isSupportedCaSdk(33))  // Android 13
        assertFalse(CertificateManager.isSupportedCaSdk(34)) // Android 14：CA 迁移到 APEX
        assertFalse(CertificateManager.isSupportedCaSdk(35)) // Android 15
    }

    @Test
    fun exporterSanitizePreservesSessionKeyAndRemovesOtherTokens() {
        val login = mapOf<String, Any?>(
            "session_key" to "keep-me",
            "access_token" to "drop-me",
            "nested" to listOf(
                mapOf("refresh_token" to "drop-too", "auth_token" to "drop-3", "unit_id" to 42L)
            )
        )

        @Suppress("UNCHECKED_CAST")
        val exporterCopy = CaptureRepository.sanitizeValue(
            login,
            setOf("access_token", "refresh_token", "auth_token")
        ) as Map<String, Any?>
        assertEquals("keep-me", exporterCopy["session_key"])
        assertFalse(exporterCopy.containsKey("access_token"))
        @Suppress("UNCHECKED_CAST")
        val nested = (exporterCopy["nested"] as List<Map<String, Any?>>)[0]
        assertFalse(nested.containsKey("refresh_token"))
        assertFalse(nested.containsKey("auth_token"))
        assertEquals(42L, nested["unit_id"])

        // 聚合文件仍要彻底脱敏（含 session_key）
        @Suppress("UNCHECKED_CAST")
        val aggregateCopy = CaptureRepository.sanitizeValue(login) as Map<String, Any?>
        assertFalse(aggregateCopy.containsKey("session_key"))
        // 深拷贝不能污染原始登录 Map
        assertEquals("keep-me", login["session_key"])
        assertEquals("drop-me", login["access_token"])
    }

    @Test
    fun sortUserDataSurvivesMissingAndMalformedFields() {
        assertEquals(emptyMap<String, Any?>(), CaptureRepository.sortUserData(emptyMap()))

        val partial = mapOf<String, Any?>(
            "building_list" to null,
            "unit_list" to listOf(
                mapOf("unit_id" to 1L),
                null,
                "broken"
            ),
            "runes" to null,
            "rune_craft_item_list" to mapOf("a" to mapOf("craft_type" to 1))
        )
        val sorted = CaptureRepository.sortUserData(partial)
        assertEquals(null, sorted["building_list"])
        assertEquals(3, (sorted["unit_list"] as List<*>).size)
        assertEquals(null, sorted["runes"])
        assertEquals(1, (sorted["rune_craft_item_list"] as Map<*, *>).size)
    }

    @Test
    fun parserIgnoresRandomBytesAndRecoversOnNextValidFrame() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { cmd, _ -> commands.add(cmd) } }

        // 非法超长帧头（0xFFFFFFFF）+ 乱码载荷，应被丢弃后恢复
        parser.processResponse(byteArrayOf(-1, -1, -1, -1, 0x7B, 0x0A), "bad.host")
        parser.processRequest(byteArrayOf(-1, -1, -1, -1, 0x15, 0x03, 0x01), "bad.host")
        assertTrue(commands.isEmpty())

        parser.processResponse(frame("HubUserLogin"), "good.host")
        assertEquals(listOf("HubUserLogin"), commands)
    }

    @Test
    fun parserResynchronizesAfterOversizedFrameHeader() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { cmd, _ -> commands.add(cmd) } }

        // 4 字节长度 = 0x7FFFFFFF，超过 16MB 上限，应重置缓冲
        parser.processResponse(byteArrayOf(0x7F, -1, -1, -1, 0x01, 0x02), "test.host")
        assertTrue(commands.isEmpty())
        parser.processResponse(frame("Summon"), "test.host")
        assertEquals(listOf("Summon"), commands)
    }

    @Test
    fun parserHandlesGzippedJsonResponse() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { cmd, _ -> commands.add(cmd) } }
        val json = """{"command":"HubUnitList","count":2}""".toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(json) }
            out.toByteArray()
        }
        parser.processResponse(httpResponse(gz, gzip = true), "test.host")
        assertEquals(listOf("HubUnitList"), commands)
    }

    @Test
    fun bufferRejectsSingleOversizedPayloadWithoutChangingVersion() {
        val buffer = CaptureBuffer(maxBytes = 64)
        assertTrue(buffer.put("Normal", mapOf("v" to 1)))
        val version = buffer.version()
        assertFalse(buffer.put("TooBig", mapOf("data" to "x".repeat(200))))
        assertEquals(version, buffer.version())
        assertEquals(setOf("Normal"), buffer.snapshot().keys)
    }

    @Test
    fun domainFilterHandlesCaseAndSubdomains() {
        assertTrue(CaptureProxyServer.isGameDomain("HUB.QPYOU.CN"))
        assertFalse(CaptureProxyServer.isGameDomain("sub.analytics.withhive.com"))
        assertFalse(CaptureProxyServer.isGameDomain(""))
        assertFalse(CaptureProxyServer.isGameDomain("example.com"))
    }

    private fun frame(command: String): ByteArray {
        val packer = MessagePack.newDefaultBufferPacker()
        packer.use {
            it.packMapHeader(1)
            it.packString("command")
            it.packString(command)
        }
        val payload = packer.toByteArray()
        val out = ByteArrayOutputStream()
        out.write((payload.size ushr 24) and 0xFF)
        out.write((payload.size ushr 16) and 0xFF)
        out.write((payload.size ushr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun httpResponse(body: ByteArray, gzip: Boolean = false): ByteArray {
        val encoding = if (gzip) "Content-Encoding: gzip\r\n" else ""
        val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n${encoding}\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        return header + body
    }
}
