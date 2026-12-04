package app.morelife.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import app.morelife.core.Config
import app.morelife.core.MLog
import app.morelife.keys.BikeBluetooth
import app.morelife.keys.HandlebarKeys
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/**
 * 车机没有喇叭，声音必须回到手机上出——要么手机外放，要么已经连着的蓝牙。
 *
 * CarLife 的 media 通道（回环 9240）原本是给车机功放用的。我们既然扮演车机，
 * 就得把它读走（不读会反压整条链路），顺带播出来。
 *
 * 三个坑，真机上都踩过：
 *
 *  1. 首包不是音频，是 8 字节 protobuf 格式声明（{1:44100, 2:2, 3:16}）。
 *     按 PCM 写进去只有一个爆音，而且采样率写死 48000 会让 44100 的流变调。
 *  2. 发送端（CarWith / CarLife）用 REMOTE_SUBMIX 抓本机声音。我们这段
 *     USAGE_MEDIA 输出会被同一条旁路吸走，喇叭和蓝牙都听不见——所以要
 *     ALLOW_CAPTURE_BY_NONE 把自己从捕捉范围里摘出去，并盯住真实出口。
 *  3. 后台播媒体必须申请音频焦点、前台服务得带 mediaPlayback 类型，
 *     Android 14+ 不认“默默播”，会被静音掉。
 */
class AudioOut(
    private val context: Context?,
    /**
     * 导航音轨模式。
     *
     * true 时用 AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK 申请焦点：系统会把正在放的音乐
     * 自动 duck 下来，我们自己不用去改 media 那条音轨的音量；每收到一包就续期，
     * 静默 2.5 秒后归还，音乐自动恢复。
     *
     * 顺带解决了一个坑：不申请焦点的话，第二条音轨在 Android 14 上会被当“后台
     * 无焦点音频”静音——这也是导航接过来了却一点声都没有的原因之一。
     */
    private val transientDuck: Boolean = false,
    /** 日志前缀，用来区分两条音轨（media / tts）。 */
    private val name: String = "media",
) {

    companion object {
        private const val TAG = "[AUD]"
        private const val DEFAULT_RATE = 44_100
        private const val DEFAULT_CHANNELS = 2
        private const val MAX_AAC_INPUT = 32 * 1024

        private const val TONE_HZ = 440.0

        /**
         * 试听：脱离车机验证“这个 App 到底能不能出声”。
         *
         * 走和投屏时完全相同的 AudioTrack 配置（同样的 AudioAttributes、
         * 同样的捕获豁免），所以能听到就说明输出通路没问题，问题在云端那头。
         */
        fun playTone(context: Context, forceSpeaker: Boolean, seconds: Double = 2.0) {
            val probe = AudioOut(context)
            try {
                probe.tone(forceSpeaker, seconds)
            } finally {
                probe.release()
            }
        }

        private fun typeName(type: Int): String = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙媒体"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "虚拟声卡(被采集)"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙 LE 耳机"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙 LE 音箱"
            else -> "type=$type"
        }

        private fun label(device: AudioDeviceInfo): String =
            "${typeName(device.type)}·${device.productName}"
    }

    private enum class Mode { UNKNOWN, PCM, AAC }

    /** 诊断报告读的运行状态快照（必须是类的直接嵌套对象，才能在外部用 AudioOut.Stats）。 */
    object Stats {
        @Volatile
        var format: String = "未开始"

        @Volatile
        var route: String = "—"

        @Volatile
        var writtenKb: Long = 0

        @Volatile
        var note: String = ""
    }

    private var mode = Mode.UNKNOWN
    private var firstPacketLogged = false
    private var firstWriteLogged = false
    private var playing = false
    private var failed = false

    private var pcmRate = DEFAULT_RATE
    private var pcmChannels = DEFAULT_CHANNELS
    private var pcmBits = 16

    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0
    private var trackSpeakerOnly = false

    private var focusRequest: AudioFocusRequest? = null

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val dropFocusTask = Runnable { dropFocus() }

    private var playedBytes = 0L
    private var logStep = 0L
    private var writeFailures = 0
    private var lastRouteKey = ""

    private var codec: MediaCodec? = null
    private var codecRate = 0
    private var codecChannels = 0

    private val manager: AudioManager?
        get() = context?.getSystemService(AudioManager::class.java)

    /** media 通道收到一包（12 字节通道头已剥掉）。 */
    fun feed(payload: ByteArray) {
        if (failed || payload.isEmpty() || !Config.audioEnabled) return

        // 1. 先看是不是“格式声明包”——它不是声音，写进去只有爆音
        val config = AudioFormatHint.parse(payload)
        if (config != null) {
            applyConfig(config[0], config[1], config[2])
            return
        }

        if (!firstPacketLogged) {
            firstPacketLogged = true
            MLog.i("$TAG[$name] 首包 ${payload.size}B · 头 ${hex(payload, 16)}")
        }
        try {
            if (mode == Mode.UNKNOWN) mode = detect(payload)
            when (mode) {
                Mode.AAC -> decodeAac(payload)
                Mode.PCM -> writePcm(payload)
                Mode.UNKNOWN -> Unit
            }
            if (transientDuck) keepFocus()
            val step = playedBytes / (512 * 1024)
            if (step > logStep) {
                logStep = step
                MLog.i("$TAG 已播放 ${playedBytes / 1024}KB · ${pcmRate}Hz/${pcmChannels}ch")
                Stats.writtenKb = playedBytes / 1024
                watchRoute()
            }
        } catch (error: Throwable) {
            failed = true
            MLog.e("$TAG 播放失败，停止接管音频", error)
            release()
        }
    }

    fun release() {
        handler.removeCallbacks(dropFocusTask)
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        codecRate = 0
        codecChannels = 0
        dropTrack()
        abandonFocus()
        playing = false
    }

    // ---------------- 格式判定 ----------------

    private fun applyConfig(rate: Int, channels: Int, bits: Int) {
        val changed = rate != pcmRate || channels != pcmChannels || bits != pcmBits
        pcmRate = rate
        pcmChannels = channels
        pcmBits = bits
        if (bits != 16) {
            MLog.i("$TAG 发送端声明 ${bits}bit，本机按 16bit 输出")
        }
        if (changed || mode == Mode.UNKNOWN) {
            MLog.i("$TAG 发送端声明 ${rate}Hz/${channels}ch/${bits}bit")
        }
        Stats.format = "${pcmRate}Hz/${pcmChannels}ch/${pcmBits}bit"
        if (mode == Mode.UNKNOWN) mode = Mode.PCM
    }

    private fun detect(payload: ByteArray): Mode {
        val adts = payload.size > 7 &&
            (payload[0].toInt() and 0xff) == 0xff &&
            (payload[1].toInt() and 0xf0) == 0xf0 &&
            (payload[1].toInt() and 0x06) != 0
        if (adts) {
            val rate = adtsSampleRate(payload)
            MLog.i("$TAG[$name] 判定为 AAC/ADTS（${rate}Hz）")
            Stats.format = "AAC ${rate}Hz"
            return Mode.AAC
        }
        MLog.i("$TAG[$name] 判定为裸 PCM ${pcmRate}Hz/${pcmChannels}ch（无 ADTS 头）")
        Stats.format = "${pcmRate}Hz/${pcmChannels}ch/${pcmBits}bit"
        return Mode.PCM
    }

    private fun adtsSampleRate(data: ByteArray): Int {
        val index = (data[2].toInt() and 0x3c) shr 2
        val table = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350, 48000, 48000, 48000,
        )
        return table.getOrElse(index) { pcmRate }
    }

    private fun adtsChannels(data: ByteArray): Int {
        val channels = ((data[2].toInt() and 0x01) shl 2) or ((data[3].toInt() and 0xc0) shr 6)
        return channels.coerceIn(1, 2)
    }

    // ---------------- PCM ----------------

    private fun writePcm(data: ByteArray) {
        val out = ensureTrack(pcmRate, pcmChannels, Config.audioForceSpeaker) ?: return
        val written = try {
            out.write(data, 0, data.size)
        } catch (error: Throwable) {
            MLog.e("$TAG 写入异常，重建输出", error)
            dropTrack()
            return
        }
        if (written < 0) {
            writeFailures++
            if (writeFailures == 1 || writeFailures % 64 == 0) {
                MLog.e("$TAG 写入失败 code=$written（连续 $writeFailures 次）")
                Stats.note = "写入失败 $written"
            }
            if (writeFailures >= 8) dropTrack()
            return
        }
        writeFailures = 0
        playedBytes += written
        if (!firstWriteLogged) {
            firstWriteLogged = true
            MLog.i("$TAG[$name] 首次写入 ${written}/${data.size}B · 输出 ${trackRate}Hz/${trackChannels}ch")
        }
    }

    /** 输出属性：媒体用途 + 不被旁路采集。焦点请求与 AudioTrack 用同一份，避免两处不一致。 */
    private fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        .build()

    private fun ensureTrack(sampleRate: Int, channels: Int, forceSpeaker: Boolean): AudioTrack? {
        val current = track
        if (current != null &&
            trackRate == sampleRate &&
            trackChannels == channels &&
            trackSpeakerOnly == forceSpeaker
        ) {
            if (current.playState != AudioTrack.PLAYSTATE_PLAYING) {
                runCatching { current.play() }
                MLog.i("$TAG[$name] 输出被暂停，重新 play()")
            }
            // 导航音轨播完一句就把焦点还回去了，下一句要重新要回来，否则会被静音
            if (transientDuck && focusRequest == null) requestFocus(attributes())
            return current
        }
        dropTrack()

        val created = openTrack(sampleRate, channels, forceSpeaker) ?: return null
        track = created
        trackRate = sampleRate
        trackChannels = channels
        trackSpeakerOnly = forceSpeaker
        if (!playing) {
            playing = true
            MLog.i(
                "$TAG[$name] 开始播放 ${sampleRate}Hz/${channels}ch" +
                    if (forceSpeaker) "（强制扬声器）" else "（跟随系统路由）",
            )
        }
        return created
    }

    private fun openTrack(sampleRate: Int, channels: Int, forceSpeaker: Boolean): AudioTrack? {
        val channelMask =
            if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            MLog.e("$TAG[$name] AudioTrack 不支持 ${sampleRate}Hz/${channels}ch")
            return null
        }

        // 关键：把自己从“可被采集”里摘出去，否则会被发送端的 REMOTE_SUBMIX 旁路吸走
        val attributes = attributes()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBytes * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrElse { error ->
            MLog.e("$TAG[$name] 创建 AudioTrack 失败", error)
            return null
        }

        if (created.state != AudioTrack.STATE_INITIALIZED) {
            MLog.e("$TAG[$name] AudioTrack 初始化失败 state=${created.state}")
            runCatching { created.release() }
            return null
        }

        logEnvironment()
        requestFocus(attributes)

        if (forceSpeaker) preferSpeaker(created)
        created.play()
        runCatching { created.setVolume(1f) }
        // 路由是异步定下来的，等一小会儿再读真实出口，否则第一次必然读到 null 误报
        runCatching { Thread.sleep(150) }
        lastRouteKey = ""
        watchRoute(created, force = true)
        return created
    }

    private fun dropTrack() {
        val old = track ?: return
        track = null
        trackRate = 0
        trackChannels = 0
        playing = false
        runCatching { old.pause() }
        runCatching { old.flush() }
        runCatching { old.release() }
    }

    // ---------------- 路由 / 焦点 ----------------

    private fun logEnvironment() {
        val audio = manager ?: return
        val volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val muted = audio.isStreamMute(AudioManager.STREAM_MUSIC)
        val devices = runCatching {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(", ") { label(it) }
        }.getOrDefault("读取失败")
        MLog.i(
            "$TAG 环境 媒体音量 $volume/$max${if (muted) "（静音）" else ""} · 输出设备 [$devices]",
        )
        Stats.note = "音量 $volume/$max"
    }

    /**
     * 每 3 秒（512KB）核对一次实际出口。
     * 如果发现声音被送进了虚拟声卡，说明发送端在抓本机声音——立刻改走物理输出。
     */
    private fun watchRoute(current: AudioTrack? = track, force: Boolean = false) {
        val out = current ?: return
        val device = out.routedDevice
        val key = device?.let { "${it.type}:${it.id}" } ?: "none"
        if (!force && key == lastRouteKey) return
        lastRouteKey = key
        val text = device?.let { label(it) } ?: "未确定"
        Stats.route = text
        if (device == null || device.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            MLog.e("$TAG 输出落到${if (device == null) "未知设备" else "虚拟声卡"}（大概率被采集旁路），改走物理输出")
            pinPhysical(out, speakerOnly = trackSpeakerOnly)
        } else if (HandlebarKeys.capturing && BikeBluetooth.isBikeOutput(device)) {
            // 车把按键接管时手机必然连着仪表的蓝牙（AVRCP 通道），但仪表没有喇叭。
            // 声音进那一路就是纯黑洞，必须改走手机扬声器；静音轨仍然留在车机那一路，
            // 两者是各自独立的 AudioTrack，互不影响。
            MLog.i("$TAG 输出落在车机蓝牙（无喇叭），改走手机扬声器")
            pinPhysical(out, speakerOnly = true)
        } else {
            MLog.i("$TAG 实际输出 $text")
        }
    }

    /** 强制走手机扬声器：蓝牙连通但仍想外放时用。 */
    private fun preferSpeaker(track: AudioTrack) {
        pinPhysical(track, speakerOnly = true)
    }

    private fun pinPhysical(track: AudioTrack, speakerOnly: Boolean) {
        val audio = manager ?: return
        val outputs = runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return
        val target = if (speakerOnly) {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } else {
            outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            } ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }
        if (target == null) {
            MLog.e("$TAG 没有可用的物理输出设备")
            return
        }
        val ok = runCatching { track.preferredDevice = target }.isSuccess
        MLog.i("$TAG 指定输出 → ${label(target)}（${if (ok) "已提交" else "被拒绝"}）")
    }

    private fun requestFocus(attributes: AudioAttributes) {
        val audio = manager ?: return
        if (focusRequest != null) return
        val gain = if (transientDuck) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        } else {
            AudioManager.AUDIOFOCUS_GAIN
        }
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                MLog.i("$TAG 音频焦点变化 $change")
                // 失去焦点只压低音量，绝不 pause：一旦暂停，write() 会阻塞，
                // 整条 media 通道跟着反压，视频也会卡住。
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                        runCatching { track?.setVolume(0.3f) }

                    AudioManager.AUDIOFOCUS_GAIN ->
                        runCatching { track?.setVolume(1f) }

                    else -> Unit
                }
            }
            .build()
        val result = runCatching { audio.requestAudioFocus(request) }.getOrElse { -1 }
        focusRequest = request
        MLog.i(
            "$TAG[$name] 音频焦点" +
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "已获取" else "被拒绝($result)",
        )
    }

    /** 导航音轨：每收到一包就续期，安静 2.5 秒后把焦点还回去，让音乐自己恢复。 */
    private fun keepFocus() {
        if (!transientDuck) return
        handler.removeCallbacks(dropFocusTask)
        handler.postDelayed(dropFocusTask, 2_500L)
    }

    private fun dropFocus() {
        if (focusRequest == null) return
        MLog.i("$TAG[$name] 播报结束，归还音频焦点")
        abandonFocus()
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        runCatching { manager?.abandonAudioFocusRequest(request) }
    }

    // ---------------- 试听 ----------------

    private fun tone(forceSpeaker: Boolean, seconds: Double) {
        mode = Mode.PCM
        pcmRate = DEFAULT_RATE
        pcmChannels = DEFAULT_CHANNELS
        pcmBits = 16
        val out = ensureTrack(pcmRate, pcmChannels, forceSpeaker) ?: return
        MLog.i("$TAG 试听开始 ${seconds}s · ${TONE_HZ.toInt()}Hz")
        val total = (pcmRate * pcmChannels * 2 * seconds).toInt()
        val chunk = ByteArray(4096)
        var produced = 0
        var phase = 0.0
        while (produced < total) {
            for (frame in 0 until chunk.size / 4) {
                val value = (sin(phase) * 0.3 * Short.MAX_VALUE).toInt()
                phase += 2 * PI * TONE_HZ / pcmRate
                if (phase > 2 * PI) phase -= 2 * PI
                chunk[frame * 4] = (value and 0xff).toByte()
                chunk[frame * 4 + 1] = ((value shr 8) and 0xff).toByte()
                chunk[frame * 4 + 2] = chunk[frame * 4]
                chunk[frame * 4 + 3] = chunk[frame * 4 + 1]
            }
            val size = minOf(chunk.size, total - produced)
            val written = runCatching { out.write(chunk, 0, size) }.getOrElse { -1 }
            if (written < 0) {
                MLog.e("$TAG 试听写入失败 code=$written")
                return
            }
            produced += written
        }
        playCycle(seconds)
        MLog.i("$TAG 试听结束 · 实际写入 ${produced}B · 出口 ${Stats.route}")
    }

    /** 等缓冲真正放完，别在还没响完时就 release()。 */
    private fun playCycle(seconds: Double) {
        val waitMs = ((seconds + 0.6) * 1000).toLong()
        runCatching { Thread.sleep(waitMs) }
    }

    // ---------------- AAC ----------------

    private fun decodeAac(payload: ByteArray) {
        val rate = adtsSampleRate(payload)
        val channels = adtsChannels(payload)
        if (payload.size > MAX_AAC_INPUT) return
        val decoder = ensureAacDecoder(payload, rate, channels) ?: return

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
                    pcmRate = outRate
                    pcmChannels = outChannels.coerceIn(1, 2)
                    ensureTrack(pcmRate, pcmChannels, Config.audioForceSpeaker)
                }

                index >= 0 -> {
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val target = ensureTrack(pcmRate, pcmChannels, Config.audioForceSpeaker)
                        if (target != null) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(bytes, 0, info.size)
                            val written = runCatching { target.write(bytes, 0, bytes.size) }.getOrElse { -1 }
                            if (written > 0) playedBytes += written
                        }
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
