package app.morelife.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 这些解析结果决定了画布尺寸，错了会直接表现为画面被拉扁或黑边，
 * 所以用自己构造的码流做往返验证。
 */
class H264ParsingTest {

    // ---------------- SPS ----------------

    @Test
    fun `sps parses baseline 800x480`() {
        val info = Sps.parse(spsNal(profileIdc = 66, codedWidth = 800, codedHeight = 480, cropBottom = 0))
        assertNotNull(info)
        assertEquals(800, info!!.width)
        assertEquals(480, info.height)
    }

    @Test
    fun `sps applies bottom cropping for 1080p`() {
        // 编码尺寸 1920x1088，裁剪底部 4 个色度单位（8 行）得到 1080
        val info = Sps.parse(spsNal(profileIdc = 100, codedWidth = 1920, codedHeight = 1088, cropBottom = 4))
        assertNotNull(info)
        assertEquals(1920, info!!.width)
        assertEquals(1080, info.height)
    }

    @Test
    fun `sps keeps odd dashboard canvas 800x386`() {
        // 春风 5 寸原生画布高度是 386：编码 400 行、裁掉 14 行。
        // 解析必须还原成 386，绝不能被对齐成 384。
        val info = Sps.parse(spsNal(profileIdc = 66, codedWidth = 800, codedHeight = 400, cropBottom = 7))
        assertNotNull(info)
        assertEquals(800, info!!.width)
        assertEquals(386, info.height)
    }

    // ---------------- NAL 工具 ----------------

    @Test
    fun `paramSets extracts sps and pps from annexb access unit`() {
        val accessUnit = startCode() + spsNal(66, 800, 480, 0) +
            startCode() + byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()) +
            startCode() + byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte())
        val pair = NalUtil.paramSetPair(accessUnit, accessUnit.size)
        assertNotNull(pair)
        assertTrue(pair!!.sps.size > 4)
        assertTrue(pair.pps.size > 4)
        assertTrue(NalUtil.hasSps(accessUnit, accessUnit.size))
        assertTrue(NalUtil.hasIdr(accessUnit, accessUnit.size))
    }

    @Test
    fun `p frame has no idr`() {
        val pFrame = startCode() + byteArrayOf(0x41, 0x9A.toByte(), 0x22)
        assertFalse(NalUtil.hasIdr(pFrame, pFrame.size))
    }

    @Test
    fun `avcc stream is converted to annexb`() {
        val nal = byteArrayOf(0x65, 0x11, 0x22, 0x33)
        val avcc = byteArrayOf(0, 0, 0, nal.size.toByte()) + nal
        val annexB = NalUtil.normalize(avcc, avcc.size)
        assertTrue(NalUtil.startsWithStartCode(annexB, annexB.size))
        assertEquals(4 + nal.size, annexB.size)
    }

    @Test
    fun `annexb passes through untouched`() {
        val annexB = startCode() + byteArrayOf(0x65, 0x01)
        assertEquals(annexB.size, NalUtil.normalize(annexB, annexB.size).size)
    }

    @Test
    fun `missing pps yields no param set pair`() {
        val onlySps = startCode() + spsNalBytes(66, 800, 480, 0)
        assertNull(NalUtil.paramSetPair(onlySps, onlySps.size))
    }

    // ---------------- 构造工具 ----------------

    private fun startCode() = byteArrayOf(0, 0, 0, 1)

    private fun spsNal(profileIdc: Int, codedWidth: Int, codedHeight: Int, cropBottom: Int): ByteArray =
        byteArrayOf(0x67) + spsNalBytes(profileIdc, codedWidth, codedHeight, cropBottom)

    /** 按 H.264 规范拼一个最小 SPS，字段顺序与解析器一一对应。 */
    private fun spsNalBytes(
        profileIdc: Int,
        codedWidth: Int,
        codedHeight: Int,
        cropBottom: Int,
    ): ByteArray {
        val writer = BitWriter()
        writer.u(profileIdc, 8)
        writer.u(0, 8) // constraint flags
        writer.u(31, 8) // level_idc
        writer.ue(0) // seq_parameter_set_id

        val highProfile = profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
        if (highProfile) {
            writer.ue(1) // chroma_format_idc = 4:2:0
            writer.ue(0) // bit_depth_luma_minus8
            writer.ue(0) // bit_depth_chroma_minus8
            writer.u(0, 1) // qpprime_y_zero_transform_bypass_flag
            writer.u(0, 1) // seq_scaling_matrix_present_flag
        }

        writer.ue(0) // log2_max_frame_num_minus4
        writer.ue(0) // pic_order_cnt_type
        writer.ue(0) // log2_max_pic_order_cnt_lsb_minus4
        writer.ue(1) // max_num_ref_frames
        writer.u(0, 1) // gaps_in_frame_num_value_allowed_flag

        val widthMbs = (codedWidth + 15) / 16
        val heightMapUnits = codedHeight / 16
        writer.ue(widthMbs - 1)
        writer.ue(heightMapUnits - 1)
        writer.u(1, 1) // frame_mbs_only_flag
        writer.u(1, 1) // direct_8x8_inference_flag

        if (cropBottom > 0) {
            writer.u(1, 1) // frame_cropping_flag
            writer.ue(0) // crop_left
            writer.ue(0) // crop_right
            writer.ue(0) // crop_top
            writer.ue(cropBottom)
        } else {
            writer.u(0, 1)
        }
        writer.u(0, 1) // vui_parameters_present_flag
        writer.trailing()
        return writer.escape()
    }

    private class BitWriter {
        private val bits = StringBuilder()

        fun u(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.append(if ((value ushr i) and 1 == 1) '1' else '0')
        }

        fun ue(value: Int) {
            val code = value + 1
            val length = 32 - Integer.numberOfLeadingZeros(code)
            repeat(length - 1) { bits.append('0') }
            u(code, length)
        }

        fun trailing() {
            bits.append('1')
            while (bits.length % 8 != 0) bits.append('0')
        }

        fun escape(): ByteArray {
            val raw = ByteArray(bits.length / 8) { index ->
                bits.substring(index * 8, index * 8 + 8).toInt(2).toByte()
            }
            val out = java.io.ByteArrayOutputStream()
            var zeros = 0
            for (byte in raw) {
                val value = byte.toInt() and 0xff
                if (zeros >= 2 && value <= 3) {
                    out.write(3)
                    zeros = 0
                }
                out.write(value)
                zeros = if (value == 0) zeros + 1 else 0
            }
            return out.toByteArray()
        }
    }
}
