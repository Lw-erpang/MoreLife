package app.morelife.carlife

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 车把硬键的线格式校验。
 *
 * 这条链路没有返回值可看：发错一个字节，仪表端就是“按了没反应”。
 * 所以字段号、服务类型、大小端都在这里钉死。
 */
class HardKeyWireTest {

    @Test
    fun hardKeyPayloadIsFieldOneVarint() {
        // CarlifeCarHardKeyCode{ keycode = 0x17 } → 08 17
        val payload = CarLifeWire.hardKey(CarLifeWire.HardKey.MOVE_UP)
        assertEquals(2, payload.size)
        assertEquals(0x08, payload[0].toInt() and 0xff)
        assertEquals(0x17, payload[1].toInt() and 0xff)
    }

    @Test
    fun hardKeyCommandUsesTouchChannel() {
        val wire = CarLifeWire.command(
            CarLifeWire.TOUCH_CAR_HARD_KEY,
            CarLifeWire.hardKey(CarLifeWire.HardKey.OK),
        )
        // 8 字节头 + 2 字节载荷
        assertEquals(10, wire.size)
        // 前两字节是大端载荷长度
        assertEquals(0, wire[0].toInt() and 0xff)
        assertEquals(2, wire[1].toInt() and 0xff)
        // 服务类型 0x00068008，大端
        assertEquals(0x00, wire[4].toInt() and 0xff)
        assertEquals(0x06, wire[5].toInt() and 0xff)
        assertEquals(0x80, wire[6].toInt() and 0xff)
        assertEquals(0x08, wire[7].toInt() and 0xff)
        assertEquals(0x14, wire[9].toInt() and 0xff)
    }

    @Test
    fun serviceTypeMatchesProtocolValue() {
        // 0x00068008 = 425992，来自车机端 SDK 的 CommonParams
        assertEquals(425992, CarLifeWire.TOUCH_CAR_HARD_KEY)
        assertEquals(0x00068008, CarLifeWire.TOUCH_CAR_HARD_KEY)
    }
}
