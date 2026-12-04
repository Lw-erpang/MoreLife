package app.morelife.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import app.morelife.audio.AudioOut
import app.morelife.carlife.CarLifeWire
import app.morelife.carlife.SenderDetector
import app.morelife.dash.IpBook
import app.morelife.keys.BikeBluetooth
import app.morelife.keys.HandlebarKeys
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 诊断报告：把“现场”一次性打包——设备、权限、网络、端口连通性、链路状态、完整日志。
 *
 * 真机联调时最费时间的就是反复问“现在到底哪一段断了”。有了这份报告，
 * 连不上车机时先跑一遍自检，症状和原因基本能直接对上。
 */
object Diag {

    private const val DASH_PORT = 10930

    data class Check(val name: String, val ok: Boolean, val detail: String) {
        fun line(): String = "${if (ok) "[OK]" else "[!!]"} $name：$detail"
    }

    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun report(context: Context, includeChecks: Boolean = true): String {
        val builder = StringBuilder()
        builder.append("MoreLife 诊断报告\n")
        builder.append("生成时间：").append(clock.format(Date())).append('\n')
        builder.append("版本：").append(appVersion(context)).append('\n')

        builder.append("\n—— 设备 ——\n")
        builder.append("型号：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        builder.append("设备代号：").append(Build.DEVICE).append(" / ").append(Build.PRODUCT).append('\n')
        builder.append("Android：").append(Build.VERSION.RELEASE)
            .append("（SDK ").append(Build.VERSION.SDK_INT).append("）\n")
        builder.append("ABI：").append(Build.SUPPORTED_ABIS.joinToString(", ")).append('\n')

        builder.append("\n—— 车辆 ——\n")
        val vehicle = Garage.active()
        builder.append("名称：").append(vehicle.displayName).append('\n')
        builder.append("热点：").append(vehicle.ssid.ifBlank { "（未配置，使用当前网络）" }).append('\n')
        builder.append("仪表 IP：").append(vehicle.host.ifBlank { "（自动发现）" }).append('\n')
        if (vehicle.model.isNotBlank()) builder.append("产品型号：").append(vehicle.model).append('\n')
        if (vehicle.mac.isNotBlank()) builder.append("MAC：").append(vehicle.mac).append('\n')
        builder.append("库中车辆：").append(Garage.all().size).append(" 辆（报告对应当前选中车辆）\n")

        builder.append("\n—— 配置 ——\n")
        builder.append("兜底画布：").append(Config.fallbackWidth).append('×').append(Config.fallbackHeight)
            .append(" @ ").append(Config.targetFps).append("fps\n")
        builder.append("仪表画布：").append(
            if (Config.canvasWidth > 0) "${Config.canvasWidth}×${Config.canvasHeight}（上次 cmd16 学到）"
            else "尚未学到（本次启动按兜底画布请求）",
        ).append('\n')
        builder.append("通路策略：").append(Config.videoMode)
            .append(" · 底部留黑 ").append(Config.bottomInsetPx).append("px\n")
        val audioLine = when {
            !Config.audioEnabled -> "静音"
            Config.audioForceSpeaker -> "手机播放 · 强制扬声器"
            else -> "手机播放 · 跟随系统路由"
        }
        builder.append("音频：").append(audioLine).append('\n')
        builder.append("绑定热点网络：").append(if (Config.bindProcessToBike) "是" else "否").append('\n')

        builder.append("\n—— 车把按键 ——\n")
        builder.append(keysBlock(context))

        builder.append("\n—— 音频 ——\n")
        builder.append(audioBlock(context))

        builder.append("\n—— 权限 ——\n")
        requiredPermissionRows(context).forEach { (name, granted) ->
            builder.append(if (granted) "[OK] " else "[!!] ").append(shortName(name)).append('\n')
        }
        optionalPermissionRows(context).forEach { (name, granted, note) ->
            builder.append(if (granted) "[OK] " else "[--] ").append(shortName(name))
                .append(if (granted) "" else "（可选，$note）").append('\n')
        }

        builder.append("\n—— 网络 ——\n")
        builder.append(networkBlock(context))

        if (includeChecks) {
            builder.append("\n—— 自检 ——\n")
            checks(context).forEach { builder.append(it.line()).append('\n') }
        }

        builder.append("\n—— 链路 ——\n")
        builder.append(linkBlock())

        builder.append("\n—— 日志 ——\n")
        builder.append(MLog.dump()).append('\n')
        return builder.toString()
    }

    // ---------------- 车把按键 ----------------

    /**
     * 手把键全走蓝牙 AVRCP：投屏画面再正常，蓝牙没连上也不会有任何反应。
     *
     * 这里刻意分开写「链路状态」和「有没有收到键」：A2DP 未连不等于按键不可用
     * （CFMOTO 这类仪表只有 HFP/AVRCP），混成一句话会把排查带偏。
     */
    private fun keysBlock(context: Context): String {
        val builder = StringBuilder()
        builder.append("接管：").append(if (Config.keysEnabled) "开" else "关")
            .append(" · 捕获中：").append(if (HandlebarKeys.capturing) "是" else "否").append('\n')
        builder.append("本次收到：").append(HandlebarKeys.keysSeen).append(" 个键 · ")
            .append(HandlebarKeys.volumeSeen).append(" 次音量事件")
        val lastKey = HandlebarKeys.lastKeyAt
        if (lastKey > 0) {
            val ago = (android.os.SystemClock.elapsedRealtime() - lastKey) / 1000
            builder.append(" · 最近一次 ").append(ago).append("s 前")
        }
        builder.append('\n')
        builder.append("长按阈值：").append(HandlebarKeys.longPressMs(context))
            .append("ms · 连发间隔 ").append(HandlebarKeys.REPEAT_MS).append("ms\n")
        builder.append("蓝牙链路：").append(BikeBluetooth.linkState(context)).append('\n')
        if (!BikeBluetooth.hasPermission(context)) {
            return builder.toString()
        }
        val adapter = BikeBluetooth.adapter(context) ?: return builder.toString()
        builder.append("A2DP：").append(if (BikeBluetooth.a2dpConnected(context)) "已连接" else "未连接")
            .append(" · HFP：")
            .append(
                if (runCatching {
                        adapter.getProfileConnectionState(android.bluetooth.BluetoothProfile.HEADSET) ==
                            android.bluetooth.BluetoothProfile.STATE_CONNECTED
                    }.getOrDefault(false)
                ) "已连接" else "未连接",
            )
            .append('\n')
        return builder.toString()
    }

    // ---------------- 音频 ----------------

    /**
     * 音频段解决的问题：日志显示“已送出 xxKB”但一点声都没有时，
     * 到底是没写进去、音量是 0、还是出口被旁路到了虚拟声卡。
     */
    private fun audioBlock(context: Context): String {
        val builder = StringBuilder()
        val manager = context.getSystemService(AudioManager::class.java)
        if (manager == null) {
            builder.append("音频服务不可用\n")
            return builder.toString()
        }
        val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val muted = manager.isStreamMute(AudioManager.STREAM_MUSIC)
        builder.append("媒体音量：").append(volume).append('/').append(max)
            .append(if (muted) "（静音）" else "").append('\n')
        builder.append("模式：").append(
            when (manager.mode) {
                AudioManager.MODE_NORMAL -> "NORMAL"
                AudioManager.MODE_RINGTONE -> "RINGTONE"
                AudioManager.MODE_IN_CALL -> "IN_CALL"
                AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
                else -> "MODE_${manager.mode}"
            },
        ).append('\n')
        val devices = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .joinToString(", ") { "${deviceName(it.type)}·${it.productName}" }
        }.getOrDefault("读取失败")
        builder.append("输出设备：").append(devices).append('\n')
        builder.append("运行时：").append(AudioOut.Stats.format)
            .append(" · 出口 ").append(AudioOut.Stats.route)
            .append(" · 已播放 ").append(AudioOut.Stats.writtenKb).append("KB")
            .append(if (AudioOut.Stats.note.isBlank()) "" else " · ${AudioOut.Stats.note}")
            .append('\n')
        // 输入侧目前不采集：语音走 CarLife 的 0x10066 让发送端自己录，
        // 发不出去时退到系统语音助手。这里写清楚，免得以后误以为有采集线程没起来。
        val mic = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .joinToString(", ") { "${deviceName(it.type)}·${it.productName}" }
        }.getOrDefault("读取失败")
        val recording = granted(context, Manifest.permission.RECORD_AUDIO)
        builder.append("输入设备：").append(mic).append('\n')
        builder.append("输入采集：本应用不录音（语音交给发送端 / 系统助手）· RECORD_AUDIO ")
            .append(if (recording) "已授予" else "未授予")
            .append('\n')
        return builder.toString()
    }

    private fun deviceName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙媒体"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
        AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "虚拟声卡(被采集)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙 LE 耳机"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙 LE 音箱"
        else -> "type=$type"
    }

    // ---------------- 网络 ----------------

    private fun networkBlock(context: Context): String {
        val builder = StringBuilder()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)

        val network = manager?.activeNetwork
        val capabilities = network?.let { manager?.getNetworkCapabilities(it) }
        val properties = network?.let { manager?.getLinkProperties(it) }

        // 车机热点没有外网，系统会把移动数据当成默认网络；投屏实际走的是 Wi-Fi。
        // 所以 Wi-Fi 相关的行一律看 Wi-Fi 那张网卡，不看默认网络。
        val wifiNet = wifiNetwork(manager)
        val wifiCaps = wifiNet?.let { manager?.getNetworkCapabilities(it) }
        val wifiProps = wifiNet?.let { manager?.getLinkProperties(it) }

        val ssid = readSsid(wifiCaps ?: capabilities, wifiManager)
        builder.append("当前 Wi-Fi：").append(
            ssid ?: "名称读取受限（Android 13+ 需位置权限；不影响投屏）",
        ).append('\n')

        builder.append("传输类型：").append(
            when {
                capabilities == null -> "无活动网络"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
                else -> "其它"
            },
        ).append('\n')

        val ip = properties?.linkAddresses
            ?.map(LinkAddress::getAddress)
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
        builder.append("本机 IP：").append(ip?.let { "${it.hostAddress}（${prefixOf(properties, it)}）" } ?: "无").append('\n')

        val gateway = properties?.routes?.firstOrNull { it.isDefaultRoute }?.gateway
        builder.append("默认网关：").append(gateway?.hostAddress ?: "无").append('\n')

        val dns = properties?.dnsServers?.joinToString(", ") { it.hostAddress ?: "?" }
        builder.append("DNS：").append(dns?.ifBlank { "无" } ?: "无").append('\n')

        // 默认网络不是 Wi-Fi 时（热点没网、手机在用流量），单独把 Wi-Fi 侧地址列出来，
        // 否则报告里那串 IP 是运营商的，看着像“没连上热点”。
        val wifiIp = wifiProps?.linkAddresses
            ?.map(LinkAddress::getAddress)
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
        if (wifiNet != null && wifiNet != network) {
            val wifiGateway = wifiProps?.routes?.firstOrNull { it.isDefaultRoute }?.gateway
            builder.append("Wi-Fi 地址：")
                .append(wifiIp?.let { "${it.hostAddress}（${prefixOf(wifiProps, it)}）" } ?: "无")
                .append(" · 网关 ").append(wifiGateway?.hostAddress ?: "无")
                .append('\n')
        }

        val sender = SenderDetector.detect(context)
        builder.append("发送端：").append(sender ?: "未检测到 CarWith / CarLife+").append('\n')

        val freq = ((wifiCaps?.transportInfo as? android.net.wifi.WifiInfo)
            ?: (capabilities?.transportInfo as? android.net.wifi.WifiInfo)
            ?: runCatching { wifiManager?.connectionInfo }.getOrNull())?.frequency ?: 0
        if (freq > 0) {
            builder.append("Wi-Fi 频段：").append(if (freq >= 5000) "5GHz（$freq）" else "2.4GHz（$freq）").append('\n')
        }
        return builder.toString()
    }

    /**
     * 找出 Wi-Fi 那张网卡。车机热点不通外网时，系统的默认网络是移动数据，
     * 但投屏（10920/10921/10922 与仪表发现）全部走 Wi-Fi，诊断必须按 Wi-Fi 判断。
     */
    private fun wifiNetwork(manager: ConnectivityManager?): android.net.Network? {
        if (manager == null) return null
        return runCatching {
            manager.allNetworks.firstOrNull { net ->
                manager.getNetworkCapabilities(net)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrNull()
    }

    /**
     * 读当前 Wi-Fi 名称。Android 13 起 SSID 受位置权限限制，读不到时返回 null，
     * 由调用方按“跳过校验”处理——绝不能把“读不到”当成“连错了”。
     */
    private fun readSsid(capabilities: NetworkCapabilities?, wifiManager: WifiManager?): String? {
        val fromTransport = (capabilities?.transportInfo as? android.net.wifi.WifiInfo)?.ssid
        val fromManager = runCatching { wifiManager?.connectionInfo?.ssid }.getOrNull()
        return listOf(fromTransport, fromManager)
            .mapNotNull { it?.trim('"') }
            .firstOrNull { it.isNotBlank() && it != "<unknown ssid>" && it != WifiManager.UNKNOWN_SSID }
    }

    private fun prefixOf(properties: android.net.LinkProperties, address: Inet4Address): String {
        val prefix = properties.linkAddresses.firstOrNull { it.address == address }?.prefixLength
        return "/" + (prefix ?: 0)
    }

    // ---------------- 自检 ----------------

    fun checks(context: Context, portTimeoutMs: Int = 400): List<Check> {
        val result = mutableListOf<Check>()
        val sdk = Build.VERSION.SDK_INT

        // 1. 权限
        val missing = requiredPermissionRows(context).filter { !it.second }.map { it.first }
        result += Check(
            "必要权限",
            missing.isEmpty(),
            if (missing.isEmpty()) "全部已授予" else missing.joinToString(", ") { shortName(it) } + " 未授予",
        )

        // 2. 车辆 Wi-Fi
        val manager = context.getSystemService(ConnectivityManager::class.java)
        // 默认网络很可能是移动数据（热点没有外网），这里要看 Wi-Fi 那张网卡
        val wifiNet = wifiNetwork(manager)
        val network = wifiNet ?: manager?.activeNetwork
        val capabilities = network?.let { manager?.getNetworkCapabilities(it) }
        val onWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val ssid = readSsid(capabilities, context.applicationContext.getSystemService(WifiManager::class.java))
        val expected = Config.bikeSsid
        // 读不到 SSID 是权限问题，不是连错了——只校验“是否在 Wi-Fi 上”
        val ssidMatches = expected.isBlank() || ssid == null || ssid.equals(expected, ignoreCase = true)
        val ssidCheckOk = onWifi && ssidMatches
        result += Check(
            "车辆 Wi-Fi",
            ssidCheckOk,
            when {
                !onWifi -> "当前不在 Wi-Fi 上"
                ssid == null -> "已连 Wi-Fi（名称读取受限，跳过与 ${expected.ifBlank { "配置" }} 的比对）"
                expected.isBlank() -> "已连 $ssid（未配置车辆热点，不校验）"
                ssidMatches -> "已连 $expected"
                else -> "已连 $ssid，与配置的 $expected 不一致"
            },
        )

        val properties = network?.let { manager?.getLinkProperties(it) }
        val localIp = properties?.linkAddresses
            ?.map(LinkAddress::getAddress)
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
        result += Check("本机地址", localIp != null, localIp?.hostAddress ?: "没有拿到 IPv4 地址")

        // 3. 端口探测。会话在跑时一律跳过：仪表 10930 和发送端 7240 都可能只接受
        // 单个客户端，随手一戳就可能把自己的链路顶掉——这时候看链路行和日志信息量更大。
        val running = LinkState.read().running
        if (running) {
            result += Check(
                "端口探测",
                true,
                "投屏运行中，为避免打断会话已跳过（请看下方链路行与日志）",
            )
        } else {
            // 3a. 仪表 10930：先试配置/历史地址，再试网关
            val candidates = buildList {
                Config.dashHost.takeIf { it.isNotBlank() }?.let { add(it) }
                runCatching { IpBook.load(context, expected.ifBlank { ssid ?: "" }) }.getOrNull()?.let { addAll(it) }
                (properties?.routes?.firstOrNull { it.isDefaultRoute }?.gateway as? Inet4Address)
                    ?.hostAddress?.let { add(it) }
                localIp?.let { add(gatewayOf(it).hostAddress) }
            }.distinct().take(4)

            if (candidates.isEmpty()) {
                result += Check("仪表 $DASH_PORT", false, "没有可探测的地址")
            } else {
                val hits = candidates.map { host -> host to probePort(host, DASH_PORT, portTimeoutMs, network) }
                val open = hits.firstOrNull { it.second.startsWith("开放") }
                result += Check(
                    "仪表 $DASH_PORT",
                    open != null,
                    if (open != null) {
                        "${open.first}:$DASH_PORT 可达（${open.second}）"
                    } else {
                        hits.joinToString("；") { "${it.first}:$DASH_PORT ${it.second}" }
                    },
                )
            }

            // 3b. CarLife 发送端端口：回环，以及部分固件绑定的 Wi-Fi 网卡地址
            val senderHosts = buildList {
                add("127.0.0.1")
                localIp?.hostAddress?.let { add(it) }
            }.distinct()
            val cmdProbes = senderHosts.associateWith { host ->
                probePort(host, CarLifeWire.PORT_CMD, portTimeoutMs, if (host == "127.0.0.1") null else network)
            }
            val videoProbes = senderHosts.associateWith { host ->
                probePort(host, CarLifeWire.PORT_VIDEO, portTimeoutMs, if (host == "127.0.0.1") null else network)
            }
            val senderHost = cmdProbes.entries.firstOrNull { it.value.startsWith("开放") }?.key
            result += Check(
                "CarLife 发送端端口",
                senderHost != null,
                buildString {
                    cmdProbes.forEach { (host, state) ->
                        append("cmd $host:${CarLifeWire.PORT_CMD} $state；")
                    }
                    videoProbes.forEach { (host, state) ->
                        append("video $host:${CarLifeWire.PORT_VIDEO} $state；")
                    }
                    if (senderHost != null && senderHost != "127.0.0.1") {
                        append("发送端绑在网卡地址上，已按该地址连接")
                    }
                },
            )
        }

        // 5. H.264 编码器
        val encoder = runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
                .codecInfos
                .firstOrNull { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
                }?.name
        }.getOrNull()
        result += Check("H.264 编码器", encoder != null, encoder ?: "没有找到可用编码器（只能直通）")

        if (sdk >= 37) {
            result += Check(
                "本地网络权限",
                context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") ==
                    PackageManager.PERMISSION_GRANTED,
                "Android 17 起访问局域网需要单独授权",
            )
        }
        return result
    }

    private fun requiredPermissionRows(context: Context): List<Pair<String, Boolean>> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
            list += Manifest.permission.POST_NOTIFICATIONS
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 37) list += "android.permission.ACCESS_LOCAL_NETWORK"
        return list.map { it to granted(context, it) }
    }

    /**
     * 可选权限：不影响投屏主链路，但缺了会有明确的功能缺口，所以单列出来并写清代价。
     */
    private fun optionalPermissionRows(context: Context): List<Triple<String, Boolean, String>> {
        val rows = mutableListOf<Triple<String, Boolean, String>>()
        if (Build.VERSION.SDK_INT >= 33) {
            rows += Triple(
                Manifest.permission.ACCESS_FINE_LOCATION,
                granted(context, Manifest.permission.ACCESS_FINE_LOCATION),
                "仅影响读取 Wi-Fi 名称",
            )
        }
        rows += Triple(
            Manifest.permission.RECORD_AUDIO,
            granted(context, Manifest.permission.RECORD_AUDIO),
            "语音输入要它，发送端录音时才算必需",
        )
        return rows
    }

    private fun granted(context: Context, permission: String): Boolean =
        runCatching { context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)

    private fun shortName(permission: String): String = permission.substringAfterLast('.')

    private fun probePort(host: String, port: Int, timeoutMs: Int, network: android.net.Network?): String {
        val started = SystemClock.elapsedRealtime()
        return try {
            val socket = Socket()
            network?.let { runCatching { it.bindSocket(socket) } }
            socket.use {
                it.connect(InetSocketAddress(host, port), timeoutMs)
                "开放 ${SystemClock.elapsedRealtime() - started}ms"
            }
        } catch (error: Exception) {
            val reason = when (error) {
                is java.net.SocketTimeoutException -> "超时"
                is java.net.ConnectException -> "拒绝连接"
                is java.net.NoRouteToHostException -> "路由不可达"
                else -> error.javaClass.simpleName
            }
            reason
        }
    }

    private fun gatewayOf(ip: Inet4Address): Inet4Address {
        val bytes = ip.address
        return InetAddress.getByAddress(byteArrayOf(bytes[0], bytes[1], bytes[2], 1)) as Inet4Address
    }

    // ---------------- 链路 ----------------

    private fun linkBlock(): String {
        val snapshot = LinkState.read()
        return buildString {
            append("运行中：").append(if (snapshot.running) "是" else "否").append('\n')
            append("标题：").append(snapshot.headline).append("（").append(snapshot.headlineStage).append("）\n")
            append("热点：").append(snapshot.wifi.text).append(" [").append(snapshot.wifi.stage).append("]\n")
            append("发送端：").append(snapshot.sender.text).append(" [").append(snapshot.sender.stage).append("]\n")
            append("仪表：").append(snapshot.dash.text).append(" [").append(snapshot.dash.stage).append("]\n")
            append("画面：").append(snapshot.stream.text).append(" [").append(snapshot.stream.stage).append("]\n")
        }
    }

    // ---------------- 导出 ----------------

    /**
     * 打包成 ZIP：summary.txt + 当前日志 + 上一份轮转日志 + 崩溃记录。
     *
     * 只分享一个 txt 的时候，真出问题那一次往往已经滚动出内存缓冲区了，
     * 拿到的报告里没有任何现场。ZIP 里的日志文件是落盘的那份，进程被杀也在。
     *
     * 所有内容都过一遍 [Redact]：热点密码、PSK、车辆口令不进报告。
     */
    fun export(context: Context, text: String): File? = runCatching {
        val dir = File(context.cacheDir, "diag")
        if (!dir.exists() && !dir.mkdirs()) return null
        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "morelife-diag-$stamp.zip")
        // 摘要里已经有一份内存日志，打包时掐掉——完整日志在 logs/ 下，没必要存两遍
        val summary = text.substringBefore("\n—— 日志 ——").trimEnd() +
            "\n\n（完整日志见 logs/ 目录）\n"
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            zip.put("summary.txt", Redact.of(summary))
            val logs = MLog.files()
            if (logs.isEmpty()) {
                zip.put("logs/no-log-yet.txt", "日志文件尚未生成\n")
            } else {
                logs.forEach { log ->
                    zip.put("logs/${log.name}", Redact.of(log.readText()))
                }
            }
        }
        // 只留最新一个包，cache 目录不该越攒越大
        dir.listFiles()
            ?.filter { it != file && it.name.startsWith("morelife-diag-") }
            ?.forEach { runCatching { it.delete() } }
        file
    }.getOrNull()

    private fun ZipOutputStream.put(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun appVersion(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName}（${info.longVersionCode}）"
    }.getOrDefault("未知")
}
