package app.morelife.keys

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.SystemClock
import app.morelife.core.MLog
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import java.util.UUID

/**
 * 车机蓝牙的识别与保活。
 *
 * 手把按键是仪表通过**蓝牙 AVRCP** 发给手机的，和 Wi-Fi 上的 PXC 投屏链路完全无关。
 * 所以想收按键，手机必须和仪表的蓝牙（媒体音频）连着——这条链路断了，
 * 无论画面多流畅，按键都不会有任何反应。
 *
 * 这里只做两件事：
 *  1. 按名字认出车机（CFMOTO-xxxx / MotoPlay / Car Multimedia 之类）；
 *  2. A2DP 掉线时有限次、带退避地请求系统重连，不跟系统抢状态
 *     （系统正在连接/断开时再发请求只会把链路搅乱）。
 */
object BikeBluetooth {
    /** 车机蓝牙名的常见写法，命中一个就算。 */
    private val HINTS = listOf(
        "CFMOTO",
        "MOTOPLAY",
        "MOTO PLAY",
        "CAR MULTIMEDIA",
        "CARBT",
        "CAR BT",
    )

    fun matches(name: String?): Boolean {
        val text = name?.trim().orEmpty()
        if (text.isEmpty()) return false
        return HINTS.any { text.contains(it, ignoreCase = true) }
    }

    /** A2DP Sink / Source 的 UUID。车机如果两个都没有，就压根不提供媒体音频。 */
    private val A2DP_SINK: UUID = UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb")
    private val A2DP_SOURCE: UUID = UUID.fromString("0000110a-0000-1000-8000-00805f9b34fb")

    /**
     * 这台设备是否提供 A2DP。
     *
     * 实测的 CFMOTO 仪表只广播 HSP/HFP/AVRCP（连上后 A2DP 计数一直是 0），按键照样能收到。
     * 之前不认识这一点，保活线程会一直请求一个不可能成功的 A2DP 连接，诊断里也写“未连接”，
     * 把人往“蓝牙没连上”的方向带。
     *
     * uuids 读不到时按“支持”处理：宁可多试一次，也不要因为拿不到 SDP 缓存就放弃。
     */
    @SuppressLint("MissingPermission")
    fun supportsA2dp(device: BluetoothDevice?): Boolean {
        if (device == null) return false
        val uuids = runCatching { device.uuids }.getOrNull() ?: return true
        if (uuids.isEmpty()) return true
        return uuids.any { it.uuid == A2DP_SINK || it.uuid == A2DP_SOURCE }
    }

    /**
     * 车机蓝牙链路的一句话状态，给心跳和诊断报告共用。
     *
     * 关键区别：**A2DP 不代表按键可用**。HFP/AVRCP 连着就能收到车把键，而这台仪表
     * 本来就没有 A2DP（没有喇叭，也不需要媒体音频）。
     */
    @SuppressLint("MissingPermission")
    fun linkState(context: Context): String {
        if (!hasPermission(context)) return "缺 BLUETOOTH_CONNECT"
        val adapter = adapter(context) ?: return "没有蓝牙适配器"
        if (!adapter.isEnabled) return "蓝牙关闭"
        val bike = bondedBike(context) ?: return "未找到已配对车机"
        val name = deviceLabel(bike).ifBlank { "车机" }
        val a2dp = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val hfp = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
        val hasA2dp = supportsA2dp(bike)
        return when {
            a2dp -> "$name · A2DP 已连（声音会走车机）"
            hfp && !hasA2dp -> "$name · HFP/AVRCP 已连（该车机无 A2DP，按键可用）"
            hfp -> "$name · HFP 已连，A2DP 未连"
            else -> "$name · 未连接"
        }
    }

    /** 音频输出里这台设备是不是车机（无喇叭，绝不能把声音送过去）。 */
    fun isBikeOutput(device: AudioDeviceInfo?): Boolean {
        if (device == null) return false
        if (device.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
            device.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            return false
        }
        return matches(device.productName?.toString())
    }

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun adapter(context: Context): BluetoothAdapter? =
        runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()

    @SuppressLint("MissingPermission")
    fun bondedBike(context: Context): BluetoothDevice? {
        if (!hasPermission(context)) return null
        val adapter = adapter(context) ?: return null
        return runCatching { adapter.bondedDevices?.firstOrNull { matches(it.name) } }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    fun deviceLabel(device: BluetoothDevice?): String =
        if (device == null) "" else runCatching { device.name }.getOrNull().orEmpty()

    /**
     * 车机蓝牙“能不能把按键送过来”。
     *
     * 手把键走 AVRCP，AVRCP 附着在 HFP（耳机）或 A2DP（媒体）任一条链路上；
     * CFMOTO 这类仪表只有 HFP，所以**不能只认 A2DP**——否则会得出
     * “车机没连、不用接管音量”的错误结论，绝对音量车型的短按就全丢了。
     */
    @SuppressLint("MissingPermission")
    fun bikeLinked(context: Context): Boolean {
        val adapter = adapter(context) ?: return false
        if (!adapter.isEnabled) return false
        if (!hasPermission(context)) return false
        val bike = bondedBike(context) ?: return false
        return runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.HEADSET) ==
                BluetoothProfile.STATE_CONNECTED ||
                adapter.getProfileConnectionState(BluetoothProfile.A2DP) ==
                BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
    }

    /** A2DP 链路在不在。读不到就当作“不知道”，别误判。 */
    @SuppressLint("MissingPermission")
    fun a2dpConnected(context: Context): Boolean {
        val adapter = adapter(context) ?: return false
        if (!hasPermission(context)) return false
        return runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
        }.getOrDefault(false)
    }
}

/**
 * A2DP 保活：只在“确实没连上”时才请求连接，最多 3 次，间隔 15s / 60s。
 *
 * 隐藏 API `BluetoothProfile.connect(device)` 在部分 ROM 上不可用（会抛异常），
 * 那就在这里停手，把提示留给用户去系统蓝牙里手动连。
 */
class BikeA2dpKeeper(
    private val context: Context,
    private val log: (String) -> Unit = { MLog.i(it) },
) {
    private companion object {
        const val MAX_ATTEMPTS = 3
        const val POLL_MS = 5_000L
    }

    @Volatile
    private var running = false

    private var thread: Thread? = null

    @Volatile
    private var proxy: BluetoothProfile? = null

    private var proxyRequested = false
    private var attempts = 0
    private var nextAttemptAt = 0L
    private var lastState = -1

    /** 车机 A2DP 是否已连上，界面与诊断报告可以直接读。 */
    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    var bikeName: String = ""
        private set

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            proxy = service
            attempts = 0
            nextAttemptAt = 0L
            log("[BTN] A2DP 服务就绪")
        }

        override fun onServiceDisconnected(profile: Int) {
            proxy = null
            proxyRequested = false
            log("[BTN] A2DP 服务断开，下一轮重取")
        }
    }

    fun start() {
        if (running) return
        running = true
        thread = worker("morelife-bt-a2dp") {
            while (running) {
                runCatching { tick() }
                if (!sleepQuietly(POLL_MS)) break
            }
            closeProxy()
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        closeProxy()
        connected = false
    }

    @SuppressLint("MissingPermission")
    private fun tick() {
        if (!BikeBluetooth.hasPermission(context)) {
            logOnce("[BTN] 没有 BLUETOOTH_CONNECT 权限，收不到车把按键")
            return
        }
        val adapter = BikeBluetooth.adapter(context)
        if (adapter == null || !adapter.isEnabled) {
            logOnce("[BTN] 蓝牙未开启，车把按键不可用")
            connected = false
            return
        }
        val bike = BikeBluetooth.bondedBike(context)
        if (bike == null) {
            logOnce("[BTN] 未找到已配对的车机蓝牙，请先在系统蓝牙里配对")
            connected = false
            return
        }
        bikeName = BikeBluetooth.deviceLabel(bike)

        // 先看这台车机到底有没有 A2DP。CFMOTO 这类无喇叭仪表只广播 HSP/HFP/AVRCP，
        // 去连 A2DP 只会一直 accepted=false；按键走 AVRCP，本来就不需要 A2DP。
        if (!BikeBluetooth.supportsA2dp(bike)) {
            connected = false
            logOnce("[BTN] $bikeName 不提供 A2DP（HFP/AVRCP 直连），按键正常、声音留在手机")
            return
        }

        if (!proxyRequested) {
            proxyRequested = true
            val requested = runCatching {
                adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
            }.getOrElse {
                proxyRequested = false
                log("[BTN] 取 A2DP 代理失败 ${it.javaClass.simpleName}")
                false
            }
            if (!requested) proxyRequested = false
        }

        val rawState = runCatching { adapter.getProfileConnectionState(BluetoothProfile.A2DP) }
            .getOrDefault(-1)
        if (rawState != lastState) {
            lastState = rawState
            log("[BTN] A2DP($bikeName) 状态 ${stateName(rawState)}")
        }
        connected = rawState == BluetoothProfile.STATE_CONNECTED
        when (rawState) {
            BluetoothProfile.STATE_CONNECTED -> {
                attempts = 0
                nextAttemptAt = 0L
            }

            BluetoothProfile.STATE_DISCONNECTED -> tryConnect(bike)
            // CONNECTING / DISCONNECTING / 未知：等系统自己走完，别插手
            else -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryConnect(bike: BluetoothDevice) {
        val now = SystemClock.elapsedRealtime()
        if (attempts >= MAX_ATTEMPTS || now < nextAttemptAt) return
        val service = proxy ?: return
        attempts++
        val accepted = runCatching {
            service.javaClass.getMethod("connect", BluetoothDevice::class.java)
                .invoke(service, bike) as? Boolean ?: true
        }.getOrElse {
            log("[BTN] 无法自动连接 A2DP（${it.javaClass.simpleName}），请在系统蓝牙里手动连接车机")
            attempts = MAX_ATTEMPTS
            false
        }
        nextAttemptAt = now + when (attempts) {
            1 -> 15_000L
            2 -> 60_000L
            else -> Long.MAX_VALUE
        }
        log("[BTN] 请求连接车机 A2DP 第 $attempts 次 accepted=$accepted")
    }

    private fun closeProxy() {
        val service = proxy ?: return
        proxy = null
        proxyRequested = false
        val adapter = BikeBluetooth.adapter(context)
        if (adapter != null) runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, service) }
    }

    private fun stateName(state: Int): String = when (state) {
        BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
        BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
        BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
        BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
        else -> "UNKNOWN($state)"
    }

    /** 同样的提示不重复刷屏：只在第一次出现时记一行。 */
    private var warned: String = ""

    private fun logOnce(message: String) {
        if (warned == message) return
        warned = message
        log(message)
    }
}
