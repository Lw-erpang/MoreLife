package app.morelife.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 真机日志里那条 `08 c4 d8 02 10 02 18 10` 就是这里的基准：
 * 认不出来就会把它当 PCM 播出一个爆音，还会用错采样率（变调）。
 */
class AudioFormatHintTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun readsCarWithHeader() {
        // {1: 44100, 2: 2, 3: 16}
        val parsed = AudioFormatHint.parse(bytes(0x08, 0xc4, 0xd8, 0x02, 0x10, 0x02, 0x18, 0x10))
        assertArrayEquals(intArrayOf(44100, 2, 16), parsed)
    }

    @Test
    fun readsFortyEightKiloHeader() {
        // {1: 48000, 2: 2, 3: 16} → 48000 的 varint 是 80 f7 02
        val parsed = AudioFormatHint.parse(bytes(0x08, 0x80, 0xf7, 0x02, 0x10, 0x02, 0x18, 0x10))
        assertArrayEquals(intArrayOf(48000, 2, 16), parsed)
    }

    @Test
    fun fillsDefaultsWhenFieldsMissing() {
        // 只声明采样率：声道/位深走默认
        val parsed = AudioFormatHint.parse(bytes(0x08, 0xc4, 0xd8, 0x02))
        assertArrayEquals(intArrayOf(44100, 2, 16), parsed)
    }

    @Test
    fun acceptsReorderedFields() {
        // {3: 16, 1: 44100, 2: 1}
        val parsed = AudioFormatHint.parse(bytes(0x18, 0x10, 0x08, 0xc4, 0xd8, 0x02, 0x10, 0x01))
        assertArrayEquals(intArrayOf(44100, 1, 16), parsed)
    }

    @Test
    fun rejectsNormalPcmPacket() {
        // 一个 4KB 的 PCM 包不可能是声明
        assertNull(AudioFormatHint.parse(ByteArray(4096) { (it * 37).toByte() }))
    }

    @Test
    fun rejectsTinyPacketWithoutRate() {
        assertNull(AudioFormatHint.parse(bytes(0x10, 0x02, 0x18, 0x10)))
    }

    @Test
    fun rejectsRateOutOfRange() {
        // {1: 400} 不在 8k–192k
        assertNull(AudioFormatHint.parse(bytes(0x08, 0x90, 0x03, 0x10, 0x02)))
    }

    @Test
    fun rejectsTruncatedVarint() {
        // 0x80 说明后面还有字节，但包到这就结束了
        assertNull(AudioFormatHint.parse(bytes(0x08, 0x80)))
    }

    @Test
    fun rejectsNonVarintField() {
        // 0x0a = 字段 1、wire type 2（长度前缀），不是我们要的格式
        assertNull(AudioFormatHint.parse(bytes(0x0a, 0x02, 0x41, 0x42)))
    }

    @Test
    fun rejectsEmpty() {
        assertNull(AudioFormatHint.parse(ByteArray(0)))
    }
}
