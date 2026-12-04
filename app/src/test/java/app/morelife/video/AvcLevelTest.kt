package app.morelife.video

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * AVC level 选择。
 *
 * 算小了 = 码流不合规、仪表黑屏；算大了 = 老解码器可能拒收。
 * 1024×515 是实测车机画布，必须停在 3.1——这一条是回归保护。
 */
class AvcLevelTest {

    @Test
    fun bikeCanvasStaysAt31() {
        assertEquals("3.1", AvcLevel.forSize(1024, 515, 25).name)
    }

    @Test
    fun sevenTwentyAt30Fits31() {
        assertEquals("3.1", AvcLevel.forSize(1280, 720, 30).name)
    }

    @Test
    fun sevenTwentyAt60Needs32() {
        assertEquals("3.2", AvcLevel.forSize(1280, 720, 60).name)
    }

    @Test
    fun fullHdNeeds40() {
        assertEquals("4.0", AvcLevel.forSize(1920, 1080, 30).name)
    }

    @Test
    fun qhdNeeds50() {
        assertEquals("5.0", AvcLevel.forSize(2560, 1440, 30).name)
    }

    @Test
    fun uhdStopsAt51() {
        assertEquals("5.1", AvcLevel.forSize(3840, 2160, 30).name)
    }
}
