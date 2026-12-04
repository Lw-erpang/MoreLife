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
     * 本次会话被看门狗强制改走转码（直通 5 秒没送出一帧）。
     * 只在内存里生效：用户设置里的“直通”不被改写，停止投屏后自然复位。
     */
    @Volatile
    private var sessionForcedTranscode = false

    /** 仪表开始拉帧那一刻的计数与时间，用来判断“直通 5 秒一帧都没送出去”。 */
    @Volatile
    private var servedSinceStart = 0

    @Volatile
    private var streamStartedAt = 0L

    /**
     * 进入直通模式（且仪表正在拉帧）的时刻。看门狗只认这个基准。
     *
     * 以前用 [streamStartedAt]，而它是“本次会话第一次开始拉帧”的时间：只要中途从
     * 转码切回直通，计时早就不为零，一进直通就立刻被判定“5 秒无帧”——真机日志里
     * 直通只活了 140ms 就被强制转码，就是这么来的。
     */
    @Volatile
    private var directSince = 0L

    /** 直通模式下真正送出去的帧数。转码阶段的帧不能给直通背书。 */
    @Volatile
    private var servedInDirect = 0

    private var directFallbackTried = false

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
        sessionForcedTranscode = false
        directFallbackTried = false
        servedSinceStart = 0
        streamStartedAt = 0L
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
        reevaluateMode(width, height)
    }

    /**
     * 码流尺寸一变就重新判断该直通还是转码。
     *
     * 这是“先按直通开流”的配套：开流那一刻还不知道码流尺寸，先按车机画布直通发出去，
     * 真到了尺寸对不上（发送端没理会我们下发的画布、或者手机转屏），这里立刻改走转码，
     * 由合成器等比 FIT 到车机画布——画面上不会出现拉伸压缩。
     *
     * 反过来，尺寸回到车机画布时也把转码器关掉，省掉一次编解码（省电、降延迟）。
     */
    private fun reevaluateMode(width: Int, height: Int) {
        val tw = targetWidth
        val th = targetHeight
        if (tw <= 0 || th <= 0) return
        if (Config.videoMode == "direct") return

        val close = abs(width - tw) <= SIZE_TOLERANCE && abs(height - th) <= SIZE_TOLERANCE
        if (close) {
            if (mode == Mode.TRANSCODE) {
                dropTranscoder()
                sessionForcedTranscode = false
                switchMode(Mode.DIRECT)
                log("[VID] 码流尺寸回到车机画布 ${width}x$height，改回直通")
            }
            return
        }
        if (mode == Mode.TRANSCODE) return

        val w = even(tw)
        val h = even(th)
        ensureTranscoder(w, h, targetFps)
        if (transcoder == null) {
            log("[VID] 码流 ${width}x$height 与车机画布 ${tw}x$th 不符，但转码器不可用，只能继续直通")
            return
        }
        switchMode(Mode.TRANSCODE)
        hub.resetConsumer()
        transcoder?.requestKeyframe()
        log("[VID] 码流 ${width}x$height 与车机画布 ${tw}x$th 不符，改走转码 ${w}x$h（等比 FIT，不拉伸）")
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
                val info = runCatching { Sps.parse(sets.sps, 4, sets.sps.size - 4) }.getOrNull()
                /*
                 * 参数集尺寸变了要立刻说出来。车机那边的解码器是按协商画布初始化的，
                 * 直通模式下我们是把发送端的码流**原样**转给车机——尺寸一变，车机就得
                 * 中途重建解码器，很多车机在这一步直接退出投屏（真机现象：切全屏、
                 * 手机转屏后车机退出）。日志里没有这一行，就说明尺寸一直没变，
                 * 问题不在尺寸上，别往这个方向查。
                 */
                if (info != null && (info.width != sourceWidth || info.height != sourceHeight)) {
                    if (sourceWidth > 0) {
                        log(
                            "[VID] 参数集尺寸变化 ${sourceWidth}x$sourceHeight → ${info.width}x${info.height}" +
                                "（车机协商画布 ${targetWidth}x$targetHeight · ${modeLabel()}）",
                        )
                    }
                    handleDecoderSize(info.width, info.height)
                }
                if (!paramSetsLogged) {
                    paramSetsLogged = true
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
            hub.push(accessUnit, key, sourceWidth, sourceHeight)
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
        // 150ms 足够覆盖“重连时码流本来就在跑”的情况，冷启动时也就是多等这一点点。
        if (sourceWidth <= 0) awaitSourceSize(150L)

        val forced = Config.videoMode
        val srcW = sourceWidth
        val srcH = sourceHeight
        if (srcW <= 0 || srcH <= 0) {
            /*
             * 还没有码流尺寸 —— 这台车机下 cmd16 时几乎总是这个状态（发送端要先被请求
             * 才会开始编码），而以前这里的做法是“保险起见先建转码通道”。
             *
             * 代价是致命的：转码通道要等解码器出帧才有东西编，而发送端又要等我们
             * 请求才开始编码，仪表那边十秒收不到一帧就直接断开——日志里
             * “无码流尺寸 → 重建链路：仪表断开”能连着刷两三轮，真正出画要到二三十秒后。
             *
             * 而实际到达的码流尺寸就等于车机画布（发送端是按我们下发的画布编的，
             * 1024×515 会编成 1024×514），本来就该直通。所以这里先按直通开流、
             * 不做任何预建；真到了尺寸对不上，[handleDecoderSize] 会立刻改走转码。
             */
            val w = even(requestWidth)
            val h = even(requestHeight)
            if (forced == "transcode") {
                ensureTranscoder(w, h, targetFps)
                switchMode(Mode.TRANSCODE)
                log("[VID] 无码流尺寸，按设置预建转码 ${w}x$h")
            } else {
                switchMode(Mode.DIRECT)
                log("[VID] 首帧未到，先按直通开流（按车机画布 ${w}x$h 取值，尺寸不符再转码）")
            }
            return intArrayOf(w, h)
        }

        val close = abs(srcW - requestWidth) <= SIZE_TOLERANCE && abs(srcH - requestHeight) <= SIZE_TOLERANCE
        val useDirect = when {
            // 本会话已经被看门狗判定“直通送不出帧”，即使尺寸相近也老老实实转码
            sessionForcedTranscode -> false
            forced == "direct" -> true
            forced == "transcode" -> false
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
                log(
                    "[VID] 转码 ${srcW}x$srcH → ${w}x$h" +
                        if (sessionForcedTranscode) "（此前直通送不出帧，本进程内保持转码）" else "",
                )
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
        // 看门狗的时间基准跟着“进入直通”走，而不是跟着会话开始走。
        if (next == Mode.DIRECT) {
            servedInDirect = 0
            directSince = if (dashConsumerActive) SystemClock.elapsedRealtime() else 0L
        } else {
            directSince = 0L
            servedInDirect = 0
        }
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
        /*
         * 开流瞬间先把缓存里的关键帧顶上去（对齐 MotoLife 的 replayKeyFrameTo）。
         *
         * 以前只清队列、等发送端重发 IDR：发送端什么时候出新 IDR 完全看它自己的
         * 关键帧间隔，实测量级 1~3 秒，这期间的每个拉帧请求都空手而归。现在只要
         * 手上那张关键帧的尺寸还对得上、且不算旧，就直接交给仪表——画面立刻出来。
         */
        val primed = mode == Mode.DIRECT && hub.primeCached(sourceWidth, sourceHeight)
        if (!primed) hub.resetConsumer()
        // 新消费者从关键帧开始，且第一帧必须自带参数集
        paramSetsDirty = true
        lastKeyFrameNudgeAt = SystemClock.elapsedRealtime()
        lastDrawAt = SystemClock.elapsedRealtime()
        stallReported = false
        // 有的仪表会反复发 cmd112。不能每来一次就把计时清零，否则“直通 5 秒无帧”
        // 这条永远等不到——只有真的送出去过帧，才认为这是新一轮开始。
        if (servedSinceStart > 0 || streamStartedAt == 0L) {
            servedSinceStart = 0
            streamStartedAt = SystemClock.elapsedRealtime()
            servedInDirect = 0
            // 仪表是在直通模式下才开始拉帧的，看门狗就从这一刻开始计时
            directSince = if (mode == Mode.DIRECT) streamStartedAt else 0L
        }
        directFallbackTried = false
        if (primed) {
            log("[VID] 开流即补上一关键帧 ${hub.latestKeyFrame?.size ?: 0}B，不等发送端重发 IDR")
        } else if (hub.paramSets == null) {
            log("[VID] 仪表开始拉帧，但还没缓存到 SPS/PPS")
        }
        /*
         * 发送端可能还没开始编码（冷启动就是这样）。给它一个兜底窗口，
         * 用上一张关键帧顶着——车机是“拉一次等一帧”，空拉十秒就断开重连。
         * 窗口只开到 8 秒：再长就会把“发送端真断了”这件事一起盖住，
         * 而兜底帧是单独计数的（日志里“断流兜底 N 帧”），不会伪装成正常出画。
         */
        hub.armReplay(STREAM_START_REPLAY_MS)
        if (mode == Mode.TRANSCODE) {
            transcoder?.requestKeyframe()
        } else if (!primed) {
            // 直通且没有可补的帧：立刻催一次，别等 2 秒看门狗
            requestKeyframe("开流无缓存关键帧")
        }
    }

    /** 仪表真的取走了一帧。直通看门狗只认这个信号，不看“码流还在到达”。 */
    fun onDashFrameServed() {
        servedSinceStart++
        if (mode == Mode.DIRECT) servedInDirect++
    }

    /**
     * 发送端重新连上（新的 CarLife 会话）。上次会话被看门狗判成“直通送不出帧”而
     * 强制转码的结论到了这里就该作废：码流尺寸和参数集都是新的了，值得再试一次直通。
     */
    fun onSenderSessionStart() {
        if (!sessionForcedTranscode) return
        sessionForcedTranscode = false
        directFallbackTried = false
        log("[VID] 发送端重连，解除上次的强制转码（先试直通，5 秒无帧再退回来）")
    }

    fun onDashDisconnected() {
        dashConsumerActive = false
    }

    fun pollDashFrame(timeoutMs: Long): ByteArray? = hub.poll(timeoutMs)

    /** 断流兜底：切页面/转屏期间重放上一关键帧，别让车机判定断流。 */
    fun replayDashFrame(): ByteArray? = hub.replayFrame()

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
        /*
         * 一个页面的 onStart / 另一个页面的 onStop 之间总要过去几秒，中间屏幕方向、
         * 发送端采集都会抖一下。这期间车机那边是拿不到新帧的，而它的容忍时间只有
         * 几秒——真机上就是“一点全屏，车机就退出投屏”。
         * 所以每次预览需求变化都开一个兜底窗口，用上一张关键帧顶着。
         */
        hub.armReplay(PREVIEW_SWITCH_REPLAY_MS)
        log("[VID] 断流兜底 ${PREVIEW_SWITCH_REPLAY_MS / 1000}s（重放最近关键帧，覆盖页面切换窗口）")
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
                    // 以前这里写“码流仍在到达”，但那是猜的：真正的事实只有“合成器没再出画”。
                    // 真机上看错这句话会往解码器方向查，其实八成是发送端已经断了。
                    log("[VID] 画面 6s 无新帧（累计画出 $drawn 帧，之后没有新输入）")
                    requestKeyframe("画面停滞")
                }

                // 直通看门狗：仪表已经在拉帧，但 5 秒一帧都没送出去，就别再死等。
                // 只在这种“明显不对”的情况下切，尺寸差一点但能出图的正常直通不受影响。
                if (mode == Mode.DIRECT && dashConsumerActive && !directFallbackTried &&
                    servedInDirect == 0 && directSince > 0 &&
                    targetWidth > 0 && targetHeight > 0 &&
                    Config.videoMode != "direct" &&
                    now - directSince > 5_000
                ) {
                    directFallbackTried = true
                    fallbackToTranscode()
                    continue
                }

                if (!dashConsumerActive || !hub.awaitingKeyFrame) continue
                if (now - lastKeyFrameNudgeAt < 2_000) continue
                lastKeyFrameNudgeAt = now
                requestKeyframe("等待关键帧")
            }
        }
    }

    /**
     * 直通 5 秒还没送出一帧，就把本次会话改走转码。
     *
     * 典型现场：发送端码流正常、手机预览也有画面，但直通这条路要么尺寸/参数集对不上，
     * 要么帧卡在枢纽里等关键帧，仪表那边永远是黑的，日志只会反复刷“暂无新帧”。
     * 转码多一次编解码，但尺寸一定等于车机画布，而且能自己造关键帧。
     *
     * 用户显式选“永远直通”时这里不会触发——那是他自己的取舍。
     */
    private fun fallbackToTranscode() {
        val w = even(targetWidth)
        val h = even(targetHeight)
        if (w <= 0 || h <= 0) return
        log("[VID] 直通 5s 未送出一帧，本次会话改用转码 ${w}x$h")
        ensureTranscoder(w, h, targetFps)
        if (transcoder == null) {
            log("[VID] 转码器仍不可用，只能继续直通")
            return
        }
        sessionForcedTranscode = true
        switchMode(Mode.TRANSCODE)
        hub.resetConsumer()
        transcoder?.requestKeyframe()
    }

    fun stop() {
        if (!running) return
        running = false
        dashConsumerActive = false
        directSince = 0L
        servedInDirect = 0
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

    private companion object {
        /**
         * 页面切换的兜底窗口。正常切一次页面 1~3 秒就恢复出帧，20 秒足够覆盖
         * “转屏 + 发送端重启采集”这种最慢的情况，又不会在真断流时无限重放。
         */
        const val PREVIEW_SWITCH_REPLAY_MS = 20_000L

        /** 码流尺寸与车机画布相差多少像素以内算“同一个画布”。 */
        const val SIZE_TOLERANCE = 8

        /**
         * 开流时的兜底窗口：发送端还没出帧/还没出 IDR 的这段空档里，用上一张关键帧顶着，
         * 别让车机按“断流”处理。8 秒足够覆盖发送端启动，又不至于盖住真断流。
         */
        const val STREAM_START_REPLAY_MS = 8_000L
    }
}
