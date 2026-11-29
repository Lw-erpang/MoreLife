package app.morelife.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧版扁配置迁移。这里错的代价是“升级后车主的车全没了”，所以按真实机型上的取值写用例。
 */
class LegacyMigrationTest {

    private fun migrate(
        ssid: String = "CFMOTO-1a2b3c",
        password: String = "demo123456",
        name: String = "",
        width: Int = 1280,
        height: Int = 480,
        calibrated: Boolean = false,
        mode: String = "auto",
    ): Vehicle? = LegacyMigration.from(
        ssid = ssid,
        password = password,
        name = name,
        host = "",
        width = width,
        height = height,
        calibrated = calibrated,
        fps = 25,
        mode = mode,
        inset = 0,
        audio = true,
        speaker = false,
        bind = true,
        id = "v1",
        createdAt = 1L,
    )

    @Test
    fun keepsSsidPasswordAndName() {
        val vehicle = migrate(name = "春风 450SR")!!
        assertEquals("CFMOTO-1a2b3c", vehicle.ssid)
        assertEquals("demo123456", vehicle.password)
        assertEquals("春风 450SR", vehicle.displayName)
    }

    @Test
    fun replacesUncalibratedCanvasWithMeasuredSize() {
        val vehicle = migrate(width = 1280, height = 480, calibrated = false)!!
        assertEquals(1024, vehicle.width)
        assertEquals(515, vehicle.height)
    }

    @Test
    fun keepsCanvasWhenAlreadyCalibrated() {
        val vehicle = migrate(width = 1200, height = 600, calibrated = true)!!
        assertEquals(1200, vehicle.width)
        assertEquals(600, vehicle.height)
    }

    @Test
    fun fallsBackToSsidWhenNameMissing() {
        val vehicle = migrate(name = "")!!
        assertEquals("CFMOTO-1a2b3c", vehicle.displayName)
    }

    @Test
    fun unknownVideoModeBecomesAuto() {
        assertEquals("auto", migrate(mode = "weird")!!.videoMode)
        assertEquals("direct", migrate(mode = "direct")!!.videoMode)
    }

    @Test
    fun blankSsidMeansNoLegacyVehicle() {
        assertNull(migrate(ssid = "   "))
    }

    @Test
    fun summaryShowsHotspotAndCanvas() {
        val vehicle = migrate(calibrated = true, width = 1024, height = 515)!!
        assertTrue(vehicle.summary.contains("CFMOTO-1a2b3c"))
        assertTrue(vehicle.summary.contains("1024×515"))
    }
}
