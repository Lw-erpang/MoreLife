package app.morelife.audio

/**
 * CarLife audio 通道开头那条 protobuf 格式声明。
 *
 * 实测小米 CarWith 发的是 8 字节：`08 c4 d8 02 10 02 18 10`
 * → 字段 1 = 44100（采样率）、2 = 2（声道）、3 = 16（位深）。
 *
 * 这条包不是声音。当成 PCM 写进 AudioTrack 只有一个爆音，而且采样率也拿不准
 * （老代码写死 48000，44.1k 的流会被播成“快 8.8%”的变调）。所以先认它，
 * 认出来就只更新参数、不送去播放。
 *
 * 只接受 varint 字段且采样率必须落在 8k–192k，避免把真的小 PCM 包误判成声明。
 */
object AudioFormatHint {

    private const val MAX_BYTES = 16
    private const val MIN_RATE = 8_000
    private const val MAX_RATE = 192_000

    /** 解析结果：rate / channels / bits。不像格式声明就返回 null。 */
    fun parse(data: ByteArray): IntArray? {
        if (data.size < 2 || data.size > MAX_BYTES) return null
        var index = 0
        var rate = 0
        var channels = 0
        var bits = 0
        while (index < data.size) {
            val key = data[index].toInt() and 0xff
            index++
            val field = key ushr 3
            if (field == 0 || (key and 0x07) != 0) return null
            var value = 0L
            var shift = 0
            var complete = false
            while (index < data.size) {
                val byte = data[index].toInt() and 0xff
                index++
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) {
                    complete = true
                    break
                }
                shift += 7
                if (shift > 35) return null
            }
            if (!complete) return null
            when (field) {
                1 -> rate = value.toInt()
                2 -> channels = value.toInt()
                3 -> bits = value.toInt()
            }
        }
        if (rate !in MIN_RATE..MAX_RATE) return null
        return intArrayOf(
            rate,
            if (channels in 1..2) channels else 2,
            if (bits in 8..32) bits else 16,
        )
    }
}
