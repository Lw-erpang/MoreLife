package app.morelife.video

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import app.morelife.core.Config
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import kotlin.math.abs

/**
 * 视频中枢：解码 → 合成 →（直通 / 转码）→ 帧枢纽。
 *
 * 三条路线由车机下发的画布尺寸与码流真实尺寸共同决定：
 *   1. 尺寸相近（±8px）→ 直通，零重编码，延迟与功耗最低；
 *   2. 尺寸差得多 → 转码，等比 FIT 到车机画布，保证布局正确；
 *   3. 用户可在设置里强制其中一种。
 *
 * 与上一代实现的区别：尺寸只在“车机要什么 + 码流是什么”之间协商，
 * 不预设任何车型常量，也不写死 800×384。
 */
class VideoEngine(private val log: (String) -> Unit) {

    enum class Mode { DIRECT, TRANSCODE }

    private val compositor = GlCompositor(log)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sizeSignal = Object()

    val hub = FrameHub()

    /** 合成器实际画出的帧数，界面用它判断预览是不是“活的”。 */
    val drawnFrames: Long get() = compositor.drawnFrames

    private var decoder: H264Decoder? = null
    private var transcoder: Transcoder? = null

    @Volatile
    var running = false
        private set

    @Volatile
    var sourceWidth = 0
        private set

    @Volatile
    var sourceHeight = 0
        private set

    @Volatile
    var targetWidth = 0
        private set

    @Volatile
    var targetHeight = 0
        private set

    @Volatile
    var targetFps = 25
        private set

    @Volatile
    var mode = Mode.DIRECT
        private set

    @Volatile
    private var dashConsumerActive = false

    /** 参数集更新过（或换了消费者），下一帧必须前置 SPS/PPS。 */
    @Volatile
    private var paramSetsDirty = false

    @Volatile
    private var paramSetsLogged = false

    /**
     * 是否有人在看预览。直通模式下没人看就不解码——锁屏投屏时这是实打实的省电，
     * 而且完全不影响投送（直通只搬字节）。
     */
    @Volatile
    private var previewDemand = true

    var onSnapshot: ((Bitmap) -> Unit)? = null

    var onSourceSize: ((Int, Int) -> Unit)? = null

    var onModeChanged: ((Mode) -> Unit)? = null

    /** 直通模式下需要发送端重发关键帧时回调（重新协商编码器即可触发 IDR）。 */
    var onNeedSenderKeyframe: (() -> Unit)? = null

    fun start() {
        if (running) return
        running = true
        compositor.bottomInsetPx = Config.bottomInsetPx
        compositor.onSnapshot = { bitmap -> mainHandler.post { onSnapshot?.invoke(bitmap) } }
        compositor.start(Config.fallbackWidth, Config.fallbackHeight)
        val surface = compositor.inputSurface
        if (surface == null) {
            log("[VID] 合成器初始化失败")
            running = false
            return
        }
        decoder = H264Decoder(surface, log).apply {
            onSize = { width, height -> handleDecoderSize(width, height) }
        }
        startKeyframeWatchdog()
    }

    private fun handleDecoderSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == sourceWidth && height == sourceHeight) return
        sourceWidth = width
        sourceHeight = height
        compositor.updateSourceSize(width, height)
        synchronized(sizeSignal) { sizeSignal.notifyAll() }
        mainHandler.post { onSourceSize?.invoke(width, height) }
    }

    /**
     * 发送端（CarLife）来的一帧：解码给预览用，直通模式下同时进帧枢纽。
     *
     * 参数集缓存必须放在模式判断之外。之前只在直通分支里缓存，而 SPS/PPS 往往
     * 在转码阶段（还没切直通时）随第一个 IDR 到达——那一次没存住，之后直通再把
     * IDR 发给仪表就不带参数集，仪表解码器初始化不了，表现为**车机全黑、手机预览正常**。
     */
    fun feedFromSender(data: ByteArray, length: Int) {
        if (!running || length <= 0) return

        if (NalUtil.hasSps(data, length)) {
            val sets = NalUtil.paramSetPair(data, length)
            if (sets != null) {
                val merged = ByteArray(sets.sps.size + sets.pps.size)
                sets.sps.copyInto(merged)
                sets.pps.copyInto(merged, sets.sps.size)
                hub.paramSets = merged
                paramSetsDirty = true
                if (!paramSetsLogged) {
                    paramSetsLogged = true
                    val info = runCatching { Sps.parse(sets.sps, 4, sets.sps.size - 4) }.getOrNull()
                    val dims = if (info != null) "${info.width}x${info.height}" else "解析失败"
                    log("[VID] 参数集已缓存 ${merged.size}B（SPS $dims）")
                }
            }
        }

        if (mode == Mode.DIRECT) {
            val key = NalUtil.hasIdr(data, length)
            val inlineSets = NalUtil.hasSps(data, length)
            val sets = hub.paramSets
            // 硬约束：仪表能从哪一帧开始解码，就要求那一帧自带参数集。
            // 之前只按"参数集刚更新"打标记，标记贴在一个随后被队列丢掉的 P 帧上就没了，
            // 后面的 IDR 照样裸奔——所以这里以关键帧为准，不依赖标记。
            val needSets = sets != null && !inlineSets && (key || paramSetsDirty)
            val accessUnit: ByteArray = if (needSets && sets != null) {
                ByteArray(sets.size + length).also {
                    sets.copyInto(it)
                    data.copyInto(it, sets.size, 0, length)
                }
            } else if (length == data.size) {
                data
            } else {
                data.copyOf(length)
            }
            if (needSets || inlineSets) paramSetsDirty = false
            hub.push(accessUnit, key)
            if (!previewDemand) return
        }
        decoder?.feed(data, length)
    }

    /**
     * 车机协商画布尺寸。返回“我们实际会发出去的尺寸”，调用方必须原样回给车机。
     * 没拿到码流尺寸时会短暂等待，避免把源尺寸和目标尺寸搞混（这是上一代花屏的根源）。
     */
    fun resolveCaptureSize(requestWidth: Int, requestHeight: Int, requestFps: Int): IntArray {
        targetWidth = requestWidth
        targetHeight = requestHeight
        targetFps = requestFps.coerceIn(15, 60)

        // 只短暂等待：这个函数在 PXC 媒体线程里被同步调用，等太久仪表会认为
        // cmd16 没被应答，一秒后断开重连——日志里那串“仪表已连接 :10921”就是这么来的。
        if (sourceWidth <= 0) awaitSourceSize(300L)

        val forced = Config.videoMode
        val srcW = sourceWidth
        val srcH = sourceHeight
        if (srcW <= 0 || srcH <= 0) {
            // 还没有画面：先按车机要求准备转码通道，等首帧到了自然接上
            val w = even(requestWidth)
            val h = even(requestHeight)
            ensureTranscoder(w, h, targetFps)
            switchMode(Mode.TRANSCODE)
            log("[VID] 无码流尺寸，暂按 ${w}x$h 转码")
            return intArrayOf(w, h)
        }

        val close = abs(srcW - requestWidth) <= 8 && abs(srcH - requestHeight) <= 8
        val useDirect = when (forced) {
            "direct" -> true
            "transcode" -> false
            else -> close
        }

        return if (useDirect) {
            dropTranscoder()
            switchMode(Mode.DIRECT)
            log("[VID] 直通 ${srcW}x$srcH（车机要 ${requestWidth}x$requestHeight）")
            intArrayOf(srcW, srcH)
        } else {
            val w = even(requestWidth)
            val h = even(requestHeight)
            ensureTranscoder(w, h, targetFps)
            if (transcoder == null) {
                // 转码器起不来就绝不假装转码，否则车机会一直等一帧永远不来的画面
                switchMode(Mode.DIRECT)
                log("[VID] 转码不可用，回退直通 ${srcW}x$srcH")
                intArrayOf(srcW, srcH)
            } else {
                switchMode(Mode.TRANSCODE)
                log("[VID] 转码 ${srcW}x$srcH → ${w}x$h")
                intArrayOf(w, h)
            }
        }
    }

    private fun awaitSourceSize(timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(sizeSignal) {
            while (sourceWidth <= 0 && running) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                runCatching { sizeSignal.wait(remaining.coerceAtMost(200L)) }
            }
        }
    }

    private fun switchMode(next: Mode) {
        if (mode == next) return
        mode = next
        mainHandler.post { onModeChanged?.invoke(next) }
    }

    private fun ensureTranscoder(width: Int, height: Int, fps: Int) {
        val current = transcoder
        if (current != null && current.width == width && current.height == height && current.fps == fps) {
            return
        }
        dropTranscoder()
        val created = Transcoder(hub, log)
        val surface = created.start(width, height, fps)
        if (surface == null) {
            log("[VID] 转码器启动失败，回退直通")
            switchMode(Mode.DIRECT)
            return
        }
        transcoder = created
        compositor.setEncoder(surface, width, height)
    }

    private fun dropTranscoder() {
        if (transcoder == null) return
        compositor.setEncoder(null, 0, 0)
        transcoder?.stop()
        transcoder = null
    }

    fun onDashStreamStart() {
        dashConsumerActive = true
        hub.resetConsumer()
        // 新消费者从关键帧开始，且第一帧必须自带参数集
        paramSetsDirty = true
        lastKeyFrameNudgeAt = SystemClock.elapsedRealtime()
        lastDrawAt = SystemClock.elapsedRealtime()
        stallReported = false
        if (hub.paramSets == null) log("[VID] 仪表开始拉帧，但还没缓存到 SPS/PPS")
        if (mode == Mode.TRANSCODE) transcoder?.requestKeyframe()
    }

    fun onDashDisconnected() {
        dashConsumerActive = false
    }

    fun pollDashFrame(timeoutMs: Long): ByteArray? = hub.poll(timeoutMs)

    fun requestKeyframe(reason: String) {
        if (mode == Mode.TRANSCODE) {
            transcoder?.requestKeyframe()
        } else {
            log("[VID] 请求发送端重发关键帧（$reason）")
            onNeedSenderKeyframe?.invoke()
        }
    }

    /** 界面进入/离开前台时调用。 */
    fun setPreviewDemand(active: Boolean) {
        if (previewDemand == active) return
        previewDemand = active
        log("[VID] 预览需求 ${if (active) "开启" else "关闭（直通模式将暂停解码）"}")
        if (active && mode == Mode.DIRECT) {
            // 重新喂一次参数集，保证解码器随时能接上后续的 IDR
            hub.paramSets?.let { decoder?.feed(it, it.size) }
        }
    }

    fun attachPreview(surface: Surface, width: Int, height: Int): Boolean {
        val attached = compositor.setPreview(surface, width, height)
        if (!attached) log("[VID] 预览绑定失败 ${width}x$height")
        return attached
    }

    fun detachPreview() = compositor.clearPreview()

    /** 截一张当前画面的原图；没画面时回调 null。 */
    fun capture(sink: (Bitmap?) -> Unit) = compositor.requestCapture(sink)

    fun applyInset(px: Int) {
        compositor.bottomInsetPx = px
    }

    private var lastKeyFrameNudgeAt = 0L
    private var lastDrawnSeen = 0L
    private var lastDrawAt = SystemClock.elapsedRealtime()
    private var stallReported = false

    /**
     * 两个守护职责：
     *  1. 仪表在等关键帧却等不到 → 每 2 秒催一次（丢 IDR 的经典场景）；
     *  2. 码流还在来、预览也开着，但合成器 6 秒没画出新帧 → 记一笔并催关键帧。
     *     后者是“看着在投屏、其实已经卡死”的唯一早期信号，真机上光看界面发现不了。
     */
    private fun startKeyframeWatchdog() {
        worker("morelife-keyframe") {
            while (running) {
                if (!sleepQuietly(500)) break
                val now = SystemClock.elapsedRealtime()
                val drawn = compositor.drawnFrames
                if (drawn != lastDrawnSeen) {
                    lastDrawnSeen = drawn
                    lastDrawAt = now
                    stallReported = false
                } else if (!stallReported && dashConsumerActive && previewDemand &&
                    drawn > 0 && now - lastDrawAt > 6_000
                ) {
                    stallReported = true
                    log("[VID] 画面 6s 无新帧（码流仍在到达，合成器没出画）")
                    requestKeyframe("画面停滞")
                }

                if (!dashConsumerActive || !hub.awaitingKeyFrame) continue
                if (now - lastKeyFrameNudgeAt < 2_000) continue
                lastKeyFrameNudgeAt = now
                requestKeyframe("等待关键帧")
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        dashConsumerActive = false
        synchronized(sizeSignal) { sizeSignal.notifyAll() }
        decoder?.stop()
        decoder = null
        dropTranscoder()
        hub.clear()
        compositor.release()
    }

    fun modeLabel(): String = when (mode) {
        Mode.DIRECT -> "直通"
        Mode.TRANSCODE -> "转码"
    }

    /**
     * 对齐成偶数。向上取整会让“车机要 515 → 我们答 516 → 发送端实际编 514”每次都
     * 变一次尺寸，车机跟着反复重协商；向下取整与编码器的实际输出一致（514），
     * 差 1px 肉眼无感，却能让协商一次到位。
     */
    private fun even(value: Int): Int = when {
        value <= 2 -> 2
        value % 2 == 0 -> value
        else -> value - 1
    }
}
