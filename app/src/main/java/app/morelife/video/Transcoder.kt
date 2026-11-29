package app.morelife.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import app.morelife.core.worker
import java.nio.ByteBuffer

/**
 * 把合成后的画面重新编码成 H.264 送给仪表。
 *
 * 只在“源尺寸与车机画布差得较多”时启用；尺寸相同时走直通，省掉一次编解码。
 */
class Transcoder(
    private val hub: FrameHub,
    private val log: (String) -> Unit,
) {
    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private var codec: MediaCodec? = null
    private var config: ByteArray? = null
    private var encodeThread: Thread? = null

    @Volatile
    private var running = false

    var inputSurface: Surface? = null
        private set

    var width = 0
        private set

    var height = 0
        private set

    var fps = 0
        private set

    fun start(requestedWidth: Int, requestedHeight: Int, requestedFps: Int): Surface? {
        stop()
        val w = even(requestedWidth)
        val h = even(requestedHeight)
        val rate = requestedFps.coerceIn(15, 60)
        val bitrate = bitrateFor(w, h, rate)

        val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, rate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            runCatching {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
            }
        }

        val created = configureEncoder(format, w, h, rate, bitrate) ?: return null
        val surface = try {
            created.createInputSurface()
        } catch (error: Exception) {
            log("[ENC] createInputSurface failed: ${error.message}")
            runCatching { created.release() }
            return null
        }
        try {
            created.start()
        } catch (error: Exception) {
            log("[ENC] start failed: ${error.message}")
            runCatching { created.release() }
            runCatching { surface.release() }
            return null
        }

        codec = created
        inputSurface = surface
        width = w
        height = h
        fps = rate
        running = true
        encodeThread = worker("morelife-encode") { drainLoop(created) }
        log("[ENC] ${w}x$h@$rate ${bitrate / 1000}kbps")
        return surface
    }

    private fun configureEncoder(
        strict: MediaFormat,
        w: Int,
        h: Int,
        rate: Int,
        bitrate: Int,
    ): MediaCodec? {
        var codec = runCatching { MediaCodec.createEncoderByType(MIME) }.getOrNull()
        if (codec != null) {
            try {
                codec.configure(strict, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (error: Exception) {
                log("[ENC] strict profile rejected: ${error.message}")
                runCatching { codec!!.release() }
            }
        }
        // 退一步：不指定 profile/level/bitrate mode，只保证能被硬编码器接受
        val relaxed = MediaFormat.createVideoFormat(MIME, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, rate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = runCatching { MediaCodec.createEncoderByType(MIME) }.getOrNull() ?: return null
        return try {
            codec.configure(relaxed, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec
        } catch (error: Exception) {
            log("[ENC] configure failed: ${error.message}")
            runCatching { codec!!.release() }
            null
        }
    }

    private fun drainLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 20_000)
            } catch (error: Exception) {
                if (running) log("[ENC] stopped: ${error.message}")
                break
            }
            if (index < 0) continue
            try {
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (isConfig) {
                            config = bytes
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val payload = if (key && config != null && !NalUtil.hasSps(bytes, bytes.size)) {
                                val prefix = config!!
                                ByteArray(prefix.size + bytes.size).also {
                                    prefix.copyInto(it)
                                    bytes.copyInto(it, prefix.size)
                                }
                            } else {
                                bytes
                            }
                            hub.push(payload, key)
                        }
                    }
                }
            } catch (error: Exception) {
                log("[ENC] read failed: ${error.message}")
            } finally {
                runCatching { codec.releaseOutputBuffer(index, false) }
            }
        }
    }

    fun requestKeyframe() {
        val codec = codec ?: return
        runCatching {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
            log("[ENC] IDR requested")
        }
    }

    fun stop() {
        running = false
        encodeThread?.interrupt()
        encodeThread = null
        val codec = this.codec
        this.codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        width = 0
        height = 0
        fps = 0
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value + 1

    /** 码率跟像素数与帧率走，而不是写死 2.5Mbps。 */
    private fun bitrateFor(w: Int, h: Int, rate: Int): Int {
        val base = 2_500_000.0
        val scale = (w.toDouble() * h) / (800.0 * 386.0) * (rate / 25.0)
        return (base * scale).toInt().coerceIn(1_200_000, 8_000_000)
    }
}
