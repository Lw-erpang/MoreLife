package app.morelife.core

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * 版本比较与 GitHub Release 查询。
 *
 * 只查 `/releases/latest`：GitHub 自己会跳过 draft 与 prerelease，
 * 所以带 `-beta` 的版本不会被当成正式更新推给用户。
 */
data class Release(
    val tag: String,
    val title: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkSize: Long,
    val publishedAt: String,
) {
    /** 16.5 MB 这样的展示文案；拿不到体积时返回空串。 */
    fun sizeText(): String {
        if (apkSize <= 0) return ""
        val mb = apkSize / 1048576.0
        return if (mb >= 1) String.format("%.1f MB", mb) else "${apkSize / 1024} KB"
    }
}

sealed interface CheckResult {
    /** 远端比当前新，可以升级。 */
    data class Newer(val release: Release) : CheckResult

    /** 已是最新；[release] 为 null 表示仓库里还没有正式发布过版本。 */
    data class Current(val release: Release?) : CheckResult

    /** 查不到：网络、限流、解析失败都归到这里，[message] 直接可展示。 */
    data class Failed(val message: String) : CheckResult
}

/**
 * 版本号比较。只认数字段，`v1.1.4`、`1.1.4-beta`、`v1.1.4 (20261129)` 都能比，
 * 前缀 v、后缀文字一律忽略——标签是谁打的，风格总会飘。
 */
object Versions {

    fun parts(raw: String): List<Int> {
        val out = ArrayList<Int>(4)
        var n = -1
        for (c in raw) {
            if (c in '0'..'9') {
                n = if (n < 0) c - '0' else n * 10 + (c - '0')
                if (n > 999_999) n = 999_999
            } else if (n >= 0) {
                out.add(n)
                n = -1
            }
        }
        if (n >= 0) out.add(n)
        return out
    }

    /** [candidate] 是否比 [current] 新。任一侧解析不出数字时返回 false（宁可不提示，也不误报）。 */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate)
        val b = parts(current)
        if (a.isEmpty() || b.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 更新说明太长，卡片里只放开头；去掉 markdown 记号，别把 `##` 原样显示出来。 */
    fun summary(raw: String, limit: Int = 420): String {
        val text = raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
            .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
            .replace(Regex("[*_>`|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (text.length <= limit) text else text.take(limit).trimEnd() + "…"
    }
}

/**
 * 直接问 GitHub 要最新版本号。
 *
 * 不引入 OkHttp/Retrofit：整个应用只有这一处网络请求，HttpURLConnection 够用，
 * 也少一个会被 R8 留下的依赖。
 */
object Releases {

    const val OWNER = "Lw-erpang"
    const val REPO = "MoreLife"
    const val PAGE = "https://github.com/$OWNER/$REPO"
    const val RELEASES_PAGE = "$PAGE/releases"
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000

    fun latest(currentVersion: String): CheckResult {
        val conn = try {
            (URL(API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MoreLife/$currentVersion")
            }
        } catch (e: IOException) {
            return CheckResult.Failed("连不上 GitHub：${e.message ?: "网络不可用"}")
        }

        try {
            val code = conn.responseCode
            when {
                // 仓库还没发过 Release：不算错误，只是没得更新
                code == HttpURLConnection.HTTP_NOT_FOUND -> return CheckResult.Current(null)
                code == 403 || code == 429 ->
                    return CheckResult.Failed("GitHub 访问太频繁了，过几分钟再试")
                code != HttpURLConnection.HTTP_OK ->
                    return CheckResult.Failed("GitHub 返回 $code，稍后再试")
            }

            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            val release = parse(json)
            return if (Versions.isNewer(release.tag, currentVersion)) {
                CheckResult.Newer(release)
            } else {
                CheckResult.Current(release)
            }
        } catch (e: SocketTimeoutException) {
            return CheckResult.Failed("连接 GitHub 超时。车机热点通常没有外网，换到有网的 Wi-Fi 再试")
        } catch (e: IOException) {
            return CheckResult.Failed("连不上 GitHub：${e.message ?: "网络不可用"}")
        } catch (e: Exception) {
            return CheckResult.Failed("没看懂 GitHub 的回复：${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    /** 解析 release JSON。抽成独立的内部函数，方便对着真实响应核字段。 */
    internal fun parse(json: JSONObject): Release {
        var apkUrl: String? = null
        var apkSize = 0L
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val url = asset.optString("browser_download_url")
                if (url.isBlank()) continue
                // 多个 APK 时取第一个：本项目一路只发一个 arm64 包
                apkUrl = url
                apkSize = asset.optLong("size")
                break
            }
        }
        val tag = json.optString("tag_name").ifBlank { json.optString("name") }
        return Release(
            tag = tag,
            title = json.optString("name").ifBlank { tag },
            notes = json.optString("body"),
            pageUrl = json.optString("html_url").ifBlank { RELEASES_PAGE },
            apkUrl = apkUrl,
            apkSize = apkSize,
            publishedAt = json.optString("published_at"),
        )
    }
}
