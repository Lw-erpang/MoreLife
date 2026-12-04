package app.morelife.video

import android.os.SystemClock
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * 帧枢纽：把同一路 H.264 分发给仪表拉帧侧，并缓存最近的关键帧。
 *
 * 队列刻意保持很小（丢最旧），保证仪表拉到的永远是“最新的画面”，
 * 而不是越积越久的卡顿帧。
 */
class FrameHub(private val capacity: Int = 10) {

    private val queue = LinkedBlockingDeque<ByteArray>(capacity)

    @Volatile
    var paramSets: ByteArray? = null

    @Volatile
    var latestKeyFrame: ByteArray? = null

    /** 上一关键帧的画面尺寸与时间：开流补帧前用来判断“这张还对不对”。 */
    @Volatile
    var keyWidth = 0
        private set

    @Volatile
    var keyHeight = 0
        private set

    @Volatile
    var keyAt = 0L
        private set

    @Volatile
    var deliveredFrames = 0L
        private set

    @Volatile
    var keyFrameCount = 0L
        private set

    @Volatile
    var droppedFrames = 0L
        private set

    @Volatile
    var awaitingKeyFrame = true
        private set

    /** 允许重放上一关键帧的截止时刻（elapsedRealtime）。0 = 当前不允许。 */
    @Volatile
    private var replayUntil = 0L
    private var lastReplayAt = 0L

    @Volatile
    var replayedFrames = 0L
        private set

    /**
     * 打开“断流兜底”窗口。
     *
     * 车机是“请求一帧 → 等一帧”的拉取模型：连续几秒拿不到数据就按断流处理，
     * 轻则重建链路，重则直接把投屏应用退掉（真机实测：进全屏预览时手机要转屏、
     * 发送端要重启采集，中间空几秒，车机就退了）。切页面本来就是几秒的事，
     * 这期间把上一张关键帧重发给车机，画面冻一下但链路不断。
     */
    fun armReplay(durationMs: Long) {
        replayUntil = SystemClock.elapsedRealtime() + durationMs
    }

    fun stopReplay() {
        replayUntil = 0L
    }

    /**
     * 重放最近的关键帧。IDR 自带参数集，重放不会花屏，只是画面定住。
     * 限速交给 [minGapMs]，否则车机 25fps 拉帧会把带宽全灌在这张旧图上。
     */
    fun replayFrame(minGapMs: Long = 600L): ByteArray? {
        val until = replayUntil
        if (until == 0L) return null
        val key = latestKeyFrame ?: return null
        val now = SystemClock.elapsedRealtime()
        if (now > until) return null
        if (now - lastReplayAt < minGapMs) return null
        lastReplayAt = now
        replayedFrames++
        return key
    }

    /** 新的消费者（刚连上的仪表）接入：从现在起只从关键帧开始发。 */
    fun resetConsumer() {
        queue.clear()
        awaitingKeyFrame = true
    }

    /**
     * 开流瞬间把缓存里的关键帧直接交给消费者，省掉“等发送端重发 IDR”的几秒。
     *
     * 车机是拉一次等一帧的模型，开流后我们手里明明有上一秒的画面，却要等发送端出下一个
     * IDR（最坏 2 秒看门狗）才开始送——这就是“点了开始要等好几秒才出画”的一大半。
     *
     * 只在尺寸对得上、且帧还不算旧的时候补：尺寸变了补出去就是花屏，太旧的帧补出去
     * 会让仪表先显示一张过期画面。
     */
    fun primeCached(targetWidth: Int, targetHeight: Int, maxAgeMs: Long = 10_000L): Boolean {
        val frame = latestKeyFrame ?: return false
        val now = SystemClock.elapsedRealtime()
        if (keyAt <= 0L || now - keyAt > maxAgeMs) return false
        if (keyWidth != targetWidth || keyHeight != targetHeight) return false
        queue.clear()
        awaitingKeyFrame = false
        queue.offerLast(frame)
        return true
    }

    fun push(accessUnit: ByteArray, keyFrame: Boolean, width: Int = 0, height: Int = 0) {
        if (keyFrame) {
            keyFrameCount++
            latestKeyFrame = accessUnit
            keyAt = SystemClock.elapsedRealtime()
            if (width > 0 && height > 0) {
                keyWidth = width
                keyHeight = height
            }
        }
        if (awaitingKeyFrame) {
            if (!keyFrame) return
            awaitingKeyFrame = false
        }
        if (!queue.offerLast(accessUnit)) {
            queue.pollFirst()
            droppedFrames++
            queue.offerLast(accessUnit)
        }
    }

    fun poll(timeoutMs: Long): ByteArray? {
        val frame = try {
            queue.pollFirst(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            null
        } ?: return null
        deliveredFrames++
        return frame
    }

    fun clear() {
        queue.clear()
    }

    fun queued(): Int = queue.size
}
