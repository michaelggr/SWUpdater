package com.swupdater.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.msgpack.core.MessagePack
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class GameDataParserTest {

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

    @Test
    fun parsesSplitFrameAndResynchronizes() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { command, _ -> commands.add(command) } }
        val frame = frame("Summon")

        // 分片写入，验证跨 read 的帧重组
        parser.processResponse(frame.copyOfRange(0, 2), "test.host")
        assertEquals(0, commands.size)
        parser.processResponse(frame.copyOfRange(2, 6), "test.host")
        assertEquals(0, commands.size)
        parser.processResponse(frame.copyOfRange(6, frame.size), "test.host")
        assertEquals(listOf("Summon"), commands)
    }

    @Test
    fun rejectsInvalidLengthAndRecovers() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { command, _ -> commands.add(command) } }

        val bogusHeader = byteArrayOf(-1, -1, -1, -1)
        parser.processResponse(bogusHeader, "test.host")
        assertEquals(0, commands.size)

        val frame = frame("Summon")
        parser.processResponse(frame, "test.host")
        assertEquals(listOf("Summon"), commands)
    }

    @Test
    fun parsesTwoConsecutiveFrames() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { command, _ -> commands.add(command) } }
        val combined = frame("Summon") + frame("BattleDungeonResult")
        parser.processResponse(combined, "test.host")
        assertEquals(listOf("Summon", "BattleDungeonResult"), commands)
    }

    @Test
    fun parsesHttpJsonResponseWithContentLengthAndKeepAlive() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { command, _ -> commands.add(command) } }
        val body1 = """{"command":"HubUserLogin","result":{"uid":123}}""".toByteArray()
        val body2 = """{"command":"HubUnitList","unit_list":[{"unit_id":1}]}""".toByteArray()
        val http = buildHttpResponse(body1) + buildHttpResponse(body2)

        // 模拟 TCP 分片，包含两个 keep-alive 响应
        parser.processResponse(http.copyOfRange(0, 30), "test.host")
        assertEquals(0, commands.size)
        parser.processResponse(http.copyOfRange(30, http.size), "test.host")
        assertEquals(listOf("HubUserLogin", "HubUnitList"), commands)
    }

    @Test
    fun parsesChunkedAndGzipHttpResponse() {
        val commands = mutableListOf<String>()
        val parser = GameDataParser().apply { onDataParsed = { command, _ -> commands.add(command) } }
        val body = """{"command":"Summon","summoned_unit_list":[{"unit_id":9}]}""".toByteArray()
        val gz = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(body) } }.toByteArray()
        val chunked = buildChunkedHttpResponse(gz)

        parser.processResponse(chunked, "test.host")
        assertEquals(listOf("Summon"), commands)
    }

    @Test
    fun parsesJsonRequestAndJsonObjectEscapes() {
        val parsed = JsonMapParser.parse("""{"command":"HubUserLogin","text":"a\"b\n\u4e2d","n":42,"ok":true}""")
        assertTrue(parsed is Map<*, *>)
        val map = parsed as Map<*, *>
        assertEquals("HubUserLogin", map["command"])
        assertEquals("a\"b\n中", map["text"])
        assertEquals(42L, map["n"])
        assertEquals(true, map["ok"])
    }

    @Test
    fun loginHandlerPreservesRawAccountDataAndCounts() {
        val raw = mapOf<String, Any?>(
            "command" to "HubUserLogin",
            "wizard_id" to 123L,
            "wizard_info" to mapOf("wizard_name" to "tester", "wizard_level" to 100L, "wizard_mana" to 999L),
            "unit_list" to listOf(mapOf("unit_id" to 1L), mapOf("unit_id" to 2L)),
            "runes" to listOf(mapOf("rune_id" to 10L)),
            "artifacts" to listOf(mapOf("id" to 20L), mapOf("id" to 21L)),
            "relics" to listOf(mapOf("id" to 30L))
        )
        val result = com.swupdater.capture.handler.LoginHandler().handle(raw)
        assertEquals(123L, result["wizardId"])
        assertEquals("tester", result["wizardName"])
        assertEquals(100L, result["wizardLevel"])
        assertEquals(999L, result["mana"])
        assertEquals(2, result["unitCount"])
        assertEquals(1, result["runeCount"])
        assertEquals(2, result["artifactCount"])
        assertEquals(1, result["relicCount"])
        assertTrue(result.containsKey("wizard_info"))
        assertTrue(result.containsKey("unit_list"))
    }

    private fun buildHttpResponse(body: ByteArray): ByteArray {
        val headers = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n")
        headers.append("Content-Length: ${body.size}\r\n")
        headers.append("Connection: keep-alive\r\n\r\n")
        return headers.toString().toByteArray(Charsets.ISO_8859_1) + body
    }

    private fun buildChunkedHttpResponse(body: ByteArray): ByteArray {
        val header = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Encoding: gzip\r\n\r\n"
        val chunk1 = body.copyOfRange(0, body.size / 2)
        val chunk2 = body.copyOfRange(body.size / 2, body.size)
        return header.toByteArray(Charsets.ISO_8859_1) +
            "${chunk1.size.toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1) + chunk1 + "\r\n".toByteArray() +
            "${chunk2.size.toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1) + chunk2 + "\r\n".toByteArray() +
            "0\r\n\r\n".toByteArray()
    }
}
