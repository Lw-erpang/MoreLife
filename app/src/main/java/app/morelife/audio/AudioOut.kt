package app.morelife.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import app.morelife.core.Config
import app.morelife.core.MLog
import java.nio.ByteBuffer

/**
 * 车机没有喇叭，声音必须回到手机上出——要么手机外放，要么已经连着的蓝牙。
 *
 * CarLife 的 media 通道（回环 9240）原本是给车机功放用的。我们既然扮演车机，
 * 就得把它读走（不读会反压整条链路），顺带播出来：AudioTrack 用 USAGE_MEDIA，
 * 路由跟随系统当前输出，所以插着蓝牙耳机/连着车机蓝牙音箱时自动走蓝牙。
 *
 * 格式不写死：第一包看是不是 ADTS（0xFFF...），是就用 MediaCodec 解 AAC，
 * 否则按 16bit PCM 直接送 AudioTrack。两种都失败时安静关闭，绝不影响视频链路。
 */
class AudioOut {

    private companion object {
        const val TAG = "[AUD]"
        const val PCM_SAMPLE_RATE = 48_000
        const val PCM_CHANNELS = 2
        const val MAX_AAC_INPUT = 32 * 1024
    }

    private enum class Mode { UNKNOWN, PCM, AAC }

    private var mode = Mode.UNKNOWN
    private var firstPacketLogged = false
    private var loggedBytes = 0L
    private var playing = false
    private var failed = false

    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0

    private var codec: MediaCodec? = null
    private var codecRate = 0
    private var codecChannels = 0

    /** media 通道收到一包音频（12 字节通道头已剥掉）。 */
    fun feed(payload: ByteArray) {
        if (failed || payload.isEmpty() || !Config.audioEnabled) return
        if (!firstPacketLogged) {
            firstPacketLogged = true
            MLog.i("$TAG 首包 ${payload.size}B · 头 ${hex(payload, 16)}")
        }
        try {
            if (mode == Mode.UNKNOWN) mode = detect(payload)
            when (mode) {
                Mode.AAC -> decodeAac(payload)
                Mode.PCM -> writePcm(payload)
                Mode.UNKNOWN -> Unit
            }
            loggedBytes += payload.size
            if (loggedBytes > 0 && loggedBytes % (512 * 1024) < payload.size) {
                MLog.i("$TAG 已送出 ${loggedBytes / 1024}KB（${if (mode == Mode.AAC) "AAC" else "PCM"}）")
            }
        } catch (error: Throwable) {
            failed = true
            MLog.e("$TAG 播放失败，停止接管音频", error)
            release()
        }
    }

    fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
        trackRate = 0
        trackChannels = 0
        playing = false
    }

    // ---------------- 格式判定 ----------------

    private fun detect(payload: ByteArray): Mode {
        val adts = payload.size > 7 &&
            (payload[0].toInt() and 0xff) == 0xff &&
            (payload[1].toInt() and 0xf0) == 0xf0 &&
            (payload[1].toInt() and 0x06) != 0
        if (adts) {
            val rate = adtsSampleRate(payload)
            MLog.i("$TAG 判定为 AAC/ADTS（${rate}Hz）")
            return Mode.AAC
        }
        // 采样率落在常见值、且长度是 4 的整数倍，基本就是 16bit 立体声 PCM
        val looksPcm = payload.size >= 64 && payload.size % 4 == 0
        MLog.i(
            "$TAG 判定为 PCM ${PCM_SAMPLE_RATE}Hz/${PCM_CHANNELS}ch16bit" +
                if (looksPcm) "" else "（长度 ${payload.size} 不是 4 的整数倍，仍按 PCM 试）",
        )
        return Mode.PCM
    }

    private fun adtsSampleRate(data: ByteArray): Int {
        val index = (data[2].toInt() and 0x3c) shr 2
        val table = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350, 48000, 48000, 48000,
        )
        return table.getOrElse(index) { PCM_SAMPLE_RATE }
    }

    private fun adtsChannels(data: ByteArray): Int {
        val channels = ((data[2].toInt() and 0x01) shl 2) or ((data[3].toInt() and 0xc0) shr 6)
        return channels.coerceIn(1, 2)
    }

    // ---------------- PCM ----------------

    private fun writePcm(data: ByteArray) {
        val out = ensureTrack(PCM_SAMPLE_RATE, PCM_CHANNELS) ?: return
        out.write(data, 0, data.size)
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val current = track
        if (current != null && trackRate == sampleRate && trackChannels == channels) return current
        runCatching { current?.release() }
        track = null

        val channelMask =
            if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            MLog.e("$TAG AudioTrack 不支持 ${sampleRate}Hz/${channels}ch")
            return null
        }
        val buffer = minBytes * 4
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        val created = AudioTrack(
            attributes,
            format,
            buffer,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            MLog.e("$TAG AudioTrack 初始化失败 state=${created.state}")
            runCatching { created.release() }
            return null
        }
        if (Config.audioForceSpeaker) preferSpeaker(created)
        created.play()
        track = created
        trackRate = sampleRate
        trackChannels = channels
        if (!playing) {
            playing = true
            MLog.i("$TAG 开始播放 ${sampleRate}Hz/${channels}ch（路由跟随系统）")
        }
        return created
    }

    /** 强制走手机扬声器：蓝牙连通但仍想外放时用。 */
    private fun preferSpeaker(track: AudioTrack) {
        runCatching {
            val manager = Config.context()?.getSystemService(AudioManager::class.java)
            val speaker = manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                track.preferredDevice = speaker
                MLog.i("$TAG 已切换到手机扬声器")
            }
        }
    }

    // ---------------- AAC ----------------

    private fun decodeAac(payload: ByteArray) {
        val rate = adtsSampleRate(payload)
        val channels = adtsChannels(payload)
        val decoder = ensureAacDecoder(payload, rate, channels) ?: return
        if (payload.size > MAX_AAC_INPUT) return

        val inputIndex = decoder.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            val input: ByteBuffer = decoder.getInputBuffer(inputIndex) ?: return
            input.clear()
            input.put(payload, 0, payload.size)
            decoder.queueInputBuffer(inputIndex, 0, payload.size, System.nanoTime() / 1000, 0)
        }
        drainAac(decoder, rate, channels)
    }

    private fun ensureAacDecoder(payload: ByteArray, rate: Int, channels: Int): MediaCodec? {
        val current = codec
        if (current != null && codecRate == rate && codecChannels == channels) return current
        runCatching { current?.stop() }
        runCatching { current?.release() }
        codec = null

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        format.setByteBuffer("csd-0", aacConfig(payload, rate, channels))
        val created = runCatching { MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }
            .getOrNull()
        if (created == null) {
            MLog.e("$TAG 设备没有 AAC 解码器")
            failed = true
            return null
        }
        runCatching {
            created.configure(format, null, null, 0)
            created.start()
        }.onFailure {
            MLog.e("$TAG AAC 解码器启动失败", it)
            runCatching { created.release() }
            failed = true
            return null
        }
        codec = created
        codecRate = rate
        codecChannels = channels
        MLog.i("$TAG AAC 解码器就绪 ${rate}Hz/${channels}ch")
        return created
    }

    /** 从 ADTS 头拼出 AudioSpecificConfig（csd-0）：objectType 2bit + freqIndex 4bit + channel 4bit。 */
    private fun aacConfig(data: ByteArray, rate: Int, channels: Int): ByteBuffer {
        val freqIndex = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350,
        ).indexOf(rate).takeIf { it >= 0 } ?: 3
        val profile = ((data[2].toInt() and 0xc0) shr 6) + 1
        val value = (profile shl 11) or (freqIndex shl 7) or (channels shl 3)
        return ByteBuffer.allocate(2).apply {
            put(((value shr 8) and 0xff).toByte())
            put((value and 0xff).toByte())
            rewind()
        }
    }

    private fun drainAac(decoder: MediaCodec, rate: Int, channels: Int) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = decoder.outputFormat
                    val outRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val outChannels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    ensureTrack(outRate, outChannels.coerceIn(1, 2))
                }

                index >= 0 -> {
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val target = ensureTrack(rate, channels) ?: return
                        val bytes = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(bytes, 0, info.size)
                        target.write(bytes, 0, bytes.size)
                    }
                    decoder.releaseOutputBuffer(index, false)
                }

                else -> return
            }
        }
    }

    private fun hex(data: ByteArray, max: Int): String =
        data.take(max).joinToString(" ") { "%02x".format(it) }
}
