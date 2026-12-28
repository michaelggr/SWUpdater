package com.swupdater.capture

import android.util.Base64
import com.swupdater.util.AppLog
import java.io.ByteArrayInputStream
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 魔灵召唤游戏服务器数据解密器（兼容 sw-exporter 的 smon_decryptor）。
 *
 * 游戏服务器（gateway_c2.php 等）的响应体格式：
 *   Base64(AES-128-CBC(IV=全零, zlib(JSON)))
 * 请求体格式：
 *   Base64(AES-128-CBC(IV=全零, JSON))
 *
 * 与 sw-exporter 使用同一把 16 字节 AES 密钥；不依赖会话密钥，
 * 因此无需先捕获 HubUserLogin 请求即可解密登录响应。
 */
object GameDecryptor {

    private const val TAG = "GameDecryptor"
    private val AES_KEY = "Gr4S2eiNl7zq5MrU".toByteArray(Charsets.US_ASCII)
    private val ZERO_IV = ByteArray(16)

    /** 解密响应体：Base64 -> AES-128-CBC -> zlib inflate -> JSON 文本。 */
    fun decryptResponse(text: String): String? {
        val raw = decryptAes(text) ?: return null
        return try {
            InflaterInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
                .toString(Charsets.UTF_8)
        } catch (e: Exception) {
            AppLog.d(TAG, "zlib 解压失败: ${e.message}")
            null
        }
    }

    /** 解密请求体：Base64 -> AES-128-CBC -> JSON 文本。 */
    fun decryptRequest(text: String): String? {
        val raw = decryptAes(text) ?: return null
        return String(raw, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun decryptAes(text: String): ByteArray? {
        return try {
            val cleaned = text.trim().replace(Regex("\\s+"), "")
            if (cleaned.length < 24 || cleaned.length % 4 != 0) return null
            val cipherText = Base64.decode(cleaned, Base64.DEFAULT)
            if (cipherText.isEmpty() || cipherText.size % 16 != 0) return null

            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(AES_KEY, "AES"), IvParameterSpec(ZERO_IV))
            stripPkcs7Padding(cipher.doFinal(cipherText))
        } catch (e: Exception) {
            AppLog.d(TAG, "AES 解密失败: ${e.message}")
            null
        }
    }

    /** 兼容 PKCS7 填充：末尾若存在合法填充则去除，否则原样返回。 */
    private fun stripPkcs7Padding(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        val pad = data.last().toInt() and 0xFF
        if (pad in 1..16 && pad <= data.size) {
            var valid = true
            for (i in data.size - pad until data.size) {
                if ((data[i].toInt() and 0xFF) != pad) {
                    valid = false
                    break
                }
            }
            if (valid) return data.copyOfRange(0, data.size - pad)
        }
        return data
    }
}
