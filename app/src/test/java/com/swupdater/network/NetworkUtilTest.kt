package com.swupdater.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkUtilTest {

    @Test
    fun isSafeAddress_rejectsLoopbackAndLocalAddresses() {
        assertFalse(NetworkUtil.isSafeAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(NetworkUtil.isSafeAddress(InetAddress.getByName("::1")))
        assertFalse(NetworkUtil.isSafeAddress(InetAddress.getByName("0.0.0.0")))
        assertFalse(NetworkUtil.isSafeAddress(InetAddress.getByName("169.254.1.1")))
        assertFalse(NetworkUtil.isSafeAddress(InetAddress.getByName("224.0.0.1")))
        assertFalse(NetworkUtil.isSafeAddress(null))
        assertTrue(NetworkUtil.isSafeAddress(InetAddress.getByName("185.199.111.133")))
        assertTrue(NetworkUtil.isSafeAddress(InetAddress.getByName("2400:cb00::1")))
    }

    @Test
    fun fallbackUrls_onlyForGithubReleaseApk() {
        val url = "https://github.com/michaelggr/SWUpdater/releases/download/v2.9.0/app-release.apk"
        val mirrors = NetworkUtil.fallbackUrls(url)
        assertEquals(3, mirrors.size)
        assertTrue(mirrors.all { it.endsWith(url) })
        assertTrue(NetworkUtil.fallbackUrls("https://play.qpyou.cn/b?i=8387").isEmpty())
    }

    @Test
    fun normalizeUrl_keepsHttpOnlyHost() {
        assertEquals(
            "http://dn.qpyou.cn/smon/smon_943_x.apk",
            NetworkUtil.normalizeUrl("https://dn.qpyou.cn/smon/smon_943_x.apk")
        )
        assertEquals(
            "https://github.com/michaelggr/SWUpdater/releases/download/v2.9.0/app-release.apk",
            NetworkUtil.normalizeUrl("https://github.com/michaelggr/SWUpdater/releases/download/v2.9.0/app-release.apk")
        )
    }

    @Test
    fun dnsAQueryAndAnswerParsing_withCompressionPointer() {
        val dns = NetworkUtil.Ipv4PreferredDns()
        val build = dns.javaClass.getDeclaredMethod("buildDnsAQuery", String::class.java)
        build.isAccessible = true
        val query = build.invoke(dns, "release-assets.githubusercontent.com") as ByteArray
        assertEquals(0x01, query[2].toInt() and 0xFF or (query[3].toInt() and 0xFF))
        assertTrue(query.size > 12)

        // 构造带 DNS 压缩指针的回答报文：Question 1 条，Answer 2 条（::1 的 A 记录被过滤 + 正常 A 记录）
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00))
        out.write(byteArrayOf(0x0E, 'r'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            'a'.code.toByte(), 's'.code.toByte(), 'e'.code.toByte(), '-'.code.toByte(),
            'a'.code.toByte(), 's'.code.toByte(), 's'.code.toByte(), 'e'.code.toByte(),
            't'.code.toByte(), 's'.code.toByte(), 0x00))
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01)) // QTYPE=A, QCLASS=IN
        // Answer 1: 压缩指针 0xC00C, 环回地址 127.0.0.1（应被过滤）
        out.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04,
            127.toByte(), 0, 0, 1))
        // Answer 2: 压缩指针 0xC00C, 公网地址 185.199.111.133
        out.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04,
            185.toByte(), 199.toByte(), 111.toByte(), 133.toByte()))

        val parse = dns.javaClass.getDeclaredMethod("parseDnsAAnswers", ByteArray::class.java, Int::class.javaPrimitiveType)
        parse.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val answers = parse.invoke(dns, out.toByteArray(), out.size()) as List<InetAddress>
        assertEquals(1, answers.size)
        assertEquals("185.199.111.133", answers[0].hostAddress)
    }
}
