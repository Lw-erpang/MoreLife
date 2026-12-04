package app.morelife.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 诊断导出前的脱敏。
 *
 * 这层写错的代价不是崩溃，而是把用户的热点密码贴进别人的聊天窗口——比崩溃更难发现。
 */
class RedactTest {

    @Test
    fun compactWifiFormHidesPsk() {
        assertEquals(
            "[WIFI] Wifi=***#***#",
            Redact.of("[WIFI] Wifi=CFMOTO-1234#87654321#"),
        )
    }

    @Test
    fun keyValueFormsAreHidden() {
        assertEquals("psk=***", Redact.of("psk=abc123"))
        assertEquals("password: ***", Redact.of("password: hunter2"))
        assertEquals("PWD = ***", Redact.of("PWD = 0000"))
    }

    @Test
    fun jsonSecretIsHidden() {
        assertEquals("{\"pwd\":\"***\"}", Redact.of("{\"pwd\":\"hunter2\"}"))
        assertEquals(
            "{\"ssid\":\"CFMOTO-1234\",\"password\":\"***\"}",
            Redact.of("{\"ssid\":\"CFMOTO-1234\",\"password\":\"hunter2\"}"),
        )
    }

    @Test
    fun chinesePasswordIsHidden() {
        assertEquals("连接密码：***", Redact.of("连接密码：87654321"))
    }

    @Test
    fun ordinaryLogLinesStayReadable() {
        val line = "[PXC] 车机画布 1024x515 → 实发 1024x514"
        assertEquals(line, Redact.of(line))
        assertTrue(Redact.of("[WIFI] 已连 CFMOTO-1234").contains("CFMOTO-1234"))
        assertFalse(Redact.of("热点 CFMOTO-1234 已连接").contains("***"))
    }
}
