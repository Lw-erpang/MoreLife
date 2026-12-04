package app.morelife.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import app.morelife.core.worker
import java.nio.ByteBuffer

/**
 * 把合成后的画面重新编码成 H.264 送给仪表。
 *
 * 只在“源尺寸与车机画布差得较多”时启用；尺寸相同时走直通，省掉一次编解码。
 *
 * 编码器这一层有三件事必须自己拿捏，交给系统默认会踩坑：
 *  1. **谁都不出帧**：画面静止时编码器不会主动吐帧，而仪表是按帧拉的——
 *     静止十秒就等于十秒没有画面，仪表会判定链路坏了。所以要求编码器每秒重发上一帧。
 *  2. **挑错编码器**：`createEncoderByType` 常挑到一个“能创建、喂不了 Surface”的软编，
 *     或者干脆不支持当前尺寸。这里枚举所有 AVC 编码器，硬编优先、c2 优先，逐个试。
 *  3. **写死 AVC level**：Baseline/3.1 只够 1280×720@30。画布一旦更大就属于违规码流，
 *     仪表解码器有权直接拒绝。level 按宏块数算。
 *
 * 另外关掉 B 帧（多一层重排延迟）、把 SPS/PPS 前置到每个 IDR（仪表随时可以从关键帧接入）。
 */
class Transcoder(
    private val hub: FrameHub,
    private val log: (String) -> Unit,
) {
    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private data class Built(val codec: MediaCodec, val label: String)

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
        val level = AvcLevel.forSize(w, h, rate)

        val created = configureEncoder(w, h, rate, bitrate, level) ?: return null
        val surface = try {
            created.codec.createInputSurface()
        } catch (error: Exception) {
            log("[ENC] createInputSurface failed: ${error.message}")
            runCatching { created.codec.release() }
            return null
        }
        try {
            created.codec.start()
        } catch (error: Exception) {
            log("[ENC] start failed: ${error.message}")
            runCatching { created.codec.release() }
            runCatching { surface.release() }
            return null
        }

        codec = created.codec
        inputSurface = surface
        width = w
        height = h
        fps = rate
        running = true
        encodeThread = worker("morelife-encode") { drainLoop(created.codec) }
        log("[ENC] ${w}x$h@$rate ${bitrate / 1000}kbps · ${created.label} · L${level.name}")
        return surface
    }

    /**
     * 逐个试候选编码器，每个编码器按三档配置往下退：
     *  1. Baseline + 算出来的 level（最理想：仪表兼容性最好、码流合规）；
     *  2. 不指定 profile/level，但保留“重发上一帧 / 关 B 帧 / SPS 前置”这些行为参数；
     *  3. 只给尺寸、码率、帧率——有些老硬编见到不认识的键就拒绝整个 format。
     */
    private fun configureEncoder(
        w: Int,
        h: Int,
        rate: Int,
        bitrate: Int,
        level: AvcLevel.Level,
    ): Built? {
        val attempts = listOf(
            "Baseline/L${level.name}" to buildFormat(w, h, rate, bitrate, level, strict = true, extras = true),
            "默认 profile" to buildFormat(w, h, rate, bitrate, level, strict = false, extras = true),
            "最小配置" to buildFormat(w, h, rate, bitrate, level, strict = false, extras = false),
        )
        for (name in encoderCandidates()) {
            for ((label, format) in attempts) {
                val codec = try {
                    if (name == null) MediaCodec.createEncoderByType(MIME) else MediaCodec.createByCodecName(name)
                } catch (error: Exception) {
                    log("[ENC] ${name ?: "默认编码器"} 创建失败：${error.message}")
                    break
                }
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    return Built(codec, "${name ?: "默认编码器"} · $label")
                } catch (error: Exception) {
                    log("[ENC] ${name ?: "默认编码器"} 拒绝 $label：${error.message}")
                    runCatching { codec.release() }
                }
            }
        }
        return null
    }

    private fun buildFormat(
        w: Int,
        h: Int,
        rate: Int,
        bitrate: Int,
        level: AvcLevel.Level,
        strict: Boolean,
        extras: Boolean,
    ): MediaFormat = MediaFormat.createVideoFormat(MIME, w, h).apply {
        setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, rate)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

        if (extras) {
            // 静止画面每秒重发一帧：仪表是拉模式，等不到新帧就会认为链路死了。
            // 这个键在老系统上被忽略也无害，所以一律 runCatching。
            runCatching { setLong("repeat-previous-frame-after", 1_000_000L) }
            // B 帧要重排，投屏最怕多出来的那一帧延迟；顺带简化码流
            runCatching { setInteger("max-bframes", 0) }
            // 每个 IDR 自带 SPS/PPS：仪表断线重连后不必等下一次参数集下发
            runCatching { setInteger("prepend-sps-pps-to-idr-frames", 1) }
            // 实时优先、按实际帧率报工作速率，帮助硬编选对时钟档位
            runCatching { setInteger("priority", 0) }
            runCatching { setInteger("operating-rate", rate) }
            runCatching { setInteger("latency", 0) }
            runCatching {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
            }
        }
        if (strict) {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, level.code)
        }
    }

    /**
     * 候选编码器名字。硬编优先，`c2.` 优先（新框架，Surface 支持更完整），
     * 别名后置，最后补一个 null 表示“让系统自己挑”。
     */
    private fun encoderCandidates(): List<String?> {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
        }.getOrDefault(emptyList())
        val avc = infos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        }
        val sorted = avc.sortedWith(
            compareBy(
                { if (it.isHardwareAccelerated) 0 else 1 },
                { if (it.name.startsWith("c2.")) 0 else 1 },
                { if (it.isAlias) 1 else 0 },
                { it.name },
            ),
        )
        if (sorted.isEmpty()) log("[ENC] 没有枚举到 AVC 编码器，退回系统默认")
        return sorted.map { it.name } + listOf<String?>(null)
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
                            hub.push(payload, key, width, height)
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
