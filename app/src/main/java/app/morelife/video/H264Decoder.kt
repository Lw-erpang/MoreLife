package app.morelife.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 硬件解码器，输出到合成器的 SurfaceTexture。
 *
 * 线程模型刻意做成单线程：喂数据与取输出都在同一个调用栈里，
 * 避免同步模式 MediaCodec 跨线程出队造成的偶发卡死。
 */
class H264Decoder(
    private val outputSurface: Surface,
    private val log: (String) -> Unit,
) {
    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        const val MAX_PENDING_BYTES = 3 * 1024 * 1024
    }

    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private val pending = ArrayList<ByteArray>()
    private var pendingBytes = 0
    private var csd: NalUtil.ParamSets? = null
    private var ptsUs = 0L
    private var startFailures = 0

    @Volatile
    var width = 0
        private set

    @Volatile
    var height = 0
        private set

    @Volatile
    var decodedFrames = 0L
        private set

    @Volatile
    var droppedFrames = 0L
        private set

    @Volatile
    var lastError = ""
        private set

    var onSize: ((Int, Int) -> Unit)? = null

    fun feed(data: ByteArray, length: Int) {
        if (length <= 0) return
        val annexB = NalUtil.normalize(data, length)
        val active = codec
        if (active == null) {
            val sets = NalUtil.paramSetPair(annexB, annexB.size)
            if (sets == null) {
                rememberPending(annexB)
                return
            }
            csd = sets
            if (!startCodec()) return
            val buffered = synchronized(pending) {
                ArrayList(pending).also {
                    pending.clear()
                    pendingBytes = 0
                }
            }
            for (frame in buffered) queueInput(frame)
        }
        queueInput(annexB)
        drain()
    }

    private fun rememberPending(frame: ByteArray) {
        synchronized(pending) {
            pending.add(frame)
            pendingBytes += frame.size
            while (pendingBytes > MAX_PENDING_BYTES && pending.isNotEmpty()) {
                pendingBytes -= pending.removeAt(0).size
            }
        }
    }

    private fun startCodec(): Boolean {
        val sets = csd ?: return false
        val spsInfo = Sps.parse(sets.sps, 4, sets.sps.size - 4)
        val initWidth = spsInfo?.width ?: 1280
        val initHeight = spsInfo?.height ?: 720
        val codec = try {
            MediaCodec.createDecoderByType(MIME)
        } catch (error: Exception) {
            lastError = "createDecoder failed: ${error.message}"
            log("[DEC] $lastError")
            return false
        }
        return try {
            val format = MediaFormat.createVideoFormat(MIME, initWidth, initHeight).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(sets.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(sets.pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20)
            }
            codec.configure(format, outputSurface, null, 0)
            codec.start()
            this.codec = codec
            startFailures = 0
            if (spsInfo != null) publishSize(spsInfo.width, spsInfo.height)
            log("[DEC] started ${initWidth}x$initHeight")
            true
        } catch (error: Exception) {
            lastError = "configure failed: ${error.message}"
            log("[DEC] $lastError")
            runCatching { codec.release() }
            startFailures++
            // 连续失败说明码流本身有问题，清掉缓存等新的参数集
            if (startFailures >= 3) {
                csd = null
                synchronized(pending) {
                    pending.clear()
                    pendingBytes = 0
                }
            }
            false
        }
    }

    private fun queueInput(frame: ByteArray) {
        val codec = codec ?: return
        val index = try {
            codec.dequeueInputBuffer(0)
        } catch (error: Exception) {
            reset("dequeueInput: ${error.message}")
            return
        }
        if (index < 0) {
            droppedFrames++
            return
        }
        try {
            val buffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            if (frame.size > buffer.capacity()) {
                droppedFrames++
                codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                return
            }
            buffer.put(frame)
            codec.queueInputBuffer(index, 0, frame.size, ptsUs, 0)
            ptsUs += 33_333L
        } catch (error: Exception) {
            reset("queueInput: ${error.message}")
        }
    }

    private fun drain() {
        val codec = codec ?: return
        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(info, 0)
            } catch (error: Exception) {
                reset("dequeueOutput: ${error.message}")
                return
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> applyOutputFormat(codec)
                index >= 0 -> {
                    decodedFrames++
                    try {
                        codec.releaseOutputBuffer(index, true)
                    } catch (error: Exception) {
                        reset("releaseOutput: ${error.message}")
                        return
                    }
                }
            }
        }
    }

    private fun applyOutputFormat(codec: MediaCodec) {
        val format = runCatching { codec.outputFormat }.getOrNull() ?: return
        val codedWidth = format.getIntOrZero(MediaFormat.KEY_WIDTH)
        val codedHeight = format.getIntOrZero(MediaFormat.KEY_HEIGHT)
        if (codedWidth <= 0 || codedHeight <= 0) return
        val left = format.getIntOrZero("crop-left")
        val right = format.getIntOrZero("crop-right")
        val top = format.getIntOrZero("crop-top")
        val bottom = format.getIntOrZero("crop-bottom")
        val visibleWidth = if (right > left) right - left + 1 else codedWidth
        val visibleHeight = if (bottom > top) bottom - top + 1 else codedHeight
        publishSize(visibleWidth, visibleHeight)
    }

    private fun publishSize(newWidth: Int, newHeight: Int) {
        if (newWidth <= 0 || newHeight <= 0) return
        if (newWidth == width && newHeight == height) return
        width = newWidth
        height = newHeight
        log("[DEC] size ${newWidth}x$newHeight")
        onSize?.invoke(newWidth, newHeight)
    }

    private fun reset(reason: String) {
        lastError = reason
        log("[DEC] reset: $reason")
        val codec = this.codec
        this.codec = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
    }

    fun stop() {
        val codec = this.codec
        this.codec = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        synchronized(pending) {
            pending.clear()
            pendingBytes = 0
        }
    }
}

private fun MediaFormat.getIntOrZero(key: String): Int =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(0) else 0
