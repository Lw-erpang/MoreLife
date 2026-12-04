package app.morelife.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 用户配置。
 *
 * 从 v1.0.9 起配置是按车辆存的（见 [Garage]），这里保留原来的扁平属性名，
 * 全部代理到「当前车辆」。服务、编码器、音频路由这些底层模块读的还是同一组 API，
 * 换车只需要改 active id，链路代码一行都不用动。
 */
object Config {
    internal const val FILE = "morelife"

    private lateinit var sp: SharedPreferences

    @Volatile
    private var applicationContext: Context? = null

    fun init(context: Context) {
        if (!::sp.isInitialized) {
            val app = context.applicationContext
            applicationContext = app
            sp = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            Garage.init(app)
        }
    }

    /** 需要 Context 的模块（音频路由等）从这里取，不再层层传参。 */
    fun context(): Context? = applicationContext

    private fun vehicle(): Vehicle = Garage.active()

    private fun edit(block: (Vehicle) -> Vehicle) = Garage.updateActive(block)

    /** 仪表热点 SSID。留空表示“使用手机当前网络”，不做配网。 */
    var bikeSsid: String
        get() = vehicle().ssid
        set(value) = edit { it.copy(ssid = value.trim()) }

    /**
     * 仪表 IP。扫码拿到时填在这里，探测阶段优先试它，
     * 省掉一轮 /24 扫描；留空就按网关/历史地址自动发现。
     */
    var dashHost: String
        get() = vehicle().host
        set(value) = edit { it.copy(host = value.trim()) }

    /** 车辆名称：界面顶部、信息卡片、通知文案都用它。 */
    var vehicleName: String
        get() = vehicle().name
        set(value) = edit { it.copy(name = value.trim()) }

    /** 优先显示的名字：自定义名 > 热点名 > 占位。 */
    val vehicleLabel: String
        get() = vehicle().displayName

    var bikePassword: String
        get() = vehicle().password
        set(value) = edit { it.copy(password = value) }

    /**
     * 车机没在 cmd16 里下发尺寸时的兜底画布。
     * 默认 1024x515：实测车机（春风 MotoPlay）下发的画布尺寸，编码实际输出 1024x514。
     */
    var fallbackWidth: Int
        get() = vehicle().width
        set(value) = edit { it.copy(width = value.coerceIn(160, 4096)) }

    var fallbackHeight: Int
        get() = vehicle().height
        set(value) = edit { it.copy(height = value.coerceIn(120, 4096)) }

    var targetFps: Int
        get() = vehicle().fps
        set(value) = edit { it.copy(fps = value.coerceIn(15, 60)) }

    /** 上次仪表下发过的画布宽（cmd16），0 表示还没学到。 */
    val canvasWidth: Int get() = vehicle().canvasW

    /** 上次仪表下发过的画布高。 */
    val canvasHeight: Int get() = vehicle().canvasH

    /**
     * 记住仪表真正要的画布。下次启动时第一个编码请求就按它走，
     * 省掉一轮“按兜底尺寸编码 → 车机下发 cmd16 → 重新协商”的往返。
     */
    fun rememberCanvas(width: Int, height: Int) {
        if (width !in 160..4096 || height !in 120..4096) return
        val current = vehicle()
        if (current.canvasW == width && current.canvasH == height) return
        edit { it.copy(canvasW = width, canvasH = height) }
    }

    /**
     * 视频通路策略：
     *  auto      —— 源尺寸与车机画布接近时直通，差得多才转码（默认）
     *  direct    —— 永远直通（最省电，源尺寸不一致时画面可能缩放异常）
     *  transcode —— 永远转码（最稳，多一次编解码）
     */
    var videoMode: String
        get() = vehicle().videoMode
        set(value) = edit {
            it.copy(videoMode = value.takeIf { mode -> mode in setOf("auto", "direct", "transcode") } ?: "auto")
        }

    /** 底部安全区留黑像素。0 = 不留黑，交给仪表自适应（推荐）。 */
    var bottomInsetPx: Int
        get() = vehicle().bottomInset
        set(value) = edit { it.copy(bottomInset = value.coerceIn(0, 240)) }

    /**
     * 是否接管 CarLife 音频并在手机上播放。
     * 车机没有喇叭，声音只有回到手机（外放或已连的蓝牙）才有意义。
     */
    var audioEnabled: Boolean
        get() = vehicle().audioEnabled
        set(value) = edit { it.copy(audioEnabled = value) }

    /** true = 强制手机扬声器；false = 跟随系统（连着蓝牙就走蓝牙）。 */
    var audioForceSpeaker: Boolean
        get() = vehicle().audioForceSpeaker
        set(value) = edit { it.copy(audioForceSpeaker = value) }

    /** 连接仪表热点后，是否把整个进程绑定到该网络。 */
    var bindProcessToBike: Boolean
        get() = vehicle().bindToBike
        set(value) = edit { it.copy(bindToBike = value) }

    /**
     * 是否接管车把按键。
     *
     * 车把键走蓝牙 AVRCP，和投屏链路无关：开着就去维护蓝牙链路、
     * 常驻一个“正在播放”的媒体会话；关掉则完全不碰媒体与会话音量。
     */
    var keysEnabled: Boolean
        get() = vehicle().keysEnabled
        set(value) = edit { it.copy(keysEnabled = value) }

    /** 导航播报时压低音乐（靠导航音轨申请 MAY_DUCK 焦点实现）。 */
    var duckMusic: Boolean
        get() = vehicle().duckMusic
        set(value) = edit { it.copy(duckMusic = value) }

    // ---------------- 全局（不跟车走） ----------------

    /** 明暗主题：跟随系统 / 浅色 / 深色。 */
    var themeMode: String
        get() = applicationContext?.let { ThemeFx.mode(it) } ?: ThemeFx.AUTO
        set(value) {
            applicationContext?.let { ThemeFx.setMode(it, value) }
        }
}
