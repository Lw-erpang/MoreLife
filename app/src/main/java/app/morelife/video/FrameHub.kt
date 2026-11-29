package app.morelife.video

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

    /** 新的消费者（刚连上的仪表）接入：从现在起只从关键帧开始发。 */
    fun resetConsumer() {
        queue.clear()
        awaitingKeyFrame = true
    }

    fun push(accessUnit: ByteArray, keyFrame: Boolean) {
        if (keyFrame) {
            keyFrameCount++
            latestKeyFrame = accessUnit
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
