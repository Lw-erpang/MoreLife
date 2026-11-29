package app.morelife.dash

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import app.morelife.core.Config
import app.morelife.core.LinkState
import app.morelife.core.Stage
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import app.morelife.net.WifiBikeLink
import app.morelife.video.VideoEngine
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 仪表侧会话（春风 MotoPlay / PXC）。
 *
 * 手机是服务端：本地监听 10920/10921/10922，仪表回连；同时主动探测仪表 10930。
 * 任一端异常都通过 supervisor 重建整个端点，不留“假连接”状态。
 */
class DashSession(
    private val context: Context,
    private val engine: VideoEngine,
    private val wifi: WifiBikeLink,
    private val log: (String) -> Unit,
) {
    private companion object {
        const val PORT_DATA = 10920
        const val PORT_MEDIA = 10921
        const val PORT_CTRL = 10922
        const val PORT_PROBE = 10930
        val LISTEN_PORTS = intArrayOf(PORT_DATA, PORT_MEDIA, PORT_CTRL)

        const val PROBE_CONNECT_MS = 900
        const val PROBE_READ_MS = 1_200
        const val PROBE_SCAN_CONNECT_MS = 500
        const val PROBE_SCAN_READ_MS = 700
        const val PROBE_SCAN_THREADS = 20
        const val PROBE_SCAN_LIMIT_MS = 18_000L
    }

    private val running = AtomicBoolean(false)
    private val rearming = AtomicBoolean(false)

    /** 连续同因重建的计数：仪表在没画面时会以固定周期反复断开重连，日志要有“第几次”。 */
    @Volatile
    private var rearmReason = ""

    @Volatile
    private var rearmStreak = 0
    private val clients = Collections.synchronizedList(ArrayList<Socket>())
    private val servers = ArrayList<ServerSocket>()
    private val heartbeats = Collections.synchronizedList(ArrayList<Thread>())
    private val live = AtomicInteger(0)
    private val cycleLock = Any()
    private val mediaHeader = ByteArray(MediaHeader.SIZE)

    @Volatile
    private var network: Network? = null

    @Volatile
    private var localIp: Inet4Address? = null

    @Volatile
    private var gatewayCandidates: List<String> = emptyList()

    @Volatile
    private var captureSeen = false

    @Volatile
    private var servedFrames = 0L
    private var emptyPulls = 0

    @Volatile
    private var lastBikeAt = 0L

    @Volatile
    private var lastActivityAt = 0L

    @Volatile
    private var lastPullAt = 0L

    @Volatile
    private var lastProbeAt = 0L

    @Volatile
    var targetWidth = 0
        private set

    @Volatile
    var targetHeight = 0
        private set

    val targetKnown: Boolean get() = targetWidth > 0 && targetHeight > 0

    fun start() {
        if (!running.compareAndSet(false, true)) return
        LinkState.setDash("正在启动", Stage.WAIT)
        worker("morelife-dash-start") {
            try {
                if (!bindBikeNetwork()) {
                    LinkState.setDash("等待车辆 Wi-Fi", Stage.WAIT)
                } else {
                    log("[PXC] 本机 ${localIp?.hostAddress} 候选网关 $gatewayCandidates")
                    listen()
                    probe()
                }
            } catch (error: Exception) {
                log("[PXC] 启动失败 ${error.javaClass.simpleName}: ${error.message}")
                LinkState.setDash("启动失败", Stage.ERROR)
                synchronized(cycleLock) { closeConnections() }
            }
            supervisor()
        }
    }

    private fun bindBikeNetwork(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val net = wifi.network ?: manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(net) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val properties = manager.getLinkProperties(net) ?: return false
        val ip = properties.linkAddresses
            .map(LinkAddress::getAddress)
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress } ?: return false

        // 仪表热点常常没有真正的默认路由，0.0.0.0 会被误当成网关，
        // 探测它只会回到手机自己；这里优先用 DHCP 服务器，再退到同网段 .1。
        val routeGateway = properties.routes.firstOrNull { it.isDefaultRoute }?.gateway as? Inet4Address
        val dhcpGateway = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            properties.dhcpServerAddress as? Inet4Address
        } else {
            null
        }
        val derived = gatewayFromLocalIp(ip)
        gatewayCandidates = listOfNotNull(routeGateway, dhcpGateway, derived)
            .filter { !it.isAnyLocalAddress && !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
            .distinct()

        network = net
        localIp = ip
        if (gatewayCandidates.isEmpty()) {
            val fallback = derived.hostAddress ?: return false
            gatewayCandidates = listOf(fallback)
        }
        return true
    }

    private fun gatewayFromLocalIp(ip: Inet4Address): Inet4Address {
        val bytes = ip.address
        return InetAddress.getByAddress(byteArrayOf(bytes[0], bytes[1], bytes[2], 1)) as Inet4Address
    }

    private fun listen() {
        val ip = localIp ?: return
        for (port in LISTEN_PORTS) {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(ip, port), 50)
            }
            servers += server
            worker("morelife-accept-$port") {
                while (running.get()) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    clients += socket
                    live.incrementAndGet()
                    lastBikeAt = SystemClock.elapsedRealtime()
                    lastActivityAt = lastBikeAt
                    log("[PXC] 仪表已连接 :$port")
                    LinkState.setDash("仪表已连接 :$port", Stage.OK)
                    worker("morelife-conn-$port") {
                        try {
                            if (port == PORT_CTRL) controlLoop(socket) else mediaLoop(socket)
                        } catch (error: Exception) {
                            log("[PXC] :$port 断开 ${error.javaClass.simpleName}: ${error.message}")
                        } finally {
                            clients.remove(socket)
                            live.decrementAndGet()
                            runCatching { socket.close() }
                            if (running.get() && live.get() == 0) {
                                engine.onDashDisconnected()
                                LinkState.setDash("仪表连接断开，准备重连", Stage.ERROR)
                            }
                        }
                    }
                }
            }
        }
        log("[PXC] 监听 ${LISTEN_PORTS.joinToString()} @ ${ip.hostAddress}")
        LinkState.setDash("等待仪表连接", Stage.WAIT)
    }

    /** 主动探测：先试历史地址与网关，再扫同网段 /24。 */
    private fun probe() {
        val net = network ?: return
        val phoneIp = localIp?.hostAddress ?: return
        lastProbeAt = SystemClock.elapsedRealtime()
        val cached = IpBook.load(context, Config.bikeSsid.ifBlank { wifi.ssid })
        val hinted = Config.dashHost.takeIf { it.isNotBlank() }
        val ordered = IpCandidates.ordered(cached, gatewayCandidates, phoneIp)
        val preferred = IpCandidates.ordered(
            listOfNotNull(hinted) + cached,
            gatewayCandidates,
            null,
        )

        for (ip in preferred) {
            if (!running.get()) return
            if (probeOnce(net, ip, PROBE_CONNECT_MS, PROBE_READ_MS)) {
                onProbeAccepted(ip)
                return
            }
        }

        val rest = ordered.filterNot { it in preferred }
        if (rest.isNotEmpty()) {
            log("[PXC] 扫描同网段 ${rest.size} 个地址")
            val hit = AtomicReference<String?>(null)
            val pool = Executors.newFixedThreadPool(minOf(PROBE_SCAN_THREADS, rest.size))
            try {
                rest.forEach { ip ->
                    pool.execute {
                        if (!running.get() || hit.get() != null) return@execute
                        if (probeOnce(net, ip, PROBE_SCAN_CONNECT_MS, PROBE_SCAN_READ_MS)) {
                            hit.compareAndSet(null, ip)
                        }
                    }
                }
                val deadline = SystemClock.elapsedRealtime() + PROBE_SCAN_LIMIT_MS
                while (hit.get() == null && running.get() && SystemClock.elapsedRealtime() < deadline) {
                    if (!sleepQuietly(100L)) break
                }
            } finally {
                pool.shutdownNow()
            }
            hit.get()?.let {
                onProbeAccepted(it)
                return
            }
        }

        log("[PXC] 未发现仪表 MotoPlay 服务")
        LinkState.setDash("未发现仪表，保持互联页面后自动重试", Stage.ERROR)
    }

    private fun probeOnce(net: Network, ip: String, connectMs: Int, readMs: Int): Boolean {
        val socket = try {
            net.socketFactory.createSocket()
        } catch (_: Exception) {
            return false
        }
        return try {
            socket.connect(InetSocketAddress(ip, PORT_PROBE), connectMs)
            socket.soTimeout = readMs
            val json = """{"phoneType":"Android","packageName":"app.morelife"}"""
            PxcFrame(PxcFrame.CMD_PROBE, json.toByteArray(Charsets.UTF_8))
                .write(socket.getOutputStream())
            val reply = PxcFrame.read(socket.getInputStream()) ?: return false
            reply.cmd == PxcFrame.CMD_PROBE_ACK
        } catch (_: Exception) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun onProbeAccepted(ip: String) {
        IpBook.remember(context, Config.bikeSsid.ifBlank { wifi.ssid }, ip)
        log("[PXC] 仪表响应探测 $ip")
        LinkState.setDash("已发现仪表 $ip，等待握手", Stage.WAIT)
    }

    private fun controlLoop(socket: Socket) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        while (running.get()) {
            val frame = PxcFrame.read(input) ?: break
            lastActivityAt = SystemClock.elapsedRealtime()
            handleControl(frame, out)
        }
    }

    private fun handleControl(frame: PxcFrame, out: OutputStream) {
        when (frame.cmd) {
            PxcFrame.CMD_CHANNEL_CAR_CTRL,
            PxcFrame.CMD_CHANNEL_CAR_DATA,
            -> {
                PxcFrame(frame.cmd + 1, ByteArray(0)).write(out)
                startHeartbeat(out)
            }

            PxcFrame.CMD_CLIENT_INFO -> replyClientInfo(frame, out)
            PxcFrame.CMD_CHECK_SN -> replyCheckSn(frame, out)
            PxcFrame.CMD_QUERY_SPEED -> PxcFrame(PxcFrame.CMD_QUERY_SPEED_ACK, ByteArray(0)).write(out)
            PxcFrame.CMD_HEARTBEAT -> PxcFrame(PxcFrame.CMD_HEARTBEAT_ACK, ByteArray(0)).write(out)
            PxcFrame.CMD_TIME_SYNC -> PxcFrame(PxcFrame.CMD_TIME_SYNC_ACK, TimeSync.now()).write(out)
            PxcFrame.CMD_QUERY_TIME -> PxcFrame(PxcFrame.CMD_QUERY_TIME_ACK, TimeSync.now()).write(out)
            PxcFrame.CMD_LOG_REPORT,
            PxcFrame.CMD_OTA_FTP_INFO,
            PxcFrame.CMD_MEDIA_FEATURE,
            PxcFrame.CMD_SOCK_SERVER_INFO,
            -> PxcFrame(frame.cmd + 1, ByteArray(0)).write(out)
        }
    }

    private fun replyClientInfo(frame: PxcFrame, out: OutputStream) {
        DashIdentity.init(context)
        val bike = runCatching { JSONObject(String(frame.payload, Charsets.UTF_8)) }.getOrNull()
        val huid = bike?.optString("HUID")?.ifBlank { null }
        val reply = JSONObject().apply {
            put("pxcVersion", "1.0.2")
            put("phoneUUID", DashIdentity.phoneUuid)
            put("phoneBrand", Build.BRAND)
            put("phoneModel", Build.MODEL)
            put("phoneOs", "Android")
            put("phoneOsVersion", Build.VERSION.SDK_INT.toString())
            put("package", context.packageName)
            put("versionCode", 1)
            put("token", 0)
            put("pubkey", DashIdentity.publicKeyBase64)
            put("encryptedHUID", huid?.let(DashIdentity::encryptHuid).orEmpty())
            put("bluetoothName", "MoreLife")
            put("supportH264IFrame", true)
            put("supportFunction", 0)
            put("supportSyncCorrectTime", false)
            // 仪表把它 ×1000 当作反向通道读超时；不填会退回 9s，弱信号下容易掉线
            put("socketTimeoutPeriodWifi", 15)
            put("appVersionFingerPrint", "morelife")
        }
        PxcFrame(PxcFrame.CMD_CLIENT_INFO_ACK, reply.toString().toByteArray(Charsets.UTF_8)).write(out)
        log("[PXC] CLIENT_INFO 已回复（key ${if (DashIdentity.ready) "ok" else "缺失"}）")
    }

    private fun replyCheckSn(frame: PxcFrame, out: OutputStream) {
        val sn = runCatching {
            JSONObject(String(frame.payload, Charsets.UTF_8)).optString("sn")
        }.getOrDefault("")
        PxcFrame(PxcFrame.CMD_CHECK_SN_ACK, ByteArray(0)).write(out)
        val result = JSONObject().apply {
            put("isOk", true)
            put("errCode", 0)
            put("errMsg", "")
            put("id", sn)
            put("client_set", "easy_conn")
        }
        PxcFrame(PxcFrame.CMD_CHECK_SN_RESULT, result.toString().toByteArray(Charsets.UTF_8)).write(out)
        log("[PXC] CHECK_SN 通过")
    }

    private fun startHeartbeat(out: OutputStream) {
        val job = worker("morelife-pxc-heartbeat") {
            while (running.get()) {
                // 这个 sleep 就是之前闪退的元凶：closeConnections() 会 interrupt 心跳线程
                if (!sleepQuietly(2_000)) break
                try {
                    PxcFrame(PxcFrame.CMD_HEARTBEAT, ByteArray(0)).write(out)
                } catch (_: Exception) {
                    break
                }
            }
        }
        heartbeats += job
    }

    private fun mediaLoop(socket: Socket) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        while (running.get()) {
            val frame = MediaHeader.read(input, mediaHeader) ?: break
            lastActivityAt = SystemClock.elapsedRealtime()
            handleMedia(frame.first, frame.second, out)
        }
    }

    private fun handleMedia(cmd: Int, body: ByteArray, out: OutputStream) {
        when (cmd) {
            // 0x10 协商画布：车机给尺寸，我们回“实际会发出去的尺寸”
            16 -> {
                val requestWidth = if (body.size >= 2) MediaHeader.le16(body, 0) else Config.fallbackWidth
                val requestHeight = if (body.size >= 4) MediaHeader.le16(body, 2) else Config.fallbackHeight
                val fpsHint = if (body.size >= 5) {
                    (body[4].toInt() and 0xff).takeIf { it in 15..60 } ?: Config.targetFps
                } else {
                    Config.targetFps
                }
                captureSeen = true
                targetWidth = requestWidth
                targetHeight = requestHeight

                val actual = engine.resolveCaptureSize(requestWidth, requestHeight, fpsHint)

                val reply = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                reply.putInt(0, 2) // 编码器：H.264
                reply.putShort(4, actual[0].toShort())
                reply.putShort(6, actual[1].toShort())
                reply.put(8, if (body.size >= 30) body[29] else 0)
                MediaHeader.write(out, 17, reply.array())
                log("[PXC] 车机画布 ${requestWidth}x$requestHeight → 实发 ${actual[0]}x${actual[1]}")
            }

            48 -> MediaHeader.write(
                out, 49,
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 3).putInt(4, 1).array(),
            )

            64 -> MediaHeader.write(out, 65, null)

            96 -> {
                // 扩展配置：官方 SDK 会解析 safeArea 并回 viewAreaConfig。
                // 这里显式声明“不裁剪”，画面交给仪表自己叠加原生 HUD。
                MediaHeader.write(out, 97, """{"viewAreaConfig":{"state":0}}""".toByteArray(Charsets.UTF_8))
                log("[PXC] 扩展配置已应答（viewAreaConfig.state=0）")
            }

            112 -> {
                engine.onDashStreamStart()
                MediaHeader.write(out, 113, null)
                log("[PXC] 仪表请求画面")
                LinkState.setDash("仪表请求画面", Stage.OK)
            }

            114 -> {
                lastPullAt = SystemClock.elapsedRealtime()
                val frame = engine.pollDashFrame(1_500)
                if (frame != null) {
                    val size = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(0, frame.size).array()
                    synchronized(out) {
                        out.write(size)
                        out.write(frame)
                        out.flush()
                    }
                    servedFrames++
                    emptyPulls = 0
                    // 首帧和每次数量里程碑都留痕迹：黑屏时能立刻分清“没发”还是“发了没解出来”
                    if (servedFrames == 1L) {
                        log("[PXC] 首帧已发送 ${frame.size}B")
                    } else if (servedFrames % 250L == 0L) {
                        log("[PXC] 已投送 $servedFrames 帧，最新 ${frame.size}B")
                    }
                    if (servedFrames % 50L == 1L) {
                        LinkState.setStream("投送中 · ${servedFrames} 帧", Stage.OK)
                        LinkState.setDash("投送中 · ${servedFrames} 帧", Stage.OK)
                    }
                } else {
                    emptyPulls++
                    if (emptyPulls == 1 || emptyPulls % 20 == 0) {
                        log("[PXC] 仪表拉帧但暂无新帧（连续 $emptyPulls 次，hub=${engine.hub.queued()} 待关键帧=${engine.hub.awaitingKeyFrame}）")
                    }
                }
            }
        }
    }

    private fun supervisor() {
        while (running.get()) {
            if (!sleepQuietly(2_000)) return
            if (!running.get()) return
            val now = SystemClock.elapsedRealtime()
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val active = wifi.network ?: manager.activeNetwork
            val capabilities = active?.let(manager::getNetworkCapabilities)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                LinkState.setDash("等待车辆 Wi-Fi", Stage.WAIT)
                continue
            }
            val properties = active?.let(manager::getLinkProperties)
            val currentIp = properties?.linkAddresses
                ?.map(LinkAddress::getAddress)
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress }
            if (currentIp == null) {
                rearm("Wi-Fi 地址丢失", 2_000L)
                continue
            }
            if (localIp == null || currentIp.hostAddress != localIp?.hostAddress) {
                rearm("Wi-Fi 地址变化", 500L)
                continue
            }
            val listenerClosed = synchronized(cycleLock) {
                servers.isEmpty() || servers.any { it.isClosed }
            }
            if (listenerClosed) {
                rearm("监听端口已关闭", 1_000L)
                continue
            }
            if (live.get() == 0 && lastBikeAt > 0 && now - lastBikeAt > 5_000) {
                rearm("仪表断开", 1_500L)
                continue
            }
            if (captureSeen && servedFrames > 0 && live.get() > 0 &&
                lastActivityAt > 0 && now - lastActivityAt > 20_000
            ) {
                rearm("仪表长时间无请求", 1_000L)
                continue
            }
            if (captureSeen && servedFrames > 0 && lastPullAt > 0 && now - lastPullAt > 12_000) {
                rearm("拉帧停滞", 1_000L)
                continue
            }
            if (live.get() == 0 && now - lastProbeAt > 10_000) {
                worker("morelife-pxc-reprobe") { probe() }
            }
        }
    }

    private fun rearm(reason: String, delayMs: Long) {
        if (!running.get() || !rearming.compareAndSet(false, true)) return
        worker("morelife-pxc-rearm") {
            try {
                val streak = if (reason == rearmReason) rearmStreak + 1 else 1
                rearmReason = reason
                rearmStreak = streak
                log("[PXC] 重建链路：$reason（第 $streak 次）")
                LinkState.setDash("链路重连：$reason", Stage.WAIT)
                synchronized(cycleLock) {
                    closeConnections()
                    captureSeen = false
                    servedFrames = 0
                    lastPullAt = 0
                    engine.onDashDisconnected()
                }
                // 等待放到锁外：stop() 也要拿 cycleLock，持锁 sleep 会让“停止投屏”卡住
                if (!sleepQuietly(delayMs)) return@worker
                if (!running.get()) return@worker
                synchronized(cycleLock) {
                    if (!running.get()) return@synchronized
                    if (!bindBikeNetwork()) {
                        LinkState.setDash("等待车辆 Wi-Fi", Stage.WAIT)
                        return@synchronized
                    }
                    listen()
                    probe()
                }
            } catch (error: Exception) {
                log("[PXC] 重建失败 ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                rearming.set(false)
            }
        }
    }

    private fun closeConnections() {
        synchronized(clients) {
            clients.toList().forEach { runCatching { it.close() } }
            clients.clear()
        }
        servers.forEach { runCatching { it.close() } }
        servers.clear()
        synchronized(heartbeats) {
            heartbeats.forEach(Thread::interrupt)
            heartbeats.clear()
        }
        live.set(0)
        lastBikeAt = 0
        lastActivityAt = 0
    }

    fun stop() {
        running.set(false)
        synchronized(cycleLock) { closeConnections() }
        engine.onDashDisconnected()
        LinkState.setDash("已停止", Stage.OFF)
    }
}
