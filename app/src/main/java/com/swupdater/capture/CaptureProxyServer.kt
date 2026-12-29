package com.swupdater.capture

import com.swupdater.util.AppLog
import io.netty.bootstrap.Bootstrap
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.resolver.ResolvedAddressTypes
import io.netty.resolver.dns.DnsNameResolver
import io.netty.resolver.dns.DnsNameResolverBuilder
import io.netty.resolver.dns.SequentialDnsServerAddressStreamProvider
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpClientCodec
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.ssl.SslContext
import io.netty.handler.ssl.SslContextBuilder
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.util.internal.logging.InternalLoggerFactory
import io.netty.util.internal.logging.JdkLoggerFactory
import io.netty.resolver.AddressResolver
import io.netty.resolver.AddressResolverGroup
import io.netty.resolver.InetNameResolver
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.UnknownHostException
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import io.netty.util.concurrent.Promise
import io.netty.util.concurrent.EventExecutor
import javax.net.ssl.KeyManagerFactory

class CaptureProxyServer(
    private val port: Int = 8080,
    private val certManager: CertificateManager,
    private val onDataParsed: (String, Map<String, Any?>) -> Unit = { _, _ -> }
) {

    private var bossGroup: NioEventLoopGroup? = null
    private var workerGroup: NioEventLoopGroup? = null
    private var serverChannel: Channel? = null

    // 客户端侧 TLS 上下文可跨连接复用，避免每条连接重复初始化
    private val clientSslContext: SslContext by lazy {
        SslContextBuilder.forClient()
            .trustManager(InsecureTrustManagerFactory.INSTANCE)
            .build()
    }

    @Volatile
    var isRunning = false
        private set

    var onGameTrafficDetected: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "ProxyServer"
        private const val MAX_TLS_RECORD_LEN = 16384 + 2048

        init {
            // Android 没有 log4j2，Netty 自动探测日志工厂时会抛 NoClassDefFoundError 导致代理启动失败，
            // 在创建任何 EventLoopGroup 之前显式改用 JDK 日志。
            InternalLoggerFactory.setDefaultFactory(JdkLoggerFactory.INSTANCE)
        }

        // 默认公共 IPv4 DNS（系统 DNS 不可信或不可用时的兜底）
        private val DEFAULT_DNS = listOf(
            InetSocketAddress("223.5.5.5", 53),
            InetSocketAddress("119.29.29.29", 53),
            InetSocketAddress("1.1.1.1", 53),
            InetSocketAddress("8.8.8.8", 53)
        )

        @Volatile
        private var preferredDns: List<InetSocketAddress> = emptyList()

        /** 由 CaptureService 在启动代理前注入系统/可信 DNS，避免单一公网 DNS 抖动。 */
        fun configureDnsServers(servers: List<InetSocketAddress>) {
            val safe = servers.filter {
                it.address is Inet4Address && isSafeAddress(it.address) && it.port in 1..65535
            }.distinct().take(4)
            preferredDns = safe
            AppLog.i(TAG, "代理 DNS 配置: ${if (safe.isEmpty()) "默认公共 DNS" else safe.joinToString { it.hostString }}")
        }

        private fun isSafeAddress(address: InetAddress?): Boolean {
            if (address == null) return false
            return !address.isLoopbackAddress &&
                !address.isLinkLocalAddress &&
                !address.isAnyLocalAddress &&
                !address.isMulticastAddress
        }

        private fun systemDnsFallback(host: String): List<InetAddress> =
            runCatching { InetAddress.getAllByName(host) }
                .getOrDefault(emptyArray())
                .filter { it is Inet4Address && isSafeAddress(it) }

        /**
         * 安全 DNS 解析：优先系统/可信 DNS 的 A 记录，失败时回退 Android 系统解析；
         * 过滤环回/链路本地地址（部分路由器 IPv6 DNS 会把未知域名解析成 ::1），
         * 保持 IPv4 优先，避免游戏提示「无法连接网络」或掉线。
         */
        private val SAFE_RESOLVER: AddressResolverGroup<InetSocketAddress> =
            object : AddressResolverGroup<InetSocketAddress>() {
                override fun newResolver(executor: EventExecutor): AddressResolver<InetSocketAddress> {
                    val loop = executor as io.netty.channel.EventLoop
                    val servers = preferredDns.ifEmpty { DEFAULT_DNS }
                    val dns = DnsNameResolverBuilder(loop)
                        .channelType(NioDatagramChannel::class.java)
                        .nameServerProvider(SequentialDnsServerAddressStreamProvider(*servers.toTypedArray()))
                        .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                        .queryTimeoutMillis(2000)
                        .maxQueriesPerResolve(2)
                        .build()
                    return SafeAddressResolver(loop, dns)
                }
            }

        private class SafeAddressResolver(
            private val loop: io.netty.channel.EventLoop,
            private val dns: DnsNameResolver
        ) : AddressResolver<InetSocketAddress> {
            override fun resolve(address: SocketAddress): io.netty.util.concurrent.Future<InetSocketAddress> =
                resolve(address, loop.newPromise())

            override fun resolve(
                address: SocketAddress,
                promise: io.netty.util.concurrent.Promise<InetSocketAddress>
            ): io.netty.util.concurrent.Future<InetSocketAddress> {
                val target = address as InetSocketAddress
                dns.resolve(target.hostString).addListener { f: io.netty.util.concurrent.Future<*> ->
                    val ip = if (f.isSuccess) f.getNow() as? InetAddress else null
                    if (ip != null && isSafeAddress(ip)) {
                        promise.trySuccess(InetSocketAddress(ip, target.port))
                    } else {
                        loop.execute {
                            val fallback = systemDnsFallback(target.hostString).firstOrNull()
                            if (fallback != null) {
                                AppLog.d(TAG, "DNS 回退系统解析: ${target.hostString} -> ${fallback.hostAddress}")
                                promise.trySuccess(InetSocketAddress(fallback, target.port))
                            } else {
                                promise.tryFailure(
                                    f.cause() ?: UnknownHostException("无可用 IPv4 地址: ${target.hostString}")
                                )
                            }
                        }
                    }
                }
                return promise
            }

            override fun resolveAll(address: SocketAddress): io.netty.util.concurrent.Future<List<InetSocketAddress>> =
                resolveAll(address, loop.newPromise())

            override fun resolveAll(
                address: SocketAddress,
                promise: io.netty.util.concurrent.Promise<List<InetSocketAddress>>
            ): io.netty.util.concurrent.Future<List<InetSocketAddress>> {
                val target = address as InetSocketAddress
                dns.resolveAll(target.hostString).addListener { f: io.netty.util.concurrent.Future<*> ->
                    val ips = if (f.isSuccess) {
                        (f.getNow() as? List<*>)?.filterIsInstance<InetAddress>()
                            ?.filter { isSafeAddress(it) } ?: emptyList()
                    } else emptyList()
                    if (ips.isNotEmpty()) {
                        promise.trySuccess(ips.map { InetSocketAddress(it, target.port) })
                    } else {
                        loop.execute {
                            val fallback = systemDnsFallback(target.hostString)
                                .map { InetSocketAddress(it, target.port) }
                            if (fallback.isNotEmpty()) promise.trySuccess(fallback)
                            else promise.tryFailure(
                                f.cause() ?: UnknownHostException("无可用 IPv4 地址: ${target.hostString}")
                            )
                        }
                    }
                }
                return promise
            }

            override fun isSupported(address: SocketAddress): Boolean = address is InetSocketAddress

            override fun isResolved(address: SocketAddress): Boolean =
                address is InetSocketAddress && address.address != null

            override fun close() {
                dns.close()
            }
        }

        // 游戏相关域名（参考 sw-exporter 的配置）
        val GAME_DOMAINS = setOf(
            "summonerswar.sky3ds.com",   // 魔灵召唤主服务器
            "com2us.com",                 // Com2uS 主站
            "withhive.com",               // Hive 平台
            "hive.com2us.com",            // Hive 子域名
            "api.withhive.com",           // Hive API
            "qpyou.cn",                   // 友皆乐（中国区 CDN）
            "game.withhive.com",          // Hive 游戏服务
            "csq.withhive.com",           // Hive 客户服务
            "analytics.withhive.com",     // Hive 分析
            "config.withhive.com",        // Hive 配置
            "cdn.withhive.com",           // Hive CDN
            "api.com2us.com",             // Com2uS API
            "mobileapi.com2us.com",       // Com2uS 移动 API
            "sgvr.com2us.com",            // Com2uS 服务器
            "summonerswar.com"            // 魔灵召唤官网
        )

        // 统计/埋点/推送/计费等非配置接口：不参与 MITM 与解密，减少噪声和无谓的内存/CPU 开销
        private val EXCLUDED_HOSTS = setOf(
            "analytics-ccu.qpyou.cn",
            "activeuser.qpyou.cn",
            "promotion.qpyou.cn",
            "hivepromotion-fn.qpyou.cn",
            "notification.qpyou.cn",
            "m-billapi.qpyou.cn",
            "hiveiap.qpyou.cn",
            "analytics-log.withhive.com",
            "analytics.withhive.com"
        )

        fun isGameDomain(hostname: String): Boolean {
            if (EXCLUDED_HOSTS.any { hostname.equals(it, ignoreCase = true) || hostname.endsWith(".$it") }) {
                return false
            }
            return GAME_DOMAINS.any { hostname.equals(it, ignoreCase = true) || hostname.endsWith(".$it") }
        }
    }

    fun start(): Boolean {
        if (isRunning) return true

        try {
            bossGroup = NioEventLoopGroup(1)
            workerGroup = NioEventLoopGroup()

            val bootstrap = ServerBootstrap()
            bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel::class.java)
                .childHandler(object : ChannelInitializer<SocketChannel>() {
                    override fun initChannel(ch: SocketChannel) {
                        ch.pipeline().addLast(TransparentFrontend())
                    }
                })

            val future = bootstrap.bind("127.0.0.1", port).sync()
            serverChannel = future.channel()
            isRunning = true
            AppLog.i(TAG, "代理服务器启动成功，端口: $port")
            return true
        } catch (e: Exception) {
            AppLog.e(TAG, "代理服务器启动失败", e)
            stop()
            return false
        }
    }

    fun stop() {
        isRunning = false
        serverChannel?.close()?.syncUninterruptibly()
        workerGroup?.shutdownGracefully()
        bossGroup?.shutdownGracefully()
        serverChannel = null
        workerGroup = null
        bossGroup = null
        AppLog.i(TAG, "代理服务器已停止")
    }

    /**
     * iptables REDIRECT 到本地端口的是原始 TLS 流（不是 HTTP CONNECT），
     * 这里先读取 TLS ClientHello，从 SNI 中解析目标域名：
     * - 游戏域名：动态签发证书做 MITM 解密并交给 GameDataParser
     * - 其他域名：原样 TLS 透传到真实服务器
     * 同时兼容传统 HTTP CONNECT / 明文 HTTP 代理请求。
     */
    private inner class TransparentFrontend : ChannelInboundHandlerAdapter() {

        private val accumulator = ByteArrayOutputStream(1024)
        private var handled = false

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (handled) {
                ctx.fireChannelRead(msg)
                return
            }
            if (msg !is ByteBuf) {
                ctx.fireChannelRead(msg)
                return
            }
            val chunk = ByteArray(msg.readableBytes())
            msg.getBytes(msg.readerIndex(), chunk)
            msg.release()
            if (chunk.isEmpty()) return
            accumulator.write(chunk)

            val data = accumulator.toByteArray()
            if (data[0].toInt() and 0xFF == TLS_HANDSHAKE_CONTENT_TYPE) {
                if (data.size < 5) return
                val recordLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
                if (recordLen <= 0 || recordLen > MAX_TLS_RECORD_LEN) {
                    AppLog.w(TAG, "非法 TLS 记录长度: $recordLen")
                    ctx.close()
                    return
                }
                if (data.size < 5 + recordLen) return
                val sni = parseSni(data)
                if (sni.isNullOrEmpty()) {
                    AppLog.w(TAG, "TLS ClientHello 未解析到 SNI，无法确定目标域名")
                    ctx.close()
                    return
                }
                handled = true
                ctx.channel().config().isAutoRead = false
                ctx.pipeline().remove(this)
                startTransparentTunnel(ctx.channel(), sni, data)
                return
            }

            // HTTP CONNECT 或明文 HTTP 代理请求
            if (looksLikeHttp(data)) {
                if (data.size < 4) return
                handled = true
                val pipeline = ctx.pipeline()
                pipeline.remove(this)
                pipeline.addLast(HttpServerCodec())
                pipeline.addLast(HttpObjectAggregator(65536))
                pipeline.addLast(ProxyHandler())
                pipeline.fireChannelRead(Unpooled.wrappedBuffer(data))
                return
            }

            // 未知协议：继续等少量字节判断，超过阈值直接断开
            if (data.size > 32) {
                AppLog.w(TAG, "不支持的代理协议首字节: 0x${data[0].toInt().and(0xFF).toString(16)}")
                ctx.close()
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            AppLog.d(TAG, "前端连接异常: ${cause.message}")
            ctx.close()
        }
    }

    private fun startTransparentTunnel(clientChannel: Channel, hostname: String, initialBytes: ByteArray) {
        if (isGameDomain(hostname)) {
            AppLog.i(TAG, "透明代理 MITM 拦截游戏域名: $hostname:443")
            onGameTrafficDetected?.invoke(hostname)

            val leafResult = certManager.getLeafCertificate(hostname)
            if (leafResult == null) {
                AppLog.e(TAG, "无法生成叶子证书: $hostname")
                clientChannel.close()
                return
            }
            val serverSslContext = buildServerSslContext(leafResult)
            if (serverSslContext == null) {
                AppLog.e(TAG, "SSL 上下文创建失败: $hostname")
                clientChannel.close()
                return
            }

            // 每条 TLS 连接拥有独立的解析器，避免多连接共享缓冲区导致串包
            val connectionParser = GameDataParser().apply {
                onDataParsed = this@CaptureProxyServer.onDataParsed
            }

            connectToRemote(clientChannel, hostname, 443, onFailed = {
                clientChannel.eventLoop().execute { clientChannel.close() }
            }) { remoteChannel ->
                // 此回调运行在 remoteChannel 的 EventLoop 线程
                try {
                    val remoteSslHandler = clientSslContext.newHandler(remoteChannel.alloc(), hostname, 443)
                    remoteSslHandler.handshakeFuture().addListener { f ->
                        if (f.isSuccess) {
                            AppLog.d(TAG, "远程 TLS 握手成功: $hostname")
                        } else {
                            AppLog.w(TAG, "远程 TLS 握手失败: $hostname (${f.cause()?.message})")
                        }
                    }
                    remoteChannel.pipeline().addLast(remoteSslHandler)
                    // 远程→代理→客户端：解密后的响应交给解析器并转发给客户端
                    remoteChannel.pipeline().addLast(
                        MitmRelayHandler(clientChannel, hostname, connectionParser, isRequest = false)
                    )
                } catch (e: Exception) {
                    AppLog.e(TAG, "远程 TLS handler 初始化失败: $hostname", e)
                    remoteChannel.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                    return@connectToRemote
                }

                clientChannel.eventLoop().execute {
                    try {
                        val pipeline = clientChannel.pipeline()
                        // 客户端侧：代理作为 TLS 服务端解密客户端流量
                        val serverSslHandler = serverSslContext.newHandler(clientChannel.alloc())
                        serverSslHandler.handshakeFuture().addListener { f ->
                            if (f.isSuccess) {
                                AppLog.d(TAG, "客户端 TLS 握手成功: $hostname")
                            } else {
                                AppLog.w(TAG, "客户端 TLS 握手失败: $hostname (${f.cause()?.message})")
                            }
                        }
                        pipeline.addLast(serverSslHandler)
                        // 客户端→代理→远程：解密后的请求明文转发到 remoteChannel
                        pipeline.addLast(
                            MitmRelayHandler(remoteChannel, hostname, connectionParser, isRequest = true)
                        )
                        // 把之前读取并暂存的 ClientHello 送回 pipeline，让 SslHandler 继续握手
                        AppLog.d(TAG, "安装客户端 TLS handler: $hostname, initialBytes=${initialBytes.size}, active=${clientChannel.isActive}")
                        pipeline.fireChannelRead(Unpooled.wrappedBuffer(initialBytes))
                        // SslHandler 在 unwrap 过程中产生的握手响应只调用 ctx.write()，
                        // 依赖 channelReadComplete 触发 flush，否则 ServerHello 会滞留在出站缓冲区导致握手超时。
                        pipeline.fireChannelReadComplete()
                        clientChannel.config().isAutoRead = true
                        AppLog.d(TAG, "客户端 TLS 握手状态: ${serverSslHandler.engine().handshakeStatus}, 初始写入: ${serverSslHandler.engine().isInboundDone}")
                        // 客户端侧 handler 就绪后再放开远程读取，避免首包丢失
                        remoteChannel.eventLoop().execute {
                            if (remoteChannel.isActive) remoteChannel.config().isAutoRead = true
                        }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "客户端 TLS handler 初始化失败: $hostname", e)
                        clientChannel.close()
                        remoteChannel.close()
                    }
                }
            }
        } else {
            AppLog.d(TAG, "透明代理直通（非游戏域名）: $hostname:443")
            connectToRemote(clientChannel, hostname, 443, onFailed = {
                clientChannel.eventLoop().execute { clientChannel.close() }
            }) { remoteChannel ->
                try {
                    remoteChannel.pipeline().addLast(RelayHandler(clientChannel))
                } catch (e: Exception) {
                    AppLog.e(TAG, "远程转发 handler 初始化失败: $hostname", e)
                    remoteChannel.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                    return@connectToRemote
                }

                clientChannel.eventLoop().execute {
                    try {
                        clientChannel.pipeline().addLast(RelayHandler(remoteChannel))
                        clientChannel.pipeline().fireChannelRead(Unpooled.wrappedBuffer(initialBytes))
                        clientChannel.pipeline().fireChannelReadComplete()
                        clientChannel.config().isAutoRead = true
                        remoteChannel.eventLoop().execute {
                            if (remoteChannel.isActive) remoteChannel.config().isAutoRead = true
                        }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "客户端直通 handler 初始化失败: $hostname", e)
                        clientChannel.close()
                        remoteChannel.close()
                    }
                }
            }
        }
    }

    private fun looksLikeHttp(data: ByteArray): Boolean {
        if (data.size < 4) return true // 太短无法判断，先等更多字节
        for (i in 0 until 4) {
            val c = data[i].toInt().toChar()
            if (c !in 'A'..'Z') return false
        }
        return true
    }

    private fun parseSni(data: ByteArray): String? {
        try {
            // TLS record: type(1) version(2) length(2)
            if (data.size < 5 || (data[0].toInt() and 0xFF) != TLS_HANDSHAKE_CONTENT_TYPE) return null
            var pos = 5
            // Handshake: type(1)=ClientHello length(3) version(2) random(32)
            if (pos + 4 > data.size || (data[pos].toInt() and 0xFF) != 0x01) return null
            val helloLen = ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            pos += 4
            val end = minOf(data.size, pos + helloLen)
            pos += 2 + 32
            if (pos >= end) return null

            val sessionIdLen = data[pos].toInt() and 0xFF
            pos += 1 + sessionIdLen
            if (pos + 2 > end) return null

            val cipherLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2 + cipherLen
            if (pos >= end) return null

            val compLen = data[pos].toInt() and 0xFF
            pos += 1 + compLen
            if (pos + 2 > end) return null

            val extTotal = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            val extEnd = minOf(end, pos + extTotal)
            while (pos + 4 <= extEnd) {
                val extType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                val extLen = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                pos += 4
                if (pos + extLen > extEnd) break
                if (extType == 0x0000) {
                    var p = pos
                    if (p + 2 > pos + extLen) break
                    val listLen = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                    p += 2
                    val listEnd = minOf(pos + extLen, p + listLen)
                    while (p + 3 <= listEnd) {
                        val nameType = data[p].toInt() and 0xFF
                        val nameLen = ((data[p + 1].toInt() and 0xFF) shl 8) or (data[p + 2].toInt() and 0xFF)
                        p += 3
                        if (p + nameLen > listEnd) break
                        if (nameType == 0 && nameLen > 0) {
                            return String(data, p, nameLen, Charsets.US_ASCII).lowercase()
                        }
                        p += nameLen
                    }
                }
                pos += extLen
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "解析 SNI 失败: ${e.message}")
        }
        return null
    }

    /**
     * HTTP CONNECT / 明文 HTTP 代理路径（兼容手动代理模式）。
     * iptables REDIRECT 走的是 TransparentFrontend 的透明 TLS 路径。
     */
    private inner class ProxyHandler : SimpleChannelInboundHandler<HttpRequest>() {

        override fun channelRead0(ctx: ChannelHandlerContext, request: HttpRequest) {
            if ("CONNECT".equals(request.method().name(), ignoreCase = true)) {
                handleConnect(ctx, request)
            } else {
                handleHttp(ctx, request)
            }
        }

        private fun handleConnect(ctx: ChannelHandlerContext, request: HttpRequest) {
            val hostPort = request.uri().split(":")
            val hostname = hostPort[0]
            val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443

            if (isGameDomain(hostname)) {
                handleMitmConnect(ctx, hostname, port)
            } else {
                handleDirectConnect(ctx, hostname, port)
            }
        }

        private fun handleMitmConnect(ctx: ChannelHandlerContext, hostname: String, port: Int) {
            AppLog.i(TAG, "CONNECT MITM 拦截: $hostname:$port")
            onGameTrafficDetected?.invoke(hostname)

            val leafResult = certManager.getLeafCertificate(hostname)
            if (leafResult == null) {
                AppLog.e(TAG, "无法生成叶子证书: $hostname")
                ctx.close()
                return
            }
            val serverSslContext = buildServerSslContext(leafResult)
            if (serverSslContext == null) {
                AppLog.e(TAG, "SSL 上下文创建失败: $hostname")
                ctx.close()
                return
            }

            val clientChannel = ctx.channel()
            ctx.writeAndFlush(DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK))

            val connectionParser = GameDataParser().apply {
                onDataParsed = this@CaptureProxyServer.onDataParsed
            }

            val pipeline = ctx.pipeline()
            pipeline.remove(HttpServerCodec::class.java)
            pipeline.remove(HttpObjectAggregator::class.java)
            pipeline.remove(this::class.java)

            clientChannel.config().isAutoRead = false
            pipeline.addLast(serverSslContext.newHandler(ctx.alloc()))

            connectToRemote(clientChannel, hostname, port, onFailed = {
                clientChannel.eventLoop().execute { clientChannel.close() }
            }) { remoteChannel ->
                try {
                    remoteChannel.pipeline().addLast(
                        clientSslContext.newHandler(remoteChannel.alloc(), hostname, port)
                    )
                    remoteChannel.pipeline().addLast(
                        MitmRelayHandler(clientChannel, hostname, connectionParser, isRequest = false)
                    )
                } catch (e: Exception) {
                    AppLog.e(TAG, "远程 TLS handler 初始化失败: $hostname", e)
                    remoteChannel.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                    return@connectToRemote
                }

                clientChannel.eventLoop().execute {
                    try {
                        pipeline.addLast(
                            MitmRelayHandler(remoteChannel, hostname, connectionParser, isRequest = true)
                        )
                        clientChannel.config().isAutoRead = true
                        remoteChannel.eventLoop().execute {
                            if (remoteChannel.isActive) remoteChannel.config().isAutoRead = true
                        }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "客户端 TLS handler 初始化失败: $hostname", e)
                        clientChannel.close()
                        remoteChannel.close()
                    }
                }
            }
        }

        private fun handleDirectConnect(ctx: ChannelHandlerContext, hostname: String, port: Int) {
            val clientChannel = ctx.channel()
            ctx.writeAndFlush(DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK))

            val pipeline = ctx.pipeline()
            pipeline.remove(HttpServerCodec::class.java)
            pipeline.remove(HttpObjectAggregator::class.java)
            pipeline.remove(this::class.java)
            clientChannel.config().isAutoRead = false

            connectToRemote(clientChannel, hostname, port, onFailed = {
                clientChannel.eventLoop().execute { clientChannel.close() }
            }) { remoteChannel ->
                try {
                    remoteChannel.pipeline().addLast(RelayHandler(clientChannel))
                } catch (e: Exception) {
                    remoteChannel.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                    return@connectToRemote
                }
                clientChannel.eventLoop().execute {
                    pipeline.addLast(RelayHandler(remoteChannel))
                    clientChannel.config().isAutoRead = true
                    remoteChannel.eventLoop().execute {
                        if (remoteChannel.isActive) remoteChannel.config().isAutoRead = true
                    }
                }
            }
        }

        private fun handleHttp(ctx: ChannelHandlerContext, request: HttpRequest) {
            val host = request.headers().get("Host") ?: ""
            val hostname = host.split(":")[0]
            if (hostname.isEmpty()) {
                AppLog.w(TAG, "HTTP 请求缺少 Host 头")
                ctx.close()
                return
            }
            val port = host.split(":").getOrNull(1)?.toIntOrNull() ?: 80
            val clientChannel = ctx.channel()
            val retainedRequest = (request as? FullHttpRequest)?.retain() ?: request

            connectToRemote(clientChannel, hostname, port, onFailed = {
                clientChannel.eventLoop().execute { clientChannel.close() }
            }) { remoteChannel ->
                try {
                    remoteChannel.pipeline().addLast(HttpClientCodec())
                    remoteChannel.pipeline().addLast(RelayHandler(clientChannel))
                } catch (e: Exception) {
                    remoteChannel.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                    return@connectToRemote
                }
                clientChannel.eventLoop().execute {
                    ctx.pipeline().remove(this::class.java)
                    ctx.pipeline().addLast(RelayHandler(remoteChannel))
                    remoteChannel.writeAndFlush(retainedRequest)
                    remoteChannel.eventLoop().execute {
                        if (remoteChannel.isActive) remoteChannel.config().isAutoRead = true
                    }
                }
            }
        }
    }

    private fun connectToRemote(
        clientChannel: Channel,
        hostname: String,
        port: Int,
        onFailed: (() -> Unit)? = null,
        onConnected: (Channel) -> Unit
    ) {
        val bootstrap = Bootstrap()
        bootstrap.group(workerGroup!!)
            .resolver(SAFE_RESOLVER)
            .channel(NioSocketChannel::class.java)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
            .option(ChannelOption.AUTO_READ, false)
            .handler(object : ChannelInitializer<SocketChannel>() {
                override fun initChannel(ch: SocketChannel) {}
            })

        val future = bootstrap.connect(hostname, port)
        future.addListener { f ->
            if (f.isSuccess) {
                val remote = future.channel()
                try {
                    // 在 remote channel 的 EventLoop 线程回调，由调用方安装 handler 后自行开启 autoRead
                    onConnected(remote)
                } catch (e: Exception) {
                    AppLog.e(TAG, "远程连接初始化异常: $hostname:$port", e)
                    remote.close()
                    clientChannel.eventLoop().execute { clientChannel.close() }
                }
            } else {
                AppLog.e(TAG, "连接远程服务器失败: $hostname:$port (${f.cause()?.message})")
                future.channel().close()
                onFailed?.invoke()
            }
        }
    }

    private fun buildServerSslContext(leafResult: CertificateManager.LeafCertResult): SslContext? {
        return try {
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            keyStore.load(null, null)
            val certChain = arrayOf(leafResult.certificate, certManager.caCertificate!!)
            keyStore.setKeyEntry("proxy", leafResult.keyPair.private, charArrayOf(), certChain)

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, charArrayOf())

            SslContextBuilder.forServer(kmf)
                .build()
        } catch (e: Exception) {
            AppLog.e(TAG, "构建 SSL 上下文失败", e)
            null
        }
    }

    private class RelayHandler(private val relayChannel: Channel) : SimpleChannelInboundHandler<ByteBuf>() {
        override fun channelRead0(ctx: ChannelHandlerContext, msg: ByteBuf) {
            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(msg.retain())
            }
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE)
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            AppLog.d(TAG, "直通转发异常(${cause.javaClass.simpleName}: ${cause.message})")
            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE)
            }
        }
    }

    private class MitmRelayHandler(
        private val relayChannel: Channel,
        private val hostname: String,
        private val parser: GameDataParser,
        private val isRequest: Boolean
    ) : SimpleChannelInboundHandler<ByteBuf>() {

        override fun channelRead0(ctx: ChannelHandlerContext, msg: ByteBuf) {
            val bytes = ByteArray(msg.readableBytes())
            msg.getBytes(msg.readerIndex(), bytes)
            AppLog.d(TAG, "MITM 明文流量($hostname, request=$isRequest): ${bytes.size} 字节")
            logSampleOnce(bytes)

            // 解析失败绝不能影响流量转发：否则游戏会把连接重置当成「无法连接网络」
            try {
                if (!isRequest) {
                    parser.processResponse(bytes, hostname)
                } else {
                    parser.processRequest(bytes, hostname)
                }
            } catch (e: Throwable) {
                AppLog.w(TAG, "游戏数据解析异常（已忽略并继续转发）: $hostname (${e.javaClass.simpleName}: ${e.message})")
            }

            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(msg.retain())
            }
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            // 先把已写入缓冲区的数据发完再关闭，避免响应被截断
            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE)
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            val msg = cause.message.orEmpty()
            val benign = cause is javax.net.ssl.SSLException &&
                (msg.contains("EOFException") || msg.contains("Broken pipe") || msg.contains("Connection reset"))
            if (!benign) {
                AppLog.d(TAG, "MITM 转发异常($hostname, request=$isRequest): ${cause.javaClass.simpleName}: $msg")
            }
            if (relayChannel.isActive) {
                relayChannel.writeAndFlush(Unpooled.EMPTY_BUFFER)
                    .addListener(ChannelFutureListener.CLOSE)
            }
        }

        private fun logSampleOnce(bytes: ByteArray) {
            if (!hostname.endsWith("qpyou.cn") && !hostname.endsWith("withhive.com")) return
            val key = "$hostname-$isRequest"
            if (!sampleLogged.add(key)) return
            val preview = String(bytes, 0, minOf(320, bytes.size), Charsets.ISO_8859_1)
            AppLog.i(TAG, "样例明文($hostname, request=$isRequest, ${bytes.size}B): $preview")
        }

        companion object {
            private val sampleLogged = java.util.Collections.synchronizedSet(HashSet<String>())
        }
    }
}

private const val TLS_HANDSHAKE_CONTENT_TYPE = 0x16
