package app.morelife.video

import android.media.MediaCodecInfo

/**
 * H.264 level 选择。
 *
 * 早先写死 Baseline/3.1，只够 1280×720@30。车机画布一旦比这大，码流就不合规，
 * 仪表解码器有权直接拒绝（表现就是黑屏，而手机侧一切正常）。
 *
 * 这里按 H.264 的两条硬上限挑“最低够用”的一档：
 *  - 单帧宏块数（MaxFS）
 *  - 宏块/秒（MaxMBPS）
 *
 * 单独抽出来是为了能在 JVM 单测里跑：level 算错在真机上很难定位。
 */
internal object AvcLevel {

    data class Level(val code: Int, val name: String, val maxMbPerSec: Int, val maxFrameSize: Int)

    private val LEVELS = listOf(
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel31, "3.1", 108_000, 3_600),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel32, "3.2", 216_000, 5_120),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel4, "4.0", 245_760, 8_192),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel42, "4.2", 522_240, 8_704),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel5, "5.0", 589_824, 22_080),
        Level(MediaCodecInfo.CodecProfileLevel.AVCLevel51, "5.1", 983_040, 36_864),
    )

    fun forSize(width: Int, height: Int, fps: Int): Level {
        val mbW = (width.coerceAtLeast(1) + 15) / 16
        val mbH = (height.coerceAtLeast(1) + 15) / 16
        val frameSize = mbW * mbH
        val perSecond = frameSize.toLong() * fps.coerceAtLeast(1)
        return LEVELS.firstOrNull { perSecond <= it.maxMbPerSec && frameSize <= it.maxFrameSize }
            ?: LEVELS.last()
    }
}
