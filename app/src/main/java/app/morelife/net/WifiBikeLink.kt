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
 * 几条踩过坑的规则：
 * 1. 手机已经连着这个热点（用户手动连的）就直接复用，不再弹系统配网框；
 * 2. 热点不在扫描列表里时不去 requestNetwork——那会让系统弹一个永远转圈的
 *    “正在搜索设备”，而是静默等待热点出现；
 * 3. **对已经连着同一个热点的网络再 requestNetwork 会重新关联**，正在用的
 *    socket 会被系统全部 abort。所以“已连上”时 connect() 必须直接返回；
 * 4. release() 必须让所有重试线程停下——否则上次会话的退避线程醒来后会把
 *    这次会话刚建好的连接踢掉（1.1.20 首连断联就是这么来的）；
 * 5. 复用路径也要挂 onLost 监听，并在 supervisor 里逐轮校验，避免网络对象
 *    失效后一直卡在“等待车辆 Wi-Fi”。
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
    private var password: String = ""

    /** 本次会话是否还该继续重试。release() 置 false，所有退避线程随之退出。 */
    @Volatile
    private var active = false

    /**
     * 这次的网络是“猜”来的：读不到当前 Wi-Fi 名称时先复用现有网络，
     * 若仪表迟迟不连进来，就改走正式的 requestNetwork。
     */
    @Volatile
    private var guessed = false

    /** 仪表确实连进来了（由 DashSession 告知），猜来的网络就此确认。 */
    @Volatile
    private var confirmed = false

    /** 连续校验失败的次数：网络对象偶尔取不到 capabilities，别一秒就重建。 */
    private var invalidStreak = 0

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
        start(targetSsid, password, allowGuessAdopt = true)
    }

    private fun start(targetSsid: String, password: String, allowGuessAdopt: Boolean) {
        if (targetSsid.isBlank()) {
            release()
            ssid = ""
            LinkState.setWifi("使用当前网络", Stage.WAIT)
            log("[WIFI] 未配置车辆热点，使用手机当前网络")
            return
        }
        // 已经连着目标热点：再下发一次请求会让系统重新关联，正在用的 socket 全被 abort。
        if (network != null && ssid == targetSsid) {
            log("[WIFI] 已连着 $targetSsid，忽略重复连接请求")
            return
        }
        release()
        active = true
        confirmed = false
        invalidStreak = 0
        ssid = targetSsid
        this.password = password

        val current = currentWifi()
        val name = currentSsid()
        if (current != null && name == targetSsid) {
            adopt(current, targetSsid, password, guessed = false)
            return
        }
        if (current != null && name == null && allowGuessAdopt) {
            // 读不到名称（Android 13+ 没给位置权限）。以前这里直接 requestNetwork，
            // 结果就是“读不到当前 Wi-Fi 名称 → 请求连接 → 四路 socket 全断”。
            // 现在先复用现有网络；20 秒内仪表没连进来，watchdog 再改走正式请求。
            adopt(current, targetSsid, password, guessed = true)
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
                if (!active) return
                this@WifiBikeLink.network = network
                attempt = 0
                allowBlindRequest = true
                confirmed = true
                guessed = false
                if (Config.bindProcessToBike) {
                    runCatching { manager.bindProcessToNetwork(network) }
                }
                LinkState.setWifi("已连接 $targetSsid", Stage.OK)
                log("[WIFI] 已连接 $targetSsid")
            }

            override fun onUnavailable() {
                if (!active) return
                allowBlindRequest = false
                LinkState.setWifi("连接失败，重试中", Stage.ERROR)
                log("[WIFI] 热点不可达，稍后重试")
                scheduleRetry(targetSsid, password)
            }

            override fun onLost(network: Network) {
                if (!active) return
                if (this@WifiBikeLink.network == network) {
                    this@WifiBikeLink.network = null
                    guessed = false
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

    /** 直接拿系统当前这条 Wi-Fi 用，不再 requestNetwork。 */
    private fun adopt(net: Network, targetSsid: String, password: String, guessed: Boolean) {
        network = net
        this.guessed = guessed
        attempt = 0
        if (Config.bindProcessToBike) {
            runCatching { manager.bindProcessToNetwork(net) }
        }
        watchLost(targetSsid, password)
        if (guessed) {
            LinkState.setWifi("复用当前 Wi-Fi", Stage.WAIT)
            log("[WIFI] 读不到热点名，先复用当前 Wi-Fi（20s 内没仪表连入就改请求连接）")
            guessWatchdog(targetSsid, password)
        } else {
            LinkState.setWifi("已连接 $targetSsid", Stage.OK)
            log("[WIFI] 复用系统已连接的热点 $targetSsid")
        }
    }

    /**
     * 复用别人的网络时也要知道它什么时候没了。
     * 注册一个只监听 Wi-Fi 传输的 callback 不会触发任何连接动作，只收 onLost。
     */
    private fun watchLost(targetSsid: String, password: String) {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (!active) return
                if (this@WifiBikeLink.network == network) {
                    this@WifiBikeLink.network = null
                    this@WifiBikeLink.guessed = false
                    LinkState.setWifi("已断开，重连中", Stage.ERROR)
                    log("[WIFI] 热点断开")
                    scheduleRetry(targetSsid, password)
                }
            }
        }
        callback = watcher
        runCatching { manager.registerNetworkCallback(request, watcher) }
            .onFailure { log("[WIFI] 监听网络断开失败 ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** 猜来的网络 20 秒内没等到仪表，说明多半连错了，改走正式 requestNetwork。 */
    private fun guessWatchdog(targetSsid: String, password: String) {
        worker("morelife-wifi-guess") {
            if (!sleepQuietly(GUESS_GRACE_MS)) return@worker
            if (!active || !guessed || confirmed) return@worker
            log("[WIFI] 复用的网络 ${GUESS_GRACE_MS / 1000}s 内没有仪表连入，改为请求连接 $targetSsid")
            network = null
            start(targetSsid, password, allowGuessAdopt = false)
        }
    }

    /**
     * supervisor 每轮调用：网络对象还在、还是 Wi-Fi、还有 IPv4 才算数。
     * 失效就清空并安排重连——这就是 1.1.20 “断联后再也连不回来”的解药。
     */
    fun validate(): Network? {
        val current = network ?: return null
        val usable = manager.getNetworkCapabilities(current)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && ipv4Of(current) != null
        if (usable) {
            invalidStreak = 0
            return current
        }
        // 连续 3 秒都不可用才动：取 capabilities 偶尔会短暂返回 null。
        if (++invalidStreak < 3) return current
        invalidStreak = 0
        network = null
        guessed = false
        LinkState.setWifi("已断开，重连中", Stage.ERROR)
        log("[WIFI] 当前网络已失效，重新连接 $ssid")
        if (active) scheduleRetry(ssid, password)
        return null
    }

    /** 仪表连进来了：猜来的网络就此确认，watchdog 不再降级。 */
    fun confirm() {
        confirmed = true
        guessed = false
    }

    private fun currentWifi(): Network? {
        val active = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(active) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val address = ipv4Of(active) ?: return null
        return if (!address.isAnyLocalAddress) active else null
    }

    private fun ipv4Of(net: Network): Inet4Address? = manager.getLinkProperties(net)?.linkAddresses
        ?.map(LinkAddress::getAddress)
        ?.filterIsInstance<Inet4Address>()
        ?.firstOrNull { !it.isLoopbackAddress }

    /** 当前 Wi-Fi 的名称；读不到（没位置权限）返回 null。 */
    private fun currentSsid(): String? {
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull() ?: return null
        val raw = info.ssid?.trim('"')
        if (raw.isNullOrBlank() || raw == "<unknown ssid>" || raw == WifiManager.UNKNOWN_SSID) {
            if (!warnedSsidUnreadable) {
                warnedSsidUnreadable = true
                log("[WIFI] 读不到当前 Wi-Fi 名称（缺位置权限），按当前网络推断")
            }
            return null
        }
        return raw
    }

    private fun isSsidVisible(targetSsid: String): Boolean {
        runCatching { wifiManager?.startScan() }
        val results = runCatching { wifiManager?.scanResults }.getOrNull()
        if (results.isNullOrEmpty()) return allowBlindRequest
        return results.any { it.SSID == targetSsid }
    }

    private fun scheduleRetry(targetSsid: String, password: String) {
        if (!active) return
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
            // 关键：会话已停（release 走过）就彻底退出，别去动下一次会话的连接。
            if (!active) return@worker
            if (ssid != targetSsid || network != null) return@worker
            if (!isSsidVisible(targetSsid)) {
                // 热点还没出现：继续静默等，别把系统配网对话框一次次弹到用户脸上
                LinkState.setWifi("未发现热点 $targetSsid，等待中", Stage.ERROR)
                log("[WIFI] 仍未发现 $targetSsid，${delay / 1000}s 后再试")
                scheduleRetry(targetSsid, password)
                return@worker
            }
            start(targetSsid, password, allowGuessAdopt = true)
        }
    }

    fun release() {
        active = false
        guessed = false
        confirmed = false
        invalidStreak = 0
        val pending = callback
        callback = null
        if (pending != null) runCatching { manager.unregisterNetworkCallback(pending) }
        if (network != null) {
            runCatching { manager.bindProcessToNetwork(null) }
        }
        network = null
    }

    private companion object {
        /** 复用一个“叫不出名字”的网络时，等仪表连入的宽限期。 */
        const val GUESS_GRACE_MS = 20_000L
    }
}
