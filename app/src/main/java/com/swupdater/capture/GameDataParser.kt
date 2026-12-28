package com.swupdater.capture

import com.swupdater.util.AppLog
import org.msgpack.core.MessagePack
import org.msgpack.value.Value
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class GameDataParser {

    private val responseBuffer = ByteArrayOutputStream()
    private var expectedLength = 0L
    private var responseBufferedData = ByteArray(0)

    private val requestBuffer = ByteArrayOutputStream()
    private var requestExpectedLength = 0L
    private var requestBufferedData = ByteArray(0)

    @Volatile
    private var sourceHostname = ""

    var onDataParsed: ((String, Map<String, Any?>) -> Unit)? = null

    private val requestDecoder = HttpStreamDecoder(
        isRequest = true,
        onBody = { body -> handleBody(body, isRequest = true) },
        onBinary = { data -> processRequestBinary(data) }
    )

    private val responseDecoder = HttpStreamDecoder(
        isRequest = false,
        onBody = { body -> handleBody(body, isRequest = false) },
        onBinary = { data -> processResponseBinary(data) }
    )

    companion object {
        private const val TAG = "GameDataParser"
        private const val MAX_PACKET_SIZE = 16L * 1024 * 1024
    }

    /**
     * 处理请求方向数据（客户端→服务器）
     * 自动识别 HTTP/1.1 与旧版 4 字节长度前缀二进制帧。
     */
    @Synchronized
    fun processRequest(data: ByteArray, hostname: String) {
        sourceHostname = hostname
        requestDecoder.feed(data)
    }

    /**
     * 处理响应方向数据（服务器→客户端，主要数据来源）
     */
    @Synchronized
    fun processResponse(data: ByteArray, hostname: String) {
        sourceHostname = hostname
        responseDecoder.feed(data)
    }

    private fun processRequestBinary(data: ByteArray) {
        requestBuffer.write(data)
        requestBufferedData = requestBuffer.toByteArray()

        while (requestBufferedData.isNotEmpty()) {
            if (requestExpectedLength == 0L) {
                if (requestBufferedData.size < 4) break // 帧头未收齐，等待后续数据
                requestExpectedLength = readUInt32BE(requestBufferedData, 0)
                if (requestExpectedLength <= 0 || requestExpectedLength > MAX_PACKET_SIZE) {
                    AppLog.d(TAG, "异常请求包长度: $requestExpectedLength，重置缓冲")
                    requestBuffer.reset()
                    requestBufferedData = ByteArray(0)
                    requestExpectedLength = 0L
                    break
                }
            }

            if (requestBufferedData.size < requestExpectedLength + 4) break
            val end = (requestExpectedLength + 4).toInt()
            val payload = requestBufferedData.sliceArray(4 until end)
            requestBufferedData = requestBufferedData.sliceArray(end until requestBufferedData.size)
            requestBuffer.reset()
            requestBuffer.write(requestBufferedData)
            requestExpectedLength = 0L

            parseRequestPacket(payload)
        }
    }

    private fun processResponseBinary(data: ByteArray) {
        responseBuffer.write(data)
        responseBufferedData = responseBuffer.toByteArray()

        while (responseBufferedData.isNotEmpty()) {
            if (expectedLength == 0L) {
                if (responseBufferedData.size < 4) break // 帧头未收齐，等待后续数据
                expectedLength = readUInt32BE(responseBufferedData, 0)
                if (expectedLength <= 0 || expectedLength > MAX_PACKET_SIZE) {
                    AppLog.d(TAG, "异常响应包长度: $expectedLength，重置缓冲")
                    responseBuffer.reset()
                    responseBufferedData = ByteArray(0)
                    expectedLength = 0L
                    break
                }
            }

            if (responseBufferedData.size < expectedLength + 4) break
            val end = (expectedLength + 4).toInt()
            val payload = responseBufferedData.sliceArray(4 until end)
            responseBufferedData = responseBufferedData.sliceArray(end until responseBufferedData.size)
            responseBuffer.reset()
            responseBuffer.write(responseBufferedData)
            expectedLength = 0L

            parsePacket(payload)
        }
    }

    /** 解析 HTTP body 或二进制帧：明文 JSON > 解密后的游戏 JSON > MessagePack。 */
    private fun parseBodyToMap(body: ByteArray, isRequest: Boolean): Map<String, Any?>? {
        val text = String(body, Charsets.UTF_8).trimStart()
        if (text.startsWith("{")) {
            val map = parseJsonObject(text)
            if (map != null) return map
        }
        // 游戏服务器加密体：Base64 + AES-128-CBC + (响应) zlib
        if (text.length >= 24 && (text[0].isLetterOrDigit() || text[0] == '+' || text[0] == '/')) {
            val decrypted = if (isRequest) GameDecryptor.decryptRequest(text)
                            else GameDecryptor.decryptResponse(text)
            if (decrypted != null && decrypted.trimStart().startsWith("{")) {
                val map = parseJsonObject(decrypted)
                if (map != null) {
                    AppLog.d(TAG, "游戏加密数据解密成功(${sourceHostname}, ${body.size}B -> ${decrypted.length}字符)")
                    return map
                }
            }
        }
        // 回退：旧版 MessagePack 二进制帧
        return try {
            val value = MessagePack.newDefaultUnpacker(ByteArrayInputStream(body)).use {
                it.unpackValue()
            }
            (convertValue(value) as? Map<*, *>)?.entries
                ?.associate { it.key.toString() to it.value }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseJsonObject(text: String): Map<String, Any?>? {
        return try {
            val value = JsonMapParser.parse(text)
            (value as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
        } catch (_: Exception) {
            null
        }
    }

    private fun handleBody(body: ByteArray, isRequest: Boolean) {
        val map = parseBodyToMap(body, isRequest) ?: return
        val cmd = (map["command"] as? String) ?: inferHttpCommand(map, isRequest)
        if (cmd == null) {
            if (!isRequest && map.size <= 20) {
                AppLog.d(TAG, "未识别 HTTP 响应($sourceHostname, keys=${map.keys})")
            }
            return
        }
        if (isRequest) {
            AppLog.d(TAG, "收到请求命令: $cmd (来源: $sourceHostname)")
        } else {
            AppLog.d(TAG, "收到游戏命令: $cmd (来源: $sourceHostname)")
            val handler = GameCommandMapper.getHandler(cmd)
            val result = handler?.handle(map) ?: map
            onDataParsed?.invoke(cmd, result)
        }
    }

    /**
     * 国服 Hive HTTP/JSON 接口没有顶层 command 字段，按域名与响应结构识别登录相关数据。
     */
    private fun inferHttpCommand(map: Map<String, Any?>, isRequest: Boolean): String? {
        if (isRequest) return null
        val host = sourceHostname
        val resData = map["res_data"] as? Map<*, *>
        if (host == "api.qpyou.cn") {
            if (resData != null && resData.containsKey("access_token")) return "HiveAuthToken"
            when (map["type"] as? String) {
                "v2/user/me" -> return "HiveUserMe"
                "device/registered" -> return "HiveDeviceRegistered"
            }
            if (map.containsKey("uid") && map.containsKey("error_code")) return "HiveUserMe"
        }
        if (host == "api-profile.qpyou.cn" && map["data"] is List<*>) return "HiveUserProfile"
        if (host == "hub.qpyou.cn" && map["req_api"] == "auth::index()") return "HiveAuthIndex"
        if (host == "m-billapi.qpyou.cn" && map.containsKey("balance")) return "HiveBalance"
        return null
    }

    private fun parseRequestPacket(payload: ByteArray) {
        val map = parseBodyToMap(payload, isRequest = true) ?: return
        val command = map["command"] as? String ?: return
        AppLog.d(TAG, "收到请求命令: $command (来源: $sourceHostname)")
    }

    private fun parsePacket(payload: ByteArray) {
        val map = parseBodyToMap(payload, isRequest = false) ?: return
        val command = map["command"] as? String ?: return
        AppLog.d(TAG, "收到游戏命令: $command (来源: $sourceHostname)")
        val handler = GameCommandMapper.getHandler(command) ?: return
        val result = handler.handle(map)
        onDataParsed?.invoke(command, result)
    }

    private fun readUInt32BE(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF)
    }

    @Suppress("UNCHECKED_CAST")
    private fun convertValue(value: Value): Any? {
        return when {
            value.isNilValue -> null
            value.isBooleanValue -> value.asBooleanValue().boolean
            value.isIntegerValue -> value.asIntegerValue().toLong()
            value.isFloatValue -> value.asFloatValue().toDouble()
            value.isStringValue -> value.asStringValue().asString()
            value.isBinaryValue -> value.asBinaryValue().asByteArray().toList()
            value.isArrayValue -> {
                val array = value.asArrayValue()
                array.map { convertValue(it) }
            }
            value.isMapValue -> {
                val mapValue = value.asMapValue()
                val result = mutableMapOf<String, Any?>()
                val entries = mapValue.entrySet()
                for (entry in entries) {
                    val k = entry.key
                    val v = entry.value
                    val key = if (k.isStringValue) k.asStringValue().asString() else k.toString()
                    result[key] = convertValue(v)
                }
                result
            }
            else -> value.toString()
        }
    }

    @Synchronized
    fun reset() {
        responseBuffer.reset()
        responseBufferedData = ByteArray(0)
        expectedLength = 0L
        requestBuffer.reset()
        requestBufferedData = ByteArray(0)
        requestExpectedLength = 0L
        requestDecoder.reset()
        responseDecoder.reset()
    }
}
