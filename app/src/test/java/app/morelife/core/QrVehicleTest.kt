package app.morelife.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrVehicleTest {

    @Test
    fun parsesStandardWifiScheme() {
        val vehicle = QrVehicleParser.parse("WIFI:T:WPA;S:CFMOTO-450MT;P:12345678;;")
        assertEquals("CFMOTO-450MT", vehicle?.ssid)
        assertEquals("12345678", vehicle?.password)
    }

    @Test
    fun unescapesWifiSchemeSeparators() {
        val vehicle = QrVehicleParser.parse("WIFI:S:My\\;Bike;P:a\\:b;;")
        assertEquals("My;Bike", vehicle?.ssid)
        assertEquals("a:b", vehicle?.password)
    }

    @Test
    fun parsesCfmotoUrlWithPasswordAndIp() {
        val raw = "https://c.cfmoto.com/pair?ssid=CFMOTO-8A2F&pwd=abc12345&ip=192.168.0.1&modelid=37416"
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("CFMOTO-8A2F", vehicle?.ssid)
        assertEquals("abc12345", vehicle?.password)
        assertEquals("192.168.0.1", vehicle?.host)
        assertEquals("37416", vehicle?.modelId)
    }

    @Test
    fun parsesLegacyWifiHashFormat() {
        val raw = "https://carbit.com.cn/x?Wifi=CFMOTO-77AA#pass8899#AABBCCDDEEFF&MachineID=SN1234567890"
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("CFMOTO-77AA", vehicle?.ssid)
        assertEquals("pass8899", vehicle?.password)
        assertEquals("aa:bb:cc:dd:ee:ff", vehicle?.mac)
    }

    @Test
    fun parsesJsonPayload() {
        val raw = """{"wifiName":"ZEEHO-6.2","wifiPassword":"zeeho123","ip":"192.168.43.1"}"""
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("ZEEHO-6.2", vehicle?.ssid)
        assertEquals("zeeho123", vehicle?.password)
        assertEquals("192.168.43.1", vehicle?.host)
    }

    @Test
    fun parsesBase64WrappedQuery() {
        val payload = "morelife://pair?ssid=CFMOTO-BASE64&pwd=99887766"
        val encoded = java.util.Base64.getEncoder().encodeToString(payload.toByteArray())
        val vehicle = QrVehicleParser.parse(encoded)
        assertEquals("CFMOTO-BASE64", vehicle?.ssid)
        assertEquals("99887766", vehicle?.password)
    }

    @Test
    fun parsesPlainSsidPasswordPair() {
        val vehicle = QrVehicleParser.parse("CFMOTO-1234,55667788")
        assertEquals("CFMOTO-1234", vehicle?.ssid)
        assertEquals("55667788", vehicle?.password)
    }

    @Test
    fun acceptsOpenNetworkWithoutPassword() {
        val vehicle = QrVehicleParser.parse("morelife://pair?ssid=CFMOTO-OPEN&auth=open")
        assertEquals("CFMOTO-OPEN", vehicle?.ssid)
        assertTrue(vehicle?.isOpen == true)
    }

    @Test
    fun rejectsGarbage() {
        assertNull(QrVehicleParser.parse(""))
        assertNull(QrVehicleParser.parse("   "))
        assertNull(QrVehicleParser.parse("https://example.com/about"))
        assertNull(QrVehicleParser.parse("WIFI:S:;;"))
    }

    @Test
    fun parsesRealCfmotoPairCode() {
        // 实车验证过的格式（值已替换成示例，勿把真实热点名/密码写进仓库）
        val raw = "https://c.cfmoto.com/app/download.html?modelid=450mt&action=9&" +
            "Wifi=CFMOTO-1a2b3c#demo123456#0a1b2c3d4e5f&MachineID=SN0001"
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("CFMOTO-1a2b3c", vehicle?.ssid)
        assertEquals("demo123456", vehicle?.password)
        assertEquals("0a:1b:2c:3d:4e:5f", vehicle?.mac)
    }

    @Test
    fun parsesPercentEncodedPairCode() {
        val raw = "https://c.cfmoto.com/x?Wifi=CFMOTO-1a2b3c%23demo123456%230a1b2c3d4e5f"
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("CFMOTO-1a2b3c", vehicle?.ssid)
        assertEquals("demo123456", vehicle?.password)
    }

    @Test
    fun parsesRealPairAsQuery() {
        val raw = "morelife://pair?ssid=CFMOTO-1a2b3c&pwd=demo123456"
        val vehicle = QrVehicleParser.parse(raw)
        assertEquals("CFMOTO-1a2b3c", vehicle?.ssid)
        assertEquals("demo123456", vehicle?.password)
    }

    @Test
    fun ignoresNonIpv4Host() {
        val vehicle = QrVehicleParser.parse("ssid=CFMOTO-X&pwd=11223344&host=router.local")
        assertEquals("CFMOTO-X", vehicle?.ssid)
        assertNull(vehicle?.host)
    }
}
