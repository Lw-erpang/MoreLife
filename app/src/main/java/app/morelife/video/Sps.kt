package app.morelife.video

/**
 * 极简 H.264 SPS 解析：只取真实显示宽高（含 cropping）。
 *
 * 尺寸必须来自码流本身，而不是“车机要多少就写多少”——这是上一代实现
 * 出现黑边/画面被压扁的根源。
 */
object Sps {

    data class Info(val width: Int, val height: Int)

    fun parse(nal: ByteArray, offset: Int = 0, length: Int = nal.size): Info? {
        if (length < 8) return null
        val headerType = nal[offset].toInt() and 0x1f
        if (headerType != NalUtil.TYPE_SPS) return null
        return try {
            val rbsp = unescape(nal, offset + 1, length - 1)
            val bits = Bits(rbsp)
            val profileIdc = bits.u(8)
            bits.u(8) // constraint flags + reserved
            bits.u(8) // level_idc
            bits.ue() // seq_parameter_set_id

            var chromaFormatIdc = 1
            var separateColourPlane = 0
            when (profileIdc) {
                100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135 -> {
                    chromaFormatIdc = bits.ue()
                    if (chromaFormatIdc == 3) separateColourPlane = bits.u(1)
                    bits.ue() // bit_depth_luma_minus8
                    bits.ue() // bit_depth_chroma_minus8
                    bits.u(1) // qpprime_y_zero_transform_bypass_flag
                    if (bits.u(1) == 1) {
                        val count = if (chromaFormatIdc != 3) 8 else 12
                        for (i in 0 until count) {
                            if (bits.u(1) == 1) skipScalingList(bits, if (i < 6) 16 else 64)
                        }
                    }
                }
            }

            bits.ue() // log2_max_frame_num_minus4
            when (val pocType = bits.ue()) {
                0 -> bits.ue()
                1 -> {
                    bits.u(1)
                    bits.se()
                    bits.se()
                    val cycle = bits.ue()
                    for (i in 0 until cycle) bits.se()
                }
                else -> if (pocType > 2) return null
            }
            bits.ue() // max_num_ref_frames
            bits.u(1) // gaps_in_frame_num_value_allowed_flag

            val widthMbs = bits.ue() + 1
            val heightMapUnits = bits.ue() + 1
            val frameMbsOnly = bits.u(1)
            if (frameMbsOnly == 0) bits.u(1) // mb_adaptive_frame_field_flag
            bits.u(1) // direct_8x8_inference_flag

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (bits.u(1) == 1) {
                cropLeft = bits.ue()
                cropRight = bits.ue()
                cropTop = bits.ue()
                cropBottom = bits.ue()
            }

            var width = widthMbs * 16
            var height = (2 - frameMbsOnly) * heightMapUnits * 16

            val chromaArrayType = if (separateColourPlane == 1) 0 else chromaFormatIdc
            val subWidthC = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
            val subHeightC = if (chromaArrayType == 1) 2 else 1
            val cropUnitX = if (chromaArrayType == 0) 1 else subWidthC
            val cropUnitY = if (chromaArrayType == 0) (2 - frameMbsOnly) else subHeightC * (2 - frameMbsOnly)

            width -= cropUnitX * (cropLeft + cropRight)
            height -= cropUnitY * (cropTop + cropBottom)

            if (width in 16..8192 && height in 16..8192) Info(width, height) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun skipScalingList(bits: Bits, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val delta = bits.se()
                nextScale = (lastScale + delta + 256) % 256
            }
            if (nextScale != 0) lastScale = nextScale
        }
    }

    /** 去掉 00 00 03 防竞争字节。 */
    private fun unescape(data: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var outSize = 0
        var zeros = 0
        var i = offset
        val end = offset + length
        while (i < end) {
            val value = data[i].toInt() and 0xff
            if (zeros >= 2 && value == 0x03) {
                zeros = 0
                i++
                continue
            }
            out[outSize++] = (value and 0xff).toByte()
            zeros = if (value == 0) zeros + 1 else 0
            i++
        }
        return out.copyOf(outSize)
    }

    private class Bits(private val data: ByteArray) {
        private var position = 0

        fun u(count: Int): Int {
            var value = 0
            for (i in 0 until count) value = (value shl 1) or bit()
            return value
        }

        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros++
                if (zeros > 31) throw IllegalStateException("bad exp-golomb")
            }
            var value = 0
            for (i in 0 until zeros) value = (value shl 1) or bit()
            return (1 shl zeros) - 1 + value
        }

        fun se(): Int {
            val value = ue()
            return if (value and 1 == 1) (value + 1) / 2 else -(value / 2)
        }

        private fun bit(): Int {
            val index = position ushr 3
            if (index >= data.size) throw IndexOutOfBoundsException("sps overrun")
            val value = (data[index].toInt() ushr (7 - (position and 7))) and 1
            position++
            return value
        }
    }
}
