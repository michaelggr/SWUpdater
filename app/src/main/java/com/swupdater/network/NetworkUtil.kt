package com.swupdater.network

import com.swupdater.util.AppLog
import okhttp3.Dns
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

object NetworkUtil {

    private const val TAG = "NetworkUtil"

    // dn.qpyou.cn 不支持 HTTPS，必须使用 HTTP
    private const val HTTP_ONLY_HOST = "dn.qpyou.cn"

    // 系统 DNS 被污染（例如把 GitHub 资源域名解析成 ::1 / 127.0.0.1）时的直连公共 DNS 兜底
    private val PUBLIC_DNS = listOf("223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8")

    fun isSafeAddress(address: InetAddress?): Boolean {
        if (address == null) return false
        return !address.isLoopbackAddress &&
            !address.isLinkLocalAddress &&
            !address.isAnyLocalAddress &&
            !address.isMulticastAddress
    }

    /**
     * 安全 DNS 解析：
     * 1. 优先使用系统解析并过滤环回/链路本地/组播地址（部分路由器 IPv6 DNS 会把拦截域名解析成 ::1）；
     * 2. IPv4 优先；
     * 3. 若系统解析结果全部不安全，直接向公共 DNS 发送 UDP A 查询绕过路由器污染；
     * 4. 仍未拿到安全地址时，才按原样返回系统结果并交给上层报错。
     */
    class Ipv4PreferredDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val system = try {
                Dns.SYSTEM.lookup(hostname)
            } catch (e: UnknownHostException) {
                AppLog.w(TAG, "DNS 解析失败: $hostname -> ${e.message}")
                throw e
            }
            val safe = system.filter { isSafeAddress(it) }
            val ipv4 = safe.filter { it is Inet4Address }
            val ipv6 = safe.filter { it !is Inet4Address }
            val result = if (ipv4.isNotEmpty()) ipv4 + ipv6 else queryPublicDnsA(hostname).ifEmpty { safe }
            AppLog.d(TAG, "DNS $hostname -> ${result.map { it.hostAddress }}")
            return result
        }

        /** 直接向公共 DNS 查询 A 记录，绕过系统/路由器 DNS 劫持 */
        private fun queryPublicDnsA(hostname: String): List<InetAddress> {
            val query = buildDnsAQuery(hostname) ?: return emptyList()
            for (server in PUBLIC_DNS) {
                try {
                    val dnsAddress = InetAddress.getByName(server) // 字面量，不触发 DNS
                    DatagramSocket().use { socket ->
                        socket.soTimeout = 1500
                        socket.send(DatagramPacket(query, query.size, dnsAddress, 53))
                        val buf = ByteArray(1536)
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val answers = parseDnsAAnswers(packet.data, packet.length)
                        if (answers.isNotEmpty()) {
                            AppLog.i(TAG, "公共 DNS $server 兜底解析 $hostname -> ${answers.map { it.hostAddress }}")
                            return answers
                        }
                    }
                } catch (e: Exception) {
                    AppLog.d(TAG, "公共 DNS $server 查询失败: ${e.message}")
                }
            }
            return emptyList()
        }

        private fun buildDnsAQuery(hostname: String): ByteArray? {
            val labels = hostname.trimEnd('.').split('.')
            if (hostname.isBlank() || labels.any { it.isEmpty() || it.length > 63 }) return null
            val out = java.io.ByteArrayOutputStream()
            // ID(2) + Flags(2: RD=1) + QDCOUNT(1) + ANCOUNT/NSCOUNT/ARCOUNT(3)
            out.write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            for (label in labels) {
                out.write(label.length)
                out.write(label.toByteArray(Charsets.US_ASCII))
            }
            out.write(0) // 根标签
            out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01)) // QTYPE=A, QCLASS=IN
            return out.toByteArray()
        }

        private fun parseDnsAAnswers(data: ByteArray, length: Int): List<InetAddress> {
            if (length < 12) return emptyList()
            val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
            val anCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
            var pos = 12
            // 跳过 Question 段（支持 DNS 压缩指针）
            repeat(qdCount) {
                pos = skipName(data, length, pos) ?: return emptyList()
                pos += 4 // QTYPE + QCLASS
            }
            val result = mutableListOf<InetAddress>()
            repeat(anCount) {
                pos = skipName(data, length, pos) ?: return result
                if (pos + 10 > length) return result
                val type = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                val rdLength = ((data[pos + 8].toInt() and 0xFF) shl 8) or (data[pos + 9].toInt() and 0xFF)
                pos += 10
                if (pos + rdLength > length) return result
                if (type == 1 && rdLength == 4) {
                    val ip = InetAddress.getByAddress(data.copyOfRange(pos, pos + 4))
                    if (isSafeAddress(ip)) result.add(ip)
                }
                pos += rdLength
            }
            return result
        }

        private fun skipName(data: ByteArray, length: Int, start: Int): Int? {
            var pos = start
            var afterPointer: Int? = null
            var steps = 0
            while (steps++ < 128) {
                if (pos >= length) return null
                val len = data[pos].toInt() and 0xFF
                if (len == 0) return afterPointer ?: (pos + 1)
                if (len and 0xC0 == 0xC0) {
                    if (pos + 1 >= length) return null
                    if (afterPointer == null) afterPointer = pos + 2
                    pos = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                } else {
                    pos += 1 + len
                    if (pos > length) return null
                }
            }
            return null
        }
    }

    // dn.qpyou.cn 仅支持 HTTP，强制转 HTTPS 会导致 SSL 错误
    fun normalizeUrl(url: String): String {
        if (url.contains(HTTP_ONLY_HOST)) {
            return url.replace("https://", "http://")
        }
        return url
    }

    fun isHttpOnlyHost(url: String): Boolean = url.contains(HTTP_ONLY_HOST)

    /** GitHub Release 直链在部分网络下不可达时，按顺序尝试的加速镜像 */
    fun fallbackUrls(url: String): List<String> {
        if (!url.startsWith("https://github.com/") || !url.contains("/releases/download/")) {
            return emptyList()
        }
        return listOf(
            "https://gh-proxy.com/$url",
            "https://ghgo.xyz/$url",
            "https://mirror.ghproxy.com/$url"
        )
    }
}
