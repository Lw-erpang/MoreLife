package app.morelife.carlife

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import app.morelife.core.Config
import app.morelife.core.Hex
import app.morelife.core.LinkState
import app.morelife.audio.AudioOut
import app.morelife.core.Stage
import app.morelife.core.Timing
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

        /**
         * 版本协商的重发节奏（毫秒）。
         *
         * 以前是死等 1200ms 一轮：真机日志里第一次发出去的版本帧发送端还没准备好，
         * 匹配结果要等第二轮——白扔 1.2 秒。前几轮密集一点，命中就走。
         */
        val VERSION_RETRY_MS = intArrayOf(0, 150, 250, 400, 600, 900)

        /**
         * 等“发送端接受特性配置”的宽限时间。
         *
         * 实测发送端回这条要 1.6 秒（它自己在做内部初始化），而编码请求并不需要
         * 等它——发送端照样接受，只是顺序不同。所以宽限 350ms 还没回执就先请求编码，
         * 真正收到回执时不再重复请求（[encoderAcked]）。
         */
        const val FEATURE_ACK_GRACE_MS = 350L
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

    /**
     * 导航播报专用音轨。
     *
     * 实测这台车机把导航 TTS 单独走 :9241，而 media(:9240) 只带音乐/视频声。
     * 以前 9241 读完就丢，导航等于永远静音。两条音轨分开是不想共用一条 track：
     * 采样率一换就得重建，来回切换会爆音、卡顿。
     */
    private val ttsAudio = AudioOut(context, transientDuck = Config.duckMusic, name = "tts")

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

    /** 发送端回过 MD_VIDEO_ENC_INIT（说明它已经接受了我们的编码请求）。 */
    @Volatile
    private var encoderAcked = false

    @Volatile
    private var starterScheduled = false

    @Volatile
    private var lastFrameAt = 0L

    /** 硬键发出计数，只用于日志核对（真机上“仪表没动”和“键没发”要能分开）。 */
    @Volatile
    private var hardKeySent = 0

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

    /** 宽高被反读只纠正一次，避免和发送端来回拉扯。 */
    @Volatile
    private var transposeRetried = false

    /** 上次连通的发送端地址：发送端不一定只监听回环，记住它下次先试。 */
    @Volatile
    private var loopbackHost = "127.0.0.1"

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
                    } else if (everConnected && !warned && failures >= 5) {
                        // 连上过又连不上：不是“等你点无线连接”，而是发送端把服务关了
                        // （真机现场：按 SET 时 CarWith 直接把 CarLife 进程 force-stop 掉）。
                        warned = true
                        log("[C+] 发送端已退出（$sender 关掉了服务），请在手机上重新进入“无线连接”")
                        LinkState.setSender("$sender 已退出，请重新无线连接", Stage.ERROR)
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
        encoderAcked = false
        starterScheduled = false
        videoDead = false
        transposeRetried = false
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
        var round = 0
        while (running.get() && !sessionDown.get() && !versionMatched &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            send(CarLifeWire.HU_PROTOCOL_VERSION, CarLifeWire.version())
            val waitMs = VERSION_RETRY_MS.getOrElse(round) { 1_200 }
            round++
            if (!sleepQuietly(waitMs.toLong())) break
        }
        if (!versionMatched) {
            log("[C+] 协议版本协商超时")
            return false
        }
        log("[C+] 协议 3.0 已匹配 ${Timing.tag()}")
        LinkState.setSender("协议已匹配，等待画面", Stage.WAIT)
        // 发送端重连后，直通的前提（码流尺寸、参数集）都可能变了：把上次会话
        // 因为“直通送不出帧”留下的强制转码解开，重新给直通一次机会（5 秒内
        // 仍然没有帧就再退回来，代价可控）。
        engine.onSenderSessionStart()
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
                log("[C+] 发送端接受特性配置 ${Timing.tag()}")
            }

            CarLifeWire.MD_VIDEO_ENC_INIT -> {
                val fields = CarLifeWire.readVarints(payload)
                val width = fields[1]?.toInt() ?: requestedWidth
                val height = fields[2]?.toInt() ?: requestedHeight
                val fps = fields[3]?.toInt()?.takeIf { it > 0 } ?: requestedFps
                // 有的发送端会把宽高按“竖屏”理解后反着回（1024×515 → 515×1024）。
                // 按反的尺寸编码，仪表上就是压扁或裁切的画面；用正序再要一次，只此一次。
                if (!transposeRetried && width != height &&
                    width == requestedHeight && height == requestedWidth
                ) {
                    transposeRetried = true
                    log("[C+] 发送端宽高反了（$width×$height），按 ${requestedWidth}×$requestedHeight 重发一次")
                    sendEncoderInit("纠正宽高反读")
                    send(CarLifeWire.VIDEO_ENC_START, ByteArray(0))
                    return
                }
                log("[C+] 编码器确认 ${width}x$height@$fps")
                encoderAcked = true
                LinkState.setSender("发送端编码 ${width}x$height@$fps", Stage.OK)
                send(CarLifeWire.VIDEO_ENC_START, ByteArray(0))
            }

            CarLifeWire.VIDEO_ENC_DONE -> {
                if (featureAcked) {
                    sendEncoderInit("重发编码器初始化")
                } else {
                    // 特性配置还没被接受就先不抢：scheduleFeatureAndEncoder 在收到回执后
                    // 会统一重发一次，避免和发送端互相“请求→拒绝”打转。
                    log("[C+] 编码器初始化被拒（特性配置未确认），等回执后重发")
                }
            }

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
            /*
             * 不再“死等回执”：发送端回特性配置要 1.6 秒，而它并不会因为编码请求早到
             * 一点就拒绝——真机日志里两件事是各自独立的。宽限 350ms 没回执就先请求编码，
             * 回执到了也不重复请求（encoderAcked 已经证明它接受了）。
             */
            val featureDeadline = SystemClock.elapsedRealtime() + 3_000
            val graceDeadline = SystemClock.elapsedRealtime() + FEATURE_ACK_GRACE_MS
            var earlyRequested = false
            while (running.get() && !sessionDown.get() && !featureAcked &&
                SystemClock.elapsedRealtime() < featureDeadline
            ) {
                if (!earlyRequested && SystemClock.elapsedRealtime() >= graceDeadline) {
                    earlyRequested = true
                    log("[C+] 特性配置回执未到，先请求编码 ${Timing.tag()}")
                    sendEncoderInit("特性配置回执未到，先请求编码")
                }
                if (!sleepQuietly(50)) return@worker
            }
            if (earlyRequested && encoderAcked) return@worker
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
        transposeRetried = false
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
     *
     * 两条通道各播各的：media(:9240) 是音乐/视频声，tts(:9241) 是导航播报。
     * 实测这台车机确实把导航单独走 9241——172 秒里 169 包 / 407KB，
     * 以前读完就丢，导航等于全程静音。现在用独立音轨播出来。
     */
    private fun drainAudio(socket: Socket, label: String) {
        val data = DataInputStream(socket.getInputStream())
        val scratch = ByteArray(64 * 1024)
        var ttsPackets = 0
        var ttsBytes = 0L
        try {
            while (running.get() && !sessionDown.get()) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                if (length < 0 || length > MAX_AUDIO_BYTES) break
                if (length in 1..MAX_PLAY_BYTES) {
                    // 这一档大小是正常音频包；超过就只排空，避免一帧 2MB 时把内存打爆
                    val payload = ByteArray(length)
                    data.readFully(payload)
                    if (label == "media") {
                        audio.feed(payload)
                    } else {
                        ttsAudio.feed(payload)
                        ttsPackets++
                        ttsBytes += length
                        // 首包带 hex：导航播报到底发的是不是 PCM，看这一行就能定。
                        if (ttsPackets == 1 || ttsPackets % 20 == 0) {
                            log(
                                "[AUD] TTS 通道累计 $ttsPackets 包 / ${ttsBytes / 1024} KB" +
                                    "（本包 $length B · 头 ${Hex.dump(payload, minOf(payload.size, 16))}）",
                            )
                        }
                    }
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
            if (label == "tts" && ttsPackets > 0) {
                log("[AUD] TTS 通道结束：共 $ttsPackets 包 / ${ttsBytes / 1024} KB")
            }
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
    /**
     * 让手机侧的 CarLife 组件起语音识别。
     *
     * 我们扮演车机，真车机就是发这条消息唤起语音助手的；识别和录音都在手机端做，
     * 所以不需要本机 AudioRecord——RECORD_AUDIO 权限是给 CarLife 组件自己用的。
     */
    fun sendVoiceStart(): Boolean {
        val ok = send(CarLifeWire.HU_VOICE_CONTROL, CarLifeWire.voiceControl())
        log("[C+] 语音识别请求" + if (ok) "已发出" else "发送失败（cmd 通道未就绪）")
        return ok
    }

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
        // 硬键和触控共用 :9340：服务类型不同，载荷不同，但顺序与写锁必须一致
        val hardKey = event.keyCode != 0
        val payload = if (hardKey) {
            CarLifeWire.hardKey(event.keyCode)
        } else {
            CarLifeWire.touchPoint(event.x, event.y)
        }
        val serviceType = if (hardKey) {
            CarLifeWire.TOUCH_CAR_HARD_KEY
        } else {
            when (event.actionCode and 0xff) {
                0 -> CarLifeWire.TOUCH_DOWN
                1 -> CarLifeWire.TOUCH_UP
                else -> CarLifeWire.TOUCH_MOVE
            }
        }
        try {
            synchronized(writeLock) {
                out.write(CarLifeWire.command(serviceType, payload))
                out.flush()
            }
            if (hardKey) {
                hardKeySent++
                // 按键到底有没有发出去，只靠“仪表动了”判断太玄学；留一条可数的日志。
                // 前 10 次逐条记（真机对键值就要靠这个），之后每 10 次一条，别把日志刷满。
                if (hardKeySent <= 10 || hardKeySent % 10 == 0) {
                    log("[C+] 硬键已发出 #$hardKeySent（0x${event.keyCode.toString(16)}）")
                }
            }
        } catch (error: Exception) {
            log("[C+] 触控/硬键写入失败 ${error.javaClass.simpleName}: ${error.message}")
            touchOut = null
            sockets.remove(CarLifeWire.PORT_TOUCH)?.let { runCatching { it.close() } }
        }
    }

    // ---------------- 车把硬键 ----------------

    /**
     * 车把按键最终要变成发送端认识的硬键。走 :9340，和触控共用一条 socket 与一个写线程，
     * 所以这里只入队、绝不自己写 socket。
     *
     * 之前直接在这里 out.write()：按键回调跑在主线程，抛 NetworkOnMainThreadException，
     * 异常又被当成“通道没就绪”，日志只留下“硬键未送达（发送端未就绪）”——
     * 看上去像没连上，实际上是写不出去。真机日志里就是这么被误诊的。
     *
     * 返回 false 表示通道还没建立（watchdog 每 2 秒重建一次），由调用方决定是否记日志。
     */
    fun sendHardKey(keycode: Int): Boolean {
        if (!running.get() || sessionDown.get()) return false
        // 不在这里 ensureTouchChannel()：连 socket 也是网络操作，主线程一样会抛。
        if (touchOut == null) return false
        touchLock.withLock {
            while (touchQueue.size >= 10) touchQueue.pollFirst()
            touchQueue.addLast(TouchEvent(0, 0, 0, keycode))
            touchSignal.signalAll()
        }
        return true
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
                // 有的异常（ClosedChannelException 之类）message 是 null，只打 message
                // 会变成"失败 null"，等于什么都没说。类名必须带上。
                log(
                    "[C+] 发送 0x${type.toString(16)} 失败 " +
                        "${error.javaClass.simpleName}: ${error.message}",
                )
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
     * 连发送端。它不一定只监听回环——部分 CarWith / 车机版固件把服务绑在 Wi-Fi 网卡地址上，
     * 127.0.0.1 探不到，表现就是“发送端明明开着，却一直连不上”。
     *
     * 按「上次成功的地址 → 回环 → 本机各网卡 IPv4」顺序试；成功过的地址记下来，
     * 后续每次都先连它，正常情况下第一次就连上，不额外付出超时代价。
     *
     * 连仪表热点后整个进程被绑定到该网络，回环地址也会不可达；
     * 连接瞬间临时解绑，成功后（finally）再绑回去。
     */
    private fun connectLoopback(port: Int): Socket {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val bound = runCatching { manager?.boundNetworkForProcess }.getOrNull()
        try {
            if (bound != null) runCatching { manager?.bindProcessToNetwork(null) }
            var lastError: Exception? = null
            val hosts = localHosts
            // 上次记住的地址可能已经随 DHCP 变了，不在当前地址表里就直接丢掉
            val ordered = (listOf(loopbackHost) + hosts).distinct().filter { it in hosts }
            for (host in ordered) {
                try {
                    val socket = Socket()
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    if (host != loopbackHost) {
                        log("[C+] 发送端实际监听在 $host:$port")
                        loopbackHost = host
                    }
                    return socket
                } catch (error: Exception) {
                    lastError = error
                }
            }
            throw lastError ?: java.net.ConnectException("没有可用的本机地址")
        } finally {
            if (bound != null) runCatching { manager?.bindProcessToNetwork(bound) }
        }
    }

    /** 本机地址表：回环在最前，其后是各网卡 IPv4，Wi-Fi 网卡优先。 */
    private val localHosts: List<String> by lazy {
        buildList {
            add("127.0.0.1")
            runCatching {
                val interfaces = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                    .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                interfaces.forEach { nif ->
                    if (!nif.isUp || nif.isLoopback) return@forEach
                    java.util.Collections.list(nif.inetAddresses)
                        .filterIsInstance<java.net.Inet4Address>()
                        .forEach { address ->
                            if (!address.isLoopbackAddress && !address.isLinkLocalAddress) {
                                address.hostAddress?.let(::add)
                            }
                        }
                }
            }
        }.distinct()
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
        ttsAudio.release()
    }

    /** 触控事件；[keyCode] 非 0 时表示车机硬键（同一队列、同一写线程）。 */
    private data class TouchEvent(
        val actionCode: Int,
        var x: Int,
        var y: Int,
        val keyCode: Int = 0,
    )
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
