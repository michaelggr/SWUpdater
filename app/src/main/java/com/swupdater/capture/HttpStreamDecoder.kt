package com.swupdater.capture

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * 将 TCP 明文流按 HTTP/1.1 消息边界拆出响应体/请求体，供游戏数据解析使用。
 * - 若首包不是 HTTP 报文，则整段交给二进制帧解析器（保持旧协议兼容）。
 * - 支持 Content-Length、Transfer-Encoding: chunked 与 Content-Encoding: gzip。
 * - 支持同一条 TCP 连接上的多个 keep-alive 消息。
 */
class HttpStreamDecoder(
    private val isRequest: Boolean,
    private val onBody: (ByteArray) -> Unit,
    private val onBinary: (ByteArray) -> Unit
) {
    private enum class Mode { UNKNOWN, HTTP, BINARY }
    private enum class State { HEADERS, FIXED_BODY, CHUNK_SIZE, CHUNK_DATA }

    private val buffer = ByteArrayOutputStream()
    private var mode = Mode.UNKNOWN
    private var state = State.HEADERS
    private var contentLength = -1
    private var chunked = false
    private var gzipped = false
    private var chunkRemaining = 0
    private val chunkBody = ByteArrayOutputStream()

    @Synchronized
    fun feed(data: ByteArray) {
        if (data.isEmpty()) return
        buffer.write(data)
        drain()
    }

    @Synchronized
    fun reset() {
        buffer.reset()
        mode = Mode.UNKNOWN
        state = State.HEADERS
        contentLength = -1
        chunked = false
        gzipped = false
        chunkRemaining = 0
        chunkBody.reset()
    }

    private fun drain() {
        while (true) {
            val bytes = buffer.toByteArray()
            if (bytes.isEmpty()) return

            if (mode == Mode.UNKNOWN) {
                if (bytes.size < 4) return
                mode = if (looksLikeHttp(bytes, isRequest)) Mode.HTTP else Mode.BINARY
                if (mode == Mode.BINARY) {
                    onBinary(bytes)
                    buffer.reset()
                    return
                }
            }

            if (mode == Mode.BINARY) {
                onBinary(bytes)
                buffer.reset()
                return
            }

            when (state) {
                State.HEADERS -> if (!readHeaders(bytes)) return
                State.FIXED_BODY -> if (!readFixedBody(bytes)) return
                State.CHUNK_SIZE -> if (!readChunkSize(bytes)) return
                State.CHUNK_DATA -> if (!readChunkData(bytes)) return
            }
        }
    }

    private fun readHeaders(bytes: ByteArray): Boolean {
        val headerEnd = findHeaderEnd(bytes)
        if (headerEnd < 0) {
            if (bytes.size > MAX_HEADER_SIZE) {
                // 不是合法 HTTP 报文，退回二进制处理，避免缓冲无限增长
                onBinary(bytes)
                buffer.reset()
                mode = Mode.BINARY
                return false
            }
            return false
        }
        val headerText = String(bytes, 0, headerEnd, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        contentLength = -1
        chunked = false
        gzipped = false
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
            val value = line.substring(idx + 1).trim().lowercase(Locale.ROOT)
            when (name) {
                "content-length" -> contentLength = value.toLongOrNull()?.takeIf { it >= 0 }?.toInt() ?: -1
                "transfer-encoding" -> if (value.contains("chunked")) chunked = true
                "content-encoding" -> if (value.contains("gzip")) gzipped = true
            }
        }
        consume(headerEnd + 4)
        when {
            chunked -> {
                state = State.CHUNK_SIZE
                chunkBody.reset()
            }
            contentLength >= 0 -> {
                if (contentLength == 0) {
                    state = State.HEADERS
                } else {
                    state = State.FIXED_BODY
                }
            }
            else -> {
                // 无 Content-Length 且非 chunked：按连接余下数据作为 body（HTTP/1.0 关闭分隔）
                val rest = buffer.toByteArray()
                if (rest.isNotEmpty()) {
                    emitBody(rest)
                    buffer.reset()
                }
                state = State.HEADERS
                return false
            }
        }
        return true
    }

    private fun readFixedBody(bytes: ByteArray): Boolean {
        if (bytes.size < contentLength) return false
        val body = bytes.copyOfRange(0, contentLength)
        consume(contentLength)
        emitBody(body)
        state = State.HEADERS
        return true
    }

    private fun readChunkSize(bytes: ByteArray): Boolean {
        val lineEnd = indexOfCrlf(bytes, 0)
        if (lineEnd < 0) return false
        val sizeLine = String(bytes, 0, lineEnd, Charsets.ISO_8859_1)
        val sizeText = sizeLine.substringBefore(';').trim()
        val size = sizeText.toIntOrNull(16) ?: -1
        if (size < 0) {
            // 非法 chunk 长度，重置状态避免死循环
            buffer.reset()
            state = State.HEADERS
            return false
        }
        consume(lineEnd + 2)
        if (size == 0) {
            // 跳过尾部 headers（trailer），以空行结束
            val trailer = bytes.copyOfRange(lineEnd + 2, bytes.size)
            val trailerEnd = findHeaderEnd(trailer)
            if (trailerEnd >= 0) {
                consume(trailerEnd + 4)
            }
            emitBody(chunkBody.toByteArray())
            chunkBody.reset()
            state = State.HEADERS
            return true
        }
        chunkRemaining = size
        state = State.CHUNK_DATA
        return true
    }

    private fun readChunkData(bytes: ByteArray): Boolean {
        if (bytes.size < chunkRemaining + 2) return false
        chunkBody.write(bytes, 0, chunkRemaining)
        consume(chunkRemaining + 2) // chunk 数据 + 末尾 CRLF
        state = State.CHUNK_SIZE
        return true
    }

    private fun emitBody(body: ByteArray) {
        if (body.isEmpty()) return
        val decoded = if (gzipped) {
            try {
                GZIPInputStream(body.inputStream()).use { it.readBytes() }
            } catch (_: Exception) {
                body
            }
        } else {
            body
        }
        onBody(decoded)
    }

    private fun consume(count: Int) {
        val bytes = buffer.toByteArray()
        buffer.reset()
        buffer.write(bytes, count, bytes.size - count)
    }

    private fun findHeaderEnd(bytes: ByteArray): Int = indexOfCrlf(bytes, 0, CRLF_CRLF)

    private fun indexOfCrlf(bytes: ByteArray, from: Int, marker: ByteArray = CRLF): Int {
        val limit = bytes.size - marker.size
        for (i in from..limit) {
            var matched = true
            for (j in marker.indices) {
                if (bytes[i + j] != marker[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun looksLikeHttp(bytes: ByteArray, request: Boolean): Boolean {
        if (request) {
            return HTTP_METHODS.any { method -> startsWith(bytes, method) }
        }
        return startsWith(bytes, "HTTP/")
    }

    private fun startsWith(bytes: ByteArray, prefix: String): Boolean {
        val p = prefix.toByteArray(Charsets.US_ASCII)
        if (bytes.size < p.size) return false
        for (i in p.indices) {
            if (bytes[i] != p[i]) return false
        }
        return true
    }

    companion object {
        private const val MAX_HEADER_SIZE = 128 * 1024
        private val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        private val CRLF_CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        private val HTTP_METHODS = arrayOf("GET ", "POST ", "PUT ", "DELETE ", "HEAD ", "PATCH ", "OPTIONS ", "CONNECT ")
    }
}
