package app.morelife.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import app.morelife.core.Config
import app.morelife.core.LinkState
import app.morelife.core.Stage
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import java.net.Inet4Address

/**
 * 连接仪表热点。
 *
 * 用 WifiNetworkSpecifier 而不是让用户去系统设置里手动连：配网信息保存一次，
 * 以后每次投屏自动重连，断线按 1s→2s→4s→8s→15s 退避重试。
 *
 * 两个刻意的设计：
 * 1. 如果手机已经连着这个热点（用户手动连的），直接复用，不再弹系统配网框；
 * 2. 热点不在扫描列表里时不去 requestNetwork——那会让系统弹一个永远转圈的
 *    “正在搜索设备”，而是静默等待热点出现。
 */
class WifiBikeLink(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var attempt = 0
    private var warnedSsidUnreadable = false

    /**
     * 扫描列表为空时是否还允许盲发一次 requestNetwork。
     * 首次允许（热点可能刚开、扫描结果还是旧的），失败一次后就只等扫描到再说，
     * 免得系统“正在搜索设备”对话框反复弹。
     */
    private var allowBlindRequest = true

    @Volatile
    var network: Network? = null
        private set

    @Volatile
    var ssid: String = ""
        private set

    fun connect(targetSsid: String, password: String) {
        release()
        ssid = targetSsid
        if (targetSsid.isBlank()) {
            LinkState.setWifi("使用当前网络", Stage.WAIT)
            log("[WIFI] 未配置车辆热点，使用手机当前网络")
            return
        }

        adoptExistingConnection(targetSsid)?.let { existing ->
            network = existing
            if (Config.bindProcessToBike) {
                runCatching { manager.bindProcessToNetwork(existing) }
            }
            LinkState.setWifi("已连接 $targetSsid", Stage.OK)
            log("[WIFI] 复用系统已连接的热点 $targetSsid")
            return
        }

        if (!isSsidVisible(targetSsid)) {
            LinkState.setWifi("未发现热点 $targetSsid", Stage.ERROR)
            log("[WIFI] 扫描列表里暂时没有 $targetSsid，等待热点开启（不弹系统配网框）")
            scheduleRetry(targetSsid, password)
            return
        }

        val specifier = WifiNetworkSpecifier.Builder().apply {
            setSsid(targetSsid)
            if (password.isNotBlank()) setWpa2Passphrase(password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                this@WifiBikeLink.network = network
                attempt = 0
                allowBlindRequest = true
                if (Config.bindProcessToBike) {
                    runCatching { manager.bindProcessToNetwork(network) }
                }
                LinkState.setWifi("已连接 $targetSsid", Stage.OK)
                log("[WIFI] 已连接 $targetSsid")
            }

            override fun onUnavailable() {
                allowBlindRequest = false
                LinkState.setWifi("连接失败，重试中", Stage.ERROR)
                log("[WIFI] 热点不可达，稍后重试")
                scheduleRetry(targetSsid, password)
            }

            override fun onLost(network: Network) {
                if (this@WifiBikeLink.network == network) {
                    this@WifiBikeLink.network = null
                    LinkState.setWifi("已断开，重连中", Stage.ERROR)
                    log("[WIFI] 热点断开")
                    scheduleRetry(targetSsid, password)
                }
            }
        }
        callback = networkCallback
        LinkState.setWifi("正在连接 $targetSsid", Stage.WAIT)
        log("[WIFI] 请求连接 $targetSsid")
        try {
            manager.requestNetwork(request, networkCallback, 30_000)
        } catch (error: Exception) {
            log("[WIFI] 请求失败 ${error.javaClass.simpleName}: ${error.message}")
            LinkState.setWifi("请求失败", Stage.ERROR)
        }
    }

    /** 手机当前已经连着目标热点时，直接拿来用。 */
    private fun adoptExistingConnection(targetSsid: String): Network? {
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull() ?: return null
        val raw = info.ssid?.trim('"')
        if (raw.isNullOrBlank() || raw == "<unknown ssid>" || raw == WifiManager.UNKNOWN_SSID) {
            // Android 13+ 没给位置权限时读不到名称，只能走 requestNetwork（会弹系统配网框）
            if (!warnedSsidUnreadable) {
                warnedSsidUnreadable = true
                log("[WIFI] 读不到当前 Wi-Fi 名称（缺位置权限），改为直接请求连接")
            }
            return null
        }
        val currentSsid = raw
        if (currentSsid != targetSsid) return null
        val active = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(active) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val address = manager.getLinkProperties(active)?.linkAddresses
            ?.map(LinkAddress::getAddress)
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
            ?: return null
        return if (!address.isAnyLocalAddress) active else null
    }

    private fun isSsidVisible(targetSsid: String): Boolean {
        runCatching { wifiManager?.startScan() }
        val results = runCatching { wifiManager?.scanResults }.getOrNull()
        if (results.isNullOrEmpty()) return allowBlindRequest
        return results.any { it.SSID == targetSsid }
    }

    private fun scheduleRetry(targetSsid: String, password: String) {
        attempt++
        val delay = when {
            attempt <= 1 -> 1_000L
            attempt == 2 -> 2_000L
            attempt == 3 -> 4_000L
            attempt == 4 -> 8_000L
            else -> 15_000L
        }
        worker("morelife-wifi-retry") {
            if (!sleepQuietly(delay)) return@worker
            if (ssid != targetSsid || network != null) return@worker
            if (!isSsidVisible(targetSsid)) {
                // 热点还没出现：继续静默等，别把系统配网对话框一次次弹到用户脸上
                LinkState.setWifi("未发现热点 $targetSsid，等待中", Stage.ERROR)
                log("[WIFI] 仍未发现 $targetSsid，${delay / 1000}s 后再试")
                scheduleRetry(targetSsid, password)
                return@worker
            }
            connect(targetSsid, password)
        }
    }

    fun release() {
        val pending = callback
        callback = null
        if (pending != null) runCatching { manager.unregisterNetworkCallback(pending) }
        if (network != null) {
            runCatching { manager.bindProcessToNetwork(null) }
        }
        network = null
    }
}
