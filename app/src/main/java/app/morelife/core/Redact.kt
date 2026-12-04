package app.morelife.core

/**
 * 诊断导出前的脱敏。
 *
 * 日志与配置里会出现热点密码、WPA PSK、车辆口令，这些内容经常被整段贴进聊天窗口
 * 或者 issue 里。投屏排障真正需要的只有“连哪张网、走到哪一步”，凭据一律替掉。
 *
 * 刻意只做保守替换：宁可多替几个值，也不要把 SSID、IP、版本号这类排查必需的信息吃掉。
 */
object Redact {
    /** `psk=xxx` / `password: xxx` / `pwd = xxx` 这类键值对。 */
    private val keyValue = Regex(
        "(?i)\\b(psk|pwd|passwd|password|passphrase|secret|token)\\b(\\s*[=:]\\s*)([^\\s,;\\n\"']+)",
    )

    /** 中文提示里的“密码：xxx”。 */
    private val chinese = Regex("(密码|口令)(\\s*[=:：]\\s*)([^\\s,;，；\\n]+)")

    /** 系统 Wi-Fi 配置的紧凑写法 `Wifi=SSID#密码#`。 */
    private val wifiConfig = Regex("(?i)Wifi=[^#\\n]*#[^#\\n]*#")

    /** JSON 里的 `"pwd":"xxx"`。 */
    private val jsonSecret = Regex("(?i)\"(pwd|password|psk|passphrase)\"\\s*:\\s*\"[^\"]*\"")

    fun of(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = jsonSecret.replace(out) { "\"${it.groupValues[1]}\":\"***\"" }
        out = wifiConfig.replace(out, "Wifi=***#***#")
        out = keyValue.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        out = chinese.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        return out
    }
}
