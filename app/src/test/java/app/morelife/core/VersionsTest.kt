package app.morelife.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionsTest {

    @Test
    fun patchBumpIsNewer() {
        assertTrue(Versions.isNewer("v1.1.4", "1.1.3"))
        assertFalse(Versions.isNewer("v1.1.3", "1.1.4"))
    }

    @Test
    fun equalTagIsNotNewer() {
        assertFalse(Versions.isNewer("v1.1.3", "1.1.3"))
        assertFalse(Versions.isNewer("1.1.3", "v1.1.3"))
    }

    @Test
    fun ignoresPrefixAndSuffix() {
        assertTrue(Versions.isNewer("1.1.4-beta1", "1.1.3"))
        assertTrue(Versions.isNewer("release-1.2.0", "1.1.9"))
        // 本机版本偶尔带构建号后缀，标签是干净的 vX.Y.Z
        assertFalse(Versions.isNewer("v1.1.3", "1.1.3 (build 12)"))
    }

    @Test
    fun comparesNumericallyNotLexically() {
        // 按字符串比会把 1.10 判成小于 1.9
        assertTrue(Versions.isNewer("v1.10.0", "1.9.9"))
        assertTrue(Versions.isNewer("v2.0", "1.99.99"))
    }

    @Test
    fun missingSegmentsCountAsZero() {
        assertFalse(Versions.isNewer("1.1", "1.1.0"))
        assertTrue(Versions.isNewer("1.2", "1.1.9"))
    }

    @Test
    fun refusesToCompareGarbage() {
        assertFalse(Versions.isNewer("nightly", "1.1.3"))
        assertFalse(Versions.isNewer("v1.1.4", "dev"))
    }

    @Test
    fun parsesSegments() {
        assertEquals(listOf(1, 1, 3), Versions.parts("v1.1.3"))
        assertEquals(listOf(1, 2, 0, 1), Versions.parts("1.2.0-beta1"))
    }

    @Test
    fun summarizesReleaseNotes() {
        val body = "## 安装\n\n- 覆盖安装即可\n- 见 [发布页](https://example.com)\n\n```\ncode\n```"
        val text = Versions.summary(body)
        assertFalse(text.contains("##"))
        assertFalse(text.contains("]("))
        assertFalse(text.contains("```"))
        assertTrue(text.contains("覆盖安装即可"))
    }

    @Test
    fun truncatesLongNotes() {
        val text = Versions.summary("啊".repeat(600), limit = 20)
        assertEquals(21, text.length) // 20 个字符 + 省略号
        assertTrue(text.endsWith("…"))
    }
}
