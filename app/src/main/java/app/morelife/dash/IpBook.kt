package app.morelife.dash

import android.content.Context

/**
 * 按 SSID 记住“上一次探测成功的仪表地址”。
 *
 * 仪表通常固定在网关（.1），但不同固件/热点实现不一致；记住成功过的地址
 * 可以把重连从“扫整个网段”缩短到一次 TCP 连接。
 */
object IpBook {
    private const val PREFS = "morelife_ipbook"
    private const val MAX_PER_SSID = 4

    fun load(context: Context, ssid: String?): List<String> {
        if (ssid.isNullOrBlank()) return emptyList()
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(ssid), null)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            ?: emptyList()
    }

    fun remember(context: Context, ssid: String?, ip: String) {
        if (ssid.isNullOrBlank() || ip.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = load(context, ssid).toMutableList()
        current.remove(ip)
        current.add(0, ip)
        while (current.size > MAX_PER_SSID) current.removeAt(current.size - 1)
        prefs.edit().putString(key(ssid), current.joinToString(",")).apply()
    }

    private fun key(ssid: String) = "ips_$ssid"
}

/** 探测顺序：历史地址 → 网关/DHCP → 同网段 .1 → 整个 /24。 */
object IpCandidates {

    fun ordered(
        cached: List<String>,
        gateways: List<String>,
        phoneIp: String?,
    ): List<String> {
        val result = LinkedHashSet<String>()
        result.addAll(cached.filter { it.isNotBlank() })
        result.addAll(gateways.filter { it.isNotBlank() })
        val prefix = phoneIp?.substringBeforeLast('.', "")
        if (!prefix.isNullOrBlank()) {
            result.add("$prefix.1")
            for (host in 2..254) result.add("$prefix.$host")
        }
        if (phoneIp != null) result.remove(phoneIp)
        return result.toList()
    }
}
