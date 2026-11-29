package app.morelife.core

import java.net.URLDecoder
import java.util.Base64

/**
 * 仪表二维码里能读到的连接信息。
 *
 * 春风仪表上的配对码并不是一种固定格式：车机固件、经销商贴纸、CarWith 时代的老码
 * 各写各的。这里把实际见过的几种都收进来，解析失败就返回 null，绝不猜一个 SSID
 * 去连——连错热点比连不上更难排查。
 */
data class QrVehicle(
    val ssid: String,
    val password: String = "",
    /** 二维码里若带仪表 IP，直接用它探测，省掉一轮 /24 扫描。 */
    val host: String? = null,
    val name: String? = null,
    val modelId: String? = null,
    val mac: String? = null,
    val raw: String = "",
) {
    val label: String get() = name?.takeIf { it.isNotBlank() } ?: ssid
    val isOpen: Boolean get() = password.isBlank()
}

object QrVehicleParser {

    private val SSID_KEYS = listOf(
        "ssid", "s", "wifi", "wifiname", "wifi_name", "wifissid", "wifi_ssid", "hotspot", "apname",
    )
    private val PASSWORD_KEYS = listOf(
        "pwd", "p", "password", "passphrase", "pass", "wifi_pwd", "wifipassword", "wifipwd", "key",
    )
    private val HOST_KEYS = listOf("ip", "host", "addr", "address", "server", "daship", "deviceip")
    private val NAME_KEYS = listOf("name", "devicename", "device_name", "vehiclename", "title")
    private val MODEL_KEYS = listOf("modelid", "model", "productid", "product")

    private const val MAX_DEPTH = 3
    private val BASE64_HINT = Regex("^[A-Za-z0-9+/=_-]{16,}$")
    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun parse(raw: String?): QrVehicle? = parse(raw.orEmpty(), 0)

    private fun parse(raw: String, depth: Int): QrVehicle? {
        if (depth > MAX_DEPTH) return null
        val text = sanitize(raw)
        if (text.isEmpty()) return null

        parseWifiScheme(text, raw)?.let { return it }
        parseCfmotoLegacy(text, raw)?.let { return it }

        if (text.startsWith("{")) {
            parseKeyValues(jsonPairs(text), raw)?.let { return it }
        }

        if (text.contains('?') || text.contains('=')) {
            parseKeyValues(queryPairs(text), raw)?.let { return it }
        }

        if (BASE64_HINT.matches(text)) {
            decodeBase64(text)?.let { decoded ->
                parse(decoded, depth + 1)?.let { return it.copy(raw = raw) }
            }
        }

        // 最朴素的一种：直接印着 "SSID,密码"。
        if (text.contains(',')) {
            val parts = text.split(',')
            val ssid = parts.getOrNull(0).orEmpty().trim()
            val password = parts.getOrNull(1).orEmpty().trim()
            if (ssid.length in 3..40) {
                return QrVehicle(ssid, password, raw = raw)
            }
        }
        return null
    }

    // ---------------- 各种格式 ----------------

    /** 标准 Wi-Fi 码：WIFI:T:WPA;S:CFMOTO-1234;P:12345678;;（分号、冒号可转义） */
    private fun parseWifiScheme(text: String, raw: String): QrVehicle? {
        if (!text.startsWith("WIFI:", ignoreCase = true)) return null
        val body = text.substring(5)
        val fields = HashMap<String, String>()
        val token = StringBuilder()
        var index = 0
        while (index <= body.length) {
            val ch = if (index == body.length) ';' else body[index]
            when {
                ch == '\\' && index + 1 < body.length -> {
                    token.append(body[index + 1])
                    index++
                }

                ch == ';' -> {
                    val entry = token.toString()
                    token.setLength(0)
                    val at = entry.indexOf(':')
                    if (at > 0) fields[entry.substring(0, at).trim().lowercase()] = entry.substring(at + 1)
                }

                else -> token.append(ch)
            }
            index++
        }
        val ssid = fields["s"] ?: fields["ssid"] ?: return null
        if (ssid.isBlank()) return null
        val hidden = fields["h"]?.equals("true", ignoreCase = true) == true
        if (hidden) return null
        return QrVehicle(
            ssid = ssid.trim(),
            password = fields["p"] ?: fields["password"] ?: "",
            raw = raw,
        )
    }

    /** 春风早期码：...?Wifi=CFMOTO-AB12#密码#MAC，另带 MachineID / ProductID。 */
    private fun parseCfmotoLegacy(text: String, raw: String): QrVehicle? {
        // 有些固件会把 # 和 & 一起转义成 %23 / %26，先还原再按分隔符切
        val normalized = text.replace("%23", "#").replace("%26", "&")
        val match = Regex("(?i)(?:^|[?&])Wifi=([^&#\\s]+)").find(normalized) ?: return null
        val ssid = percentDecode(match.groupValues[1]).trim()
        if (ssid.isEmpty()) return null
        val after = normalized.substring(match.range.last + 1)
        if (!after.startsWith('#')) return null
        val parts = after.removePrefix("#").split('#', limit = 3)
        val password = percentDecode(parts.getOrNull(0)?.substringBefore('&').orEmpty())
        val mac = percentDecode(parts.getOrNull(1)?.substringBefore('&').orEmpty())
        val machineId = Regex("(?i)MachineID=([^&#\\s]+)").find(text)?.groupValues?.get(1)
        val productId = Regex("(?i)ProductID=([^&#\\s]+)").find(text)?.groupValues?.get(1)
        return QrVehicle(
            ssid = ssid,
            password = password,
            host = null,
            name = ssid,
            modelId = productId,
            mac = formatMac(mac) ?: formatMac(machineId),
            raw = raw,
        )
    }

    // ---------------- 键值对 ----------------

    private fun parseKeyValues(pairs: Map<String, String>, raw: String): QrVehicle? {
        if (pairs.isEmpty()) return null
        val ssid = pick(pairs, SSID_KEYS)
        // "s" 是很常见的短键，但也可能出现在别的语义里；用长度兜住明显不对的值。
        if (ssid == null || ssid.isBlank() || ssid.length > 64) return null
        return QrVehicle(
            ssid = ssid.trim(),
            password = pick(pairs, PASSWORD_KEYS).orEmpty(),
            host = pick(pairs, HOST_KEYS)?.takeIf { IPV4.matches(it) },
            name = pick(pairs, NAME_KEYS),
            modelId = pick(pairs, MODEL_KEYS),
            mac = formatMac(pick(pairs, listOf("mac", "bm", "bssid"))),
            raw = raw,
        )
    }

    private fun queryPairs(text: String): Map<String, String> {
        var body = text.substringAfter('?', text)
        body = body.substringBefore('#')
        if (body.isBlank() || !body.contains('=')) return emptyMap()
        val map = HashMap<String, String>()
        body.split('&').forEach { entry ->
            val at = entry.indexOf('=')
            if (at > 0) {
                val key = entry.substring(0, at).trim().lowercase()
                val value = entry.substring(at + 1)
                if (key.isNotEmpty()) map[key] = percentDecode(value)
            }
        }
        return map
    }

    /** 只做浅层 JSON 提取：二维码里的 JSON 通常是扁平的，没必要拉一个解析器进来。 */
    private fun jsonPairs(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        val pattern = Regex("\"([A-Za-z0-9_]+)\"\\s*:\\s*(?:\"([^\"]*)\"|(-?\\d+))")
        pattern.findAll(text).forEach { match ->
            val key = match.groupValues[1].lowercase()
            val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
            if (key.isNotEmpty()) map[key] = value
        }
        return map
    }

    private fun pick(pairs: Map<String, String>, keys: List<String>): String? {
        keys.forEach { key ->
            val value = pairs[key]
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    // ---------------- 工具 ----------------

    private fun sanitize(raw: String): String {
        val stripped = raw.trim().trim('"', '\'', '\u201c', '\u201d')
        val builder = StringBuilder(stripped.length)
        stripped.forEach { ch ->
            when {
                ch == '\uFEFF' || ch == '\u200B' || ch == '\u200C' || ch == '\u200D' -> Unit
                ch.code < 0x20 -> Unit
                else -> builder.append(ch)
            }
        }
        return builder.toString().trim()
    }

    private fun percentDecode(value: String): String {
        if (!value.contains('%') && !value.contains('+')) return value
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    }

    private fun decodeBase64(text: String): String? {
        val normalized = text.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            0 -> normalized
            else -> return null
        }
        return runCatching {
            val bytes = Base64.getDecoder().decode(padded)
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    private fun formatMac(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val hex = value.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        if (hex.length != 12) return value.takeIf { it.contains(':') }
        return hex.chunked(2).joinToString(":") { it.lowercase() }
    }
}
