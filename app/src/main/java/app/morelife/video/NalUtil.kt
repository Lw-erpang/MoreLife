package app.morelife.video

/**
 * H.264 Annex-B 工具：NAL 遍历、关键帧判定、参数集提取、AVCC→Annex-B 归一化。
 *
 * 发送端（CarWith / CarLife+ 的 CarLife 组件）通常直接给 Annex-B；少数版本给
 * 4 字节长度前缀，这里统一归一化，避免解码器吃到半截数据。
 */
object NalUtil {
    const val TYPE_SLICE = 1
    const val TYPE_IDR = 5
    const val TYPE_SEI = 6
    const val TYPE_SPS = 7
    const val TYPE_PPS = 8
    const val TYPE_AUD = 9

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    fun startsWithStartCode(data: ByteArray, length: Int): Boolean {
        if (length >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1
        ) return true
        return length >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 1
    }

    /**
     * 返回 Annex-B 形式的字节。若输入已是 Annex-B，直接原样返回（不复制）。
     */
    fun normalize(data: ByteArray, length: Int): ByteArray {
        if (startsWithStartCode(data, length)) {
            return if (length == data.size) data else data.copyOf(length)
        }
        val converted = convertAvcc(data, length)
        return converted ?: if (length == data.size) data else data.copyOf(length)
    }

    private fun convertAvcc(data: ByteArray, length: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(length + 16)
        var index = 0
        var count = 0
        while (index + 4 <= length) {
            val size = ((data[index].toInt() and 0xff) shl 24) or
                ((data[index + 1].toInt() and 0xff) shl 16) or
                ((data[index + 2].toInt() and 0xff) shl 8) or
                (data[index + 3].toInt() and 0xff)
            index += 4
            if (size <= 0 || index + size > length) return null
            out.write(START_CODE)
            out.write(data, index, size)
            index += size
            count++
        }
        if (index != length || count == 0) return null
        return out.toByteArray()
    }

    inline fun forEachNal(data: ByteArray, length: Int, action: (type: Int, start: Int, end: Int) -> Unit) {
        var cursor = 0
        var nalStart = -1
        while (cursor + 3 <= length) {
            val isStart = data[cursor].toInt() == 0 && data[cursor + 1].toInt() == 0 &&
                data[cursor + 2].toInt() == 1
            if (isStart) {
                if (nalStart >= 0 && cursor > nalStart) {
                    action(data[nalStart].toInt() and 0x1f, nalStart, cursor)
                }
                nalStart = cursor + 3
                cursor += 3
            } else {
                cursor++
            }
        }
        if (nalStart >= 0 && nalStart < length) {
            action(data[nalStart].toInt() and 0x1f, nalStart, length)
        }
    }

    fun hasIdr(data: ByteArray, length: Int): Boolean {
        var found = false
        forEachNal(data, length) { type, _, _ ->
            if (type == TYPE_IDR) {
                found = true
                return@forEachNal
            }
        }
        return found
    }

    fun hasSps(data: ByteArray, length: Int): Boolean {
        var found = false
        forEachNal(data, length) { type, _, _ ->
            if (type == TYPE_SPS) {
                found = true
                return@forEachNal
            }
        }
        return found
    }

    data class ParamSets(val sps: ByteArray, val pps: ByteArray)

    /** 分别取出 SPS / PPS（各自带 4 字节起始码），用于填 csd-0 / csd-1。 */
    fun paramSetPair(data: ByteArray, length: Int): ParamSets? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        forEachNal(data, length) { type, start, end ->
            when (type) {
                TYPE_SPS -> if (sps == null) sps = slice(start, end, data)
                TYPE_PPS -> if (pps == null) pps = slice(start, end, data)
            }
        }
        val s = sps ?: return null
        val p = pps ?: return null
        return ParamSets(withStartCode(s), withStartCode(p))
    }

    fun withStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(4 + nal.size)
        START_CODE.copyInto(out, 0)
        nal.copyInto(out, 4)
        return out
    }

    /** 提取 SPS+PPS，拼成带 4 字节起始码的参数集，可直接作为 csd-0。 */
    fun paramSets(data: ByteArray, length: Int): ByteArray? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        forEachNal(data, length) { type, start, end ->
            when (type) {
                TYPE_SPS -> if (sps == null) sps = slice(start, end, data)
                TYPE_PPS -> if (pps == null) pps = slice(start, end, data)
            }
        }
        val s = sps ?: return null
        val p = pps ?: return null
        val out = ByteArray(4 + s.size + 4 + p.size)
        START_CODE.copyInto(out, 0)
        s.copyInto(out, 4)
        START_CODE.copyInto(out, 4 + s.size)
        p.copyInto(out, 8 + s.size)
        return out
    }

    /** 从 Annex-B 里挑出第一个 SPS 的 NAL 本体（含 NAL 头）。 */
    fun firstSps(data: ByteArray, length: Int): Pair<ByteArray, Int>? {
        var result: Pair<ByteArray, Int>? = null
        forEachNal(data, length) { type, start, end ->
            if (type == TYPE_SPS && result == null) result = slice(start, end, data) to (end - start)
        }
        return result
    }

    private fun slice(start: Int, end: Int, data: ByteArray): ByteArray {
        var last = end
        // 去掉尾部用于对齐的 0，避免把上一个 NAL 的尾部零带进来
        while (last > start && data[last - 1].toInt() == 0) last--
        return data.copyOfRange(start, last)
    }
}
