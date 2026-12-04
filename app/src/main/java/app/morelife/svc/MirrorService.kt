package app.morelife.svc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.morelife.Bridge
import app.morelife.MainActivity
import app.morelife.R
import app.morelife.carlife.CarLifeClient
import app.morelife.core.Config
import app.morelife.core.LinkState
import app.morelife.core.MLog
import app.morelife.core.Row
import app.morelife.core.Stage
import app.morelife.core.Timing
import app.morelife.core.sleepQuietly
import app.morelife.core.worker
import app.morelife.dash.DashIdentity
import app.morelife.dash.DashSession
import app.morelife.keys.BikeA2dpKeeper
import app.morelife.keys.BikeBluetooth
import app.morelife.keys.HandlebarController
import app.morelife.keys.HandlebarKeys
import app.morelife.net.WifiBikeLink
import app.morelife.video.VideoEngine

/**
 * 投屏前台服务：持有 WakeLock / WifiLock，保证息屏、切后台、锁屏后链路不断。
 */
class MirrorService : Service() {

    companion object {
        const val ACTION_START = "app.morelife.action.START"
        const val ACTION_STOP = "app.morelife.action.STOP"

        private const val CHANNEL_ID = "morelife_cast"
        private const val NOTIFICATION_ID = 0x4D4C

        @Volatile
        var instance: MirrorService? = null
            private set
    }

    private var wifiLink: WifiBikeLink? = null
    private var engine: VideoEngine? = null
    private var dash: DashSession? = null
    private var carLife: CarLifeClient? = null
    private var keys: HandlebarController? = null
    private var bikeBt: BikeA2dpKeeper? = null

    @Volatile
    private var active = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var keepAliveThread: Thread? = null
    private var targetThread: Thread? = null
    private var headlineThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Config.init(this)
        DashIdentity.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                startForegroundSafely()
                startCasting()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopCasting()
        instance = null
        super.onDestroy()
    }

    // ---------------- 生命周期 ----------------

    private fun startCasting() {
        if (engine != null) {
            MLog.i("[SVC] 已在运行，忽略重复启动")
            return
        }
        MLog.i("[SVC] 启动投屏")
        Timing.mark()
        active = true
        LinkState.setRunning(true)
        acquireLocks()

        val wifi = WifiBikeLink(this) { MLog.i(it) }
        wifiLink = wifi
        /*
         * 注意这里**故意不先连 Wi-Fi**（对齐 MotoLife 6.12.24 的“预热并行”）：
         * 解码器、仪表端口、CarLife 回环握手都不依赖网络，先起来；
         * 连热点放最后，因为 connect() 在主线程上可能做 release/adoptExisting/startScan，
         * 几百毫秒就够把下面三步挡住。Wi-Fi 真连上后 DashSession 的 supervisor
         * 会在 1 秒内就地 bind（见“Wi-Fi 就绪，立即接管”那行日志）。
         */

        val video = VideoEngine { MLog.i(it) }
        engine = video
        video.applyInset(Config.bottomInsetPx)
        // 顺带留一张最新缩略图：页面切换时用它垫一下，避免过渡瞬间黑屏
        video.onSnapshot = { bitmap ->
            Bridge.lastFrame = bitmap
            Bridge.snapshotSink?.invoke(bitmap)
        }
        video.onSourceSize = { width, height ->
            LinkState.setStream("源 ${width}×$height · ${video.modeLabel()}", Stage.OK)
            // 画面真的出来了，再让仪表重新读一次我们的 AVRCP 播放器
            keys?.onMirrorReady()
        }
        video.onModeChanged = { _ ->
            val width = video.sourceWidth
            val height = video.sourceHeight
            LinkState.setStream(
                if (width > 0) "源 ${width}×$height · ${video.modeLabel()}" else video.modeLabel(),
                Stage.OK,
            )
        }
        video.start()

        val session = DashSession(this, video, wifi) { MLog.i(it) }
        dash = session
        session.start()

        val client = CarLifeClient(
            this,
            video,
            { MLog.i(it) },
            sizeProvider = {
                val d = dash
                when {
                    d != null && d.targetKnown -> intArrayOf(d.targetWidth, d.targetHeight, Config.targetFps)
                    // 上次仪表在 cmd16 里要过的画布：第一个编码请求就按它走，
                    // 省掉“先按兜底尺寸编 → 车机下发 cmd16 → 再重协商”的往返
                    Config.canvasWidth > 0 && Config.canvasHeight > 0 ->
                        intArrayOf(Config.canvasWidth, Config.canvasHeight, Config.targetFps)

                    else -> intArrayOf(Config.fallbackWidth, Config.fallbackHeight, Config.targetFps)
                }
            },
        )
        carLife = client
        video.onNeedSenderKeyframe = { client.requestKeyframe() }
        client.start()

        // 三步都不依赖网络，最后再连热点：scan 再慢也挡不住解码器和回环握手
        wifi.connect(Config.bikeSsid, Config.bikePassword)

        if (Config.keysEnabled) {
            MLog.i("[BTN] 车把按键接管=开（车辆 ${Config.vehicleLabel}）")
            startHandlebarKeys(client)
        } else {
            MLog.i("[BTN] 车把按键接管=关（默认关闭：接管会抢媒体焦点、钉住音量，见设置说明）")
            LinkState.setKeys("未启用 · 可在设置里打开", Stage.OFF)
        }

        Bridge.engine = video
        Bridge.carLife = client
        Bridge.running = true
        LinkState.setHeadline("正在开始", Stage.WAIT)
        updateNotification("投屏运行中")

        startTargetWatcher()
        startHeadlineWatcher()
    }

    /**
     * 车把按键：蓝牙 A2DP 保活 + 媒体会话捕获。
     *
     * 顺序不能反——先让 A2DP 链路有着落，媒体会话的静音轨才有“车机这一路”可指；
     * 但 A2DP 是异步连的，所以控制器自己会在每次心跳时重试指向。
     */
    private fun startHandlebarKeys(client: CarLifeClient) {
        val keeper = BikeA2dpKeeper(this) { MLog.i(it) }
        bikeBt = keeper
        keeper.start()

        val controller = HandlebarController(this, { MLog.i(it) }) { action ->
            val code = HandlebarKeys.hardKeyOf(action)
            if (code != null && !client.sendHardKey(code)) {
                // 发送端还没连上时按车把是正常操作，不必当错误刷屏
                MLog.i("[BTN] 硬键未送达（发送端未就绪）：${action.label}")
            }
        }
        keys = controller
        controller.start()
        LinkState.setKeys(
            if (BikeBluetooth.bikeLinked(this)) "接管中 · 车机蓝牙已连" else "接管中 · 等车机蓝牙",
            if (BikeBluetooth.bikeLinked(this)) Stage.OK else Stage.WAIT,
        )
    }

    private fun stopHandlebarKeys() {
        if (keys != null) LinkState.setKeys("未接管", Stage.OFF)
        runCatching { keys?.stop() }
        runCatching { bikeBt?.stop() }
        keys = null
        bikeBt = null
    }

    /** 车机下发画布后，让发送端按新尺寸重新编码——尺寸对齐了才能走直通。 */
    private fun startTargetWatcher() {
        stopTargetWatcher()
        targetThread = worker("morelife-target") {
            var lastWidth = 0
            var lastHeight = 0
            while (active) {
                if (!sleepQuietly(1_000)) break
                val session = dash ?: continue
                if (!session.targetKnown) continue
                if (session.targetWidth == lastWidth && session.targetHeight == lastHeight) continue
                lastWidth = session.targetWidth
                lastHeight = session.targetHeight
                carLife?.renegotiate(lastWidth, lastHeight, Config.targetFps)
            }
        }
    }

    /**
     * 标题栏状态跟着真实链路走：只有画面真的进来了才敢说“投屏中”。
     * 之前一到启动就写“正在投屏”，用户看到标题正常、仪表却是黑的，误导性很强。
     */
    private fun startHeadlineWatcher() {
        stopHeadlineWatcher()
        headlineThread = worker("morelife-headline") {
            var last = ""
            while (active) {
                val snapshot = LinkState.read()
                val text: String
                val stage: Stage
                when {
                    snapshot.stream.stage == Stage.OK -> {
                        text = "投屏中"
                        stage = Stage.OK
                    }

                    snapshot.sender.stage == Stage.OK -> {
                        text = "已连发送端，等待画面"
                        stage = Stage.WAIT
                    }

                    snapshot.dash.stage == Stage.OK -> {
                        text = "仪表已连接，等待画面"
                        stage = Stage.WAIT
                    }

                    snapshot.wifi.stage == Stage.OK -> {
                        text = "正在连接仪表"
                        stage = Stage.WAIT
                    }

                    snapshot.wifi.stage == Stage.ERROR -> {
                        text = "连接异常"
                        stage = Stage.ERROR
                    }

                    else -> {
                        text = "正在开始"
                        stage = Stage.WAIT
                    }
                }
                val key = "$text|$stage"
                if (key != last) {
                    last = key
                    LinkState.setHeadline(text, stage)
                    // 锁屏时看不到 App，通知栏就是唯一的“现在到哪一步了”
                    updateNotification(text)
                }
                if (!sleepQuietly(800)) break
            }
        }
    }

    private fun stopHeadlineWatcher() {
        headlineThread?.interrupt()
        headlineThread = null
    }

    private fun stopTargetWatcher() {
        targetThread?.interrupt()
        targetThread = null
    }

    private fun stopCasting() {
        if (engine == null && carLife == null) {
            stopHandlebarKeys()
            releaseLocks()
            LinkState.reset()
            return
        }
        MLog.i("[SVC] 停止投屏")
        active = false
        Bridge.running = false
        stopTargetWatcher()
        stopHeadlineWatcher()
        stopHandlebarKeys()
        runCatching { carLife?.stop() }
        runCatching { dash?.stop() }
        runCatching { engine?.stop() }
        runCatching { wifiLink?.release() }
        carLife = null
        dash = null
        engine = null
        wifiLink = null
        Bridge.engine = null
        Bridge.carLife = null
        releaseLocks()
        LinkState.reset()
        LinkState.setHeadline("已停止", Stage.OFF)
        stopForegroundCompat()
    }

    // ---------------- 锁 ----------------

    private fun acquireLocks() {
        if (wakeLock == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "morelife:cast").apply {
                setReferenceCounted(false)
                acquire(10 * 60 * 1000L)
            }
        }
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "morelife:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (keepAliveThread == null) {
            keepAliveThread = worker("morelife-locks") {
                while (active) {
                    if (!sleepQuietly(8 * 60 * 1000L)) break
                    runCatching { wakeLock?.acquire(10 * 60 * 1000L) }
                }
            }
        }
    }

    private fun releaseLocks() {
        keepAliveThread?.interrupt()
        keepAliveThread = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "保持投屏链路在后台运行"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun startForegroundSafely() {
        val notification = buildNotification("正在启动投屏")
        // connectedDevice 保链路，mediaPlayback 保声音：Android 14+ 没有后者，
        // 后台播媒体会被系统静音（日志里只会看到“已送出 xxKB”但一点声都没有）。
        val candidates = intArrayOf(
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        for (type in candidates) {
            try {
                startForeground(NOTIFICATION_ID, notification, type)
                MLog.i("[SVC] 前台服务类型 $type")
                return
            } catch (error: Exception) {
                MLog.e("[SVC] startForeground 失败（type=$type）", error)
            }
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("MoreLife 投屏")
            .setContentText(text)
            // 小图标按系统规则只取 alpha 当剪影，必须用白色剪影图，不能拿整张方图
            .setSmallIcon(R.drawable.ic_notify)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }
}
