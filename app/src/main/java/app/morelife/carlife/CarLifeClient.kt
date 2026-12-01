package app.morelife.carlife

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import app.morelife.core.LinkState
import app.morelife.audio.AudioOut
import app.morelife.core.Stage
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import app.morelife.video.VideoEngine
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 连本机 CarLife 发送端，把 H.264 流交给 [VideoEngine]。
 *
 * 只走回环端口：发送端 App 必须停在“无线连接”页。这也是为什么手机上
 * 用系统自带 CarWith 就够——它内置了 CarLife 组件。
 */
class CarLifeClient(
    private val context: Context,
    private val engine: VideoEngine,
    private val log: (String) -> Unit,
    private val sizeProvider: () -> IntArray,
) {
    private companion object {
        const val CONNECT_TIMEOUT_MS = 1_500
        const val VERSION_TIMEOUT_MS = 15_000L
        const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        const val MAX_AUDIO_BYTES = 2 * 1024 * 1024
        const val MAX_PLAY_BYTES = 256 * 1024
        const val STARTUP_TIMEOUT_MS = 60_000L
        const val SIZE_WAIT_MS = 6_000L
    }

    private val running = AtomicBoolean(false)
    private val sessionDown = AtomicBoolean(false)
    private val sockets = ConcurrentHashMap<Int, Socket>()
    private val writeLock = Any()
    private val touchLock = ReentrantLock()
    private val touchSignal = touchLock.newCondition()
    private val touchQueue = ArrayDeque<TouchEvent>()

    /** 车机没有喇叭：媒体音频解码后在手机上出（外放或已连的蓝牙）。 */
    private val audio = AudioOut(context)

    @Volatile
    private var cmdOut: OutputStream? = null

    @Volatile
    private var touchOut: OutputStream? = null

    @Volatile
    private var touchWorker: Thread? = null

    @Volatile
    private var videoDead = false

    @Volatile
    private var versionMatched = false

    @Volatile
    private var featureAcked = false

    @Volatile
    private var starterScheduled = false

    @Volatile
    private var lastFrameAt = 0L

    @Volatile
    private var lastNudgeAt = 0L

    @Volatile
    private var requestedWidth = 1024

    @Volatile
    private var requestedHeight = 515

    @Volatile
    private var requestedFps = 25

    @Volatile
    private var streamWidth = 0

    @Volatile
    private var streamHeight = 0

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        LinkState.setSender("正在寻找 CarLife 发送端", Stage.WAIT)
        startTouchWorker()
        worker("morelife-carlife-session") { sessionLoop() }
    }

    private fun sessionLoop() {
        val startedAt = SystemClock.elapsedRealtime()
        var failures = 0
        var warned = false
        var everConnected = false
        while (running.get()) {
            var giveUp = false
            try {
                if (connectSession()) {
                    failures = 0
                    warned = false
                    everConnected = true
                    waitForSession()
                } else {
                    failures++
                    val sender = SenderDetector.detect(context)
                    if (sender == null) {
                        log("[C+] 未检测到 CarLife 发送端")
                        LinkState.setSender("请安装/启用小米 CarWith 或百度 CarLife+", Stage.ERROR)
                        giveUp = true
                    } else if (!warned && SystemClock.elapsedRealtime() - startedAt > STARTUP_TIMEOUT_MS) {
                        warned = true
                        log("[C+] 回环端口未出现")
                        LinkState.setSender("在${sender}里进入“无线连接”", Stage.ERROR)
                    }
                }
            } catch (error: Exception) {
                if (running.get()) log("[C+] 会话异常 ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                closeSession()
                if (giveUp) {
                    running.set(false)
                } else if (running.get()) {
                    if (everConnected) {
                        LinkState.setSender("发送端断开，重连中", Stage.ERROR)
                    } else {
                        // 还没连上过：这是“等你在发送端里点无线连接”，不是错误
                        LinkState.setSender("等待发送端进入“无线连接”", Stage.WAIT)
                    }
                }
            }
            if (!running.get()) break
            if (!sleepQuietly(if (failures < 3) 1_500L else 5_000L)) break
        }
        LinkState.setSender("已停止", Stage.OFF)
    }

    private fun connectSession(): Boolean {
        closeSession()
        sessionDown.set(false)
        versionMatched = false
        featureAcked = false
        starterScheduled = false
        videoDead = false
        applyRequestedSize()

        log("[C+] 探测 CarLife 回环端口…")
        for (port in CarLifeWire.PORTS) {
            try {
                sockets[port] = connectLoopback(port)
            } catch (error: Exception) {
                if (port == CarLifeWire.PORT_CMD) {
                    log("[C+] :$port 未就绪（${error.javaClass.simpleName}）")
                }
            }
        }
        val cmd = sockets[CarLifeWire.PORT_CMD] ?: return false
        cmdOut = cmd.getOutputStream()
        touchOut = sockets[CarLifeWire.PORT_TOUCH]?.getOutputStream()
        log("[C+] 发送端已连接")
        LinkState.setSender("发送端已连接，正在握手", Stage.WAIT)

        worker("morelife-carlife-cmd") { readCommands(cmd.getInputStream()) }
        sockets[CarLifeWire.PORT_VIDEO]?.let { socket ->
            worker("morelife-carlife-video") { readVideo(socket) }
        }
        videoDead = sockets[CarLifeWire.PORT_VIDEO] == null
        sockets[CarLifeWire.PORT_MEDIA]?.let { socket ->
            worker("morelife-carlife-media") { drainAudio(socket, "media") }
        }
        sockets[CarLifeWire.PORT_TTS]?.let { socket ->
            worker("morelife-carlife-tts") { drainAudio(socket, "tts") }
        }
        worker("morelife-carlife-heartbeat") { heartbeatLoop() }
        worker("morelife-carlife-watch") { watchdogLoop() }

        val deadline = SystemClock.elapsedRealtime() + VERSION_TIMEOUT_MS
        while (running.get() && !sessionDown.get() && !versionMatched &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            send(CarLifeWire.HU_PROTOCOL_VERSION, CarLifeWire.version())
            if (!sleepQuietly(1_200)) break
        }
        if (!versionMatched) {
            log("[C+] 协议版本协商超时")
            return false
        }
        log("[C+] 协议 3.0 已匹配")
        LinkState.setSender("协议已匹配，等待画面", Stage.WAIT)
        return true
    }

    private fun applyRequestedSize() {
        val size = sizeProvider()
        if (size.size >= 2 && size[0] > 0 && size[1] > 0) {
            requestedWidth = size[0]
            requestedHeight = size[1]
            if (size.size >= 3 && size[2] > 0) requestedFps = size[2]
        }
    }

    private fun waitForSession() {
        while (running.get() && !sessionDown.get()) {
            if (!sleepQuietly(500)) break
        }
        log("[C+] CarLife 会话结束")
    }

    private fun readCommands(input: InputStream) {
        val data = DataInputStream(input)
        try {
            while (running.get() && !sessionDown.get()) {
                val header = ByteArray(8)
                data.readFully(header)
                val length = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
                val type = readU32(header, 4)
                if (length < 0 || length > MAX_FRAME_BYTES) throw IllegalStateException("命令长度异常 $length")
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                handleCommand(type, payload)
            }
        } catch (error: Exception) {
            if (running.get() && !sessionDown.get()) log("[C+] 控制通道关闭 ${error.message}")
        } finally {
            sessionDown.set(true)
        }
    }

    private fun handleCommand(type: Int, payload: ByteArray) {
        when (type) {
            CarLifeWire.MD_VERSION_MATCH -> {
                versionMatched = true
                send(CarLifeWire.HU_STATISTICS, CarLifeWire.statistics())
            }

            CarLifeWire.MD_INFO -> {
                log("[C+] 发送端信息 ${payload.size} 字节")
                send(CarLifeWire.HU_INFO, CarLifeWire.headUnitInfo("${requestedWidth}x$requestedHeight"))
                scheduleFeatureAndEncoder()
            }

            CarLifeWire.MD_MODULE_STATUS -> {
                val modules = CarLifeWire.parseModuleStatus(payload)
                if (modules.isNotEmpty() && modules.any { it.second == 0 }) {
                    send(CarLifeWire.HU_MODULE_CONTROL, CarLifeWire.moduleControl(modules.map { it.first }))
                }
            }

            CarLifeWire.MD_FEATURE_CONFIG_DONE -> {
                featureAcked = true
                log("[C+] 发送端接受特性配置")
            }

            CarLifeWire.MD_VIDEO_ENC_INIT -> {
                val fields = CarLifeWire.readVarints(payload)
                val width = fields[1]?.toInt() ?: requestedWidth
                val height = fields[2]?.toInt() ?: requestedHeight
                val fps = fields[3]?.toInt()?.takeIf { it > 0 } ?: requestedFps
                log("[C+] 编码器确认 ${width}x$height@$fps")
                LinkState.setSender("发送端编码 ${width}x$height@$fps", Stage.OK)
                send(CarLifeWire.VIDEO_ENC_START, ByteArray(0))
            }

            CarLifeWire.VIDEO_ENC_DONE -> sendEncoderInit("重发编码器初始化")

            else -> if (CarLifeWire.ignored(type)) log("[C+] 忽略 0x${type.toString(16)}")
        }
    }

    private fun scheduleFeatureAndEncoder() {
        if (starterScheduled) return
        starterScheduled = true
        worker("morelife-carlife-init") {
            if (!sleepQuietly(250)) return@worker
            if (!running.get() || sessionDown.get()) return@worker
            // 车机还没告诉我们画布尺寸时，等一小会儿，避免按错误尺寸请求后又要重来
            val deadline = SystemClock.elapsedRealtime() + SIZE_WAIT_MS
            while (running.get() && !sessionDown.get() &&
                sizeProvider()[0] <= 0 && SystemClock.elapsedRealtime() < deadline
            ) {
                applyRequestedSize()
                if (!sleepQuietly(200)) return@worker
            }
            applyRequestedSize()
            send(CarLifeWire.HU_FEATURE_CONFIG, CarLifeWire.featureConfig())
            val featureDeadline = SystemClock.elapsedRealtime() + 3_000
            while (running.get() && !featureAcked && SystemClock.elapsedRealtime() < featureDeadline) {
                if (!sleepQuietly(50)) return@worker
            }
            sendEncoderInit("首次请求编码")
        }
    }

    private fun sendEncoderInit(reason: String) {
        if (!running.get() || sessionDown.get()) return
        log("[C+] 请求画面 ${requestedWidth}x$requestedHeight@$requestedFps（$reason）")
        send(
            CarLifeWire.HU_VIDEO_ENC_INIT,
            CarLifeWire.videoEncoderInfo(requestedWidth, requestedHeight, requestedFps),
        )
    }

    /** 车机画布尺寸变了，要求发送端按新尺寸重新编码。 */
    fun renegotiate(width: Int, height: Int, fps: Int) {
        if (!running.get() || sessionDown.get()) return
        if (width <= 0 || height <= 0) return
        if (width == requestedWidth && height == requestedHeight) return
        requestedWidth = width
        requestedHeight = height
        requestedFps = fps.coerceIn(15, 60)
        sendEncoderInit("按车机画布重协商")
    }

    fun requestKeyframe() = sendEncoderInit("关键帧请求")

    private fun readVideo(socket: Socket) {
        val data = DataInputStream(socket.getInputStream())
        try {
            while (running.get() && !sessionDown.get()) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                if (length <= 0 || length > MAX_FRAME_BYTES) {
                    log("[C+] 视频帧长度异常 $length")
                    break
                }
                val payload = ByteArray(length)
                data.readFully(payload)
                lastFrameAt = SystemClock.elapsedRealtime()
                engine.feedFromSender(payload, payload.size)
            }
        } catch (error: Exception) {
            if (running.get() && !sessionDown.get()) log("[C+] 视频通道关闭 ${error.message}")
        } finally {
            if (sockets[CarLifeWire.PORT_VIDEO] === socket) videoDead = true
        }
    }

    /**
     * 音频通道必须持续读走，否则发送端会因为写不进去而阻塞整条链路。
     * media（音乐/导航）解出来在手机上播；tts 仍只排空，避免两种格式互相干扰。
     */
    private fun drainAudio(socket: Socket, label: String) {
        val data = DataInputStream(socket.getInputStream())
        val scratch = ByteArray(64 * 1024)
        try {
            while (running.get() && !sessionDown.get()) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                if (length < 0 || length > MAX_AUDIO_BYTES) break
                if (label == "media" && length in 1..MAX_PLAY_BYTES) {
                    // 这一档大小是正常音频包；超过就只排空，避免一帧 2MB 时把内存打爆
                    val payload = ByteArray(length)
                    data.readFully(payload)
                    audio.feed(payload)
                } else {
                    var remaining = length
                    while (remaining > 0) {
                        val chunk = minOf(remaining, scratch.size)
                        data.readFully(scratch, 0, chunk)
                        remaining -= chunk
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            sockets.remove(
                if (label == "tts") CarLifeWire.PORT_TTS else CarLifeWire.PORT_MEDIA,
                socket,
            )
        }
    }

    private fun watchdogLoop() {
        while (running.get() && !sessionDown.get()) {
            if (!sleepQuietly(2_000)) break
            // 停止投屏可能刚好发生在这个 2 秒窗口里，再往下跑就会重建出
            // “停止之后触控通道又就绪”这类日志，让人以为没停干净。
            if (!running.get() || sessionDown.get()) break
            val now = SystemClock.elapsedRealtime()
            if (versionMatched && lastFrameAt > 0 && now - lastFrameAt > 12_000 && now - lastNudgeAt > 8_000) {
                lastNudgeAt = now
                log("[C+] 画面停滞，重新请求编码器")
                sendEncoderInit("画面停滞")
            }
            ensureChannel(CarLifeWire.PORT_MEDIA, "media")
            ensureChannel(CarLifeWire.PORT_TTS, "tts")
            ensureTouchChannel()
            if (!videoDead || sessionDown.get()) continue
            videoDead = false
            val old = sockets.remove(CarLifeWire.PORT_VIDEO)
            runCatching { old?.close() }
            try {
                val socket = connectLoopback(CarLifeWire.PORT_VIDEO)
                sockets[CarLifeWire.PORT_VIDEO] = socket
                worker("morelife-carlife-video") { readVideo(socket) }
                log("[C+] 视频通道已重连")
                sendEncoderInit("视频通道重连")
            } catch (_: Exception) {
                videoDead = true
            }
        }
    }

    private fun ensureChannel(port: Int, label: String) {
        val current = sockets[port]
        if (current != null && !current.isClosed) return
        runCatching { current?.close() }
        try {
            val socket = connectLoopback(port)
            sockets[port] = socket
            worker("morelife-carlife-$label") { drainAudio(socket, label) }
        } catch (_: Exception) {
            // 端口还没开，下一轮再试
        }
    }

    private fun ensureTouchChannel() {
        if (touchOut != null) return
        try {
            val socket = connectLoopback(CarLifeWire.PORT_TOUCH)
            sockets[CarLifeWire.PORT_TOUCH] = socket
            touchOut = socket.getOutputStream()
            log("[C+] 触控通道就绪")
        } catch (_: Exception) {
        }
    }

    // ---------------- 触控 ----------------

    /** actionCode 高位带 pointer id：低 8 位是 Android MotionEvent 动作。 */
    fun sendTouch(actionCode: Int, x: Int, y: Int) {
        if (!running.get()) return
        touchLock.withLock {
            if (actionCode and 0xff == 2) {
                val last = touchQueue.peekLast()
                if (last != null && last.actionCode and 0xff == 2) {
                    last.x = x
                    last.y = y
                    return
                }
            }
            while (touchQueue.size >= 10) touchQueue.pollFirst()
            touchQueue.addLast(TouchEvent(actionCode, x, y))
            touchSignal.signalAll()
        }
    }

    private fun startTouchWorker() {
        if (touchWorker?.isAlive == true) return
        touchWorker = worker("morelife-carlife-touch") {
            while (running.get()) {
                var event: TouchEvent? = null
                touchLock.withLock {
                    if (touchQueue.isEmpty()) touchSignal.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (touchQueue.isNotEmpty()) event = touchQueue.pollFirst()
                }
                val current = event ?: continue
                writeTouch(current)
            }
        }
    }

    private fun writeTouch(event: TouchEvent) {
        val out = touchOut ?: return
        val action = event.actionCode and 0xff
        val payload = CarLifeWire.touchPoint(event.x, event.y)
        val serviceType = when (action) {
            0 -> CarLifeWire.TOUCH_DOWN
            1 -> CarLifeWire.TOUCH_UP
            else -> CarLifeWire.TOUCH_MOVE
        }
        try {
            synchronized(writeLock) {
                out.write(CarLifeWire.command(serviceType, payload))
                out.flush()
            }
        } catch (_: Exception) {
            touchOut = null
            sockets.remove(CarLifeWire.PORT_TOUCH)?.let { runCatching { it.close() } }
        }
    }

    // ---------------- 基础 ----------------

    private fun heartbeatLoop() {
        try {
            while (running.get() && !sessionDown.get()) {
                if (!sleepQuietly(1_000)) break
                send(CarLifeWire.HEARTBEAT, ByteArray(0))
            }
        } catch (_: Exception) {
        }
    }

    private fun send(type: Int, payload: ByteArray): Boolean {
        val out = cmdOut ?: return false
        return try {
            synchronized(writeLock) {
                out.write(CarLifeWire.command(type, payload))
                out.flush()
            }
            true
        } catch (error: Exception) {
            if (running.get() && !sessionDown.get()) {
                log("[C+] 发送 0x${type.toString(16)} 失败 ${error.message}")
            }
            false
        }
    }

    private fun closeSession() {
        sessionDown.set(true)
        cmdOut = null
        touchOut = null
        touchLock.withLock {
            touchQueue.clear()
            touchSignal.signalAll()
        }
        sockets.forEach { runCatching { it.value.close() } }
        sockets.clear()
    }

    /**
     * 连仪表热点后整个进程被绑定到该网络，回环地址会不可达；
     * 连接瞬间临时解绑，成功后再绑回去。
     */
    private fun connectLoopback(port: Int): Socket {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val bound = runCatching { manager?.boundNetworkForProcess }.getOrNull()
        try {
            if (bound != null) runCatching { manager?.bindProcessToNetwork(null) }
            return Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            }
        } finally {
            if (bound != null) runCatching { manager?.bindProcessToNetwork(bound) }
        }
    }

    private fun readU32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)

    fun stop() {
        if (!running.getAndSet(false)) return
        closeSession()
        audio.release()
    }

    private data class TouchEvent(val actionCode: Int, var x: Int, var y: Int)
}

/** 判断手机上装的是哪家发送端，用于给出准确的操作提示。 */
object SenderDetector {
    private val candidates = listOf(
        "com.miui.carlink" to "小米 CarWith",
        "com.baidu.carlife" to "百度 CarLife+",
        "com.baidu.carlife.custom" to "百度 CarLife+",
        "com.oplus.ocar" to "OPPO Car+",
        "com.samsung.android.mdx.kit" to "三星 CarLife",
    )

    fun detect(context: Context): String? {
        val manager = context.packageManager
        return candidates.firstOrNull { (pkg, _) ->
            runCatching { manager.getPackageInfo(pkg, 0) }.isSuccess
        }?.second
    }
}
