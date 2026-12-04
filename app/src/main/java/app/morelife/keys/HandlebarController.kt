package app.morelife.keys

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import app.morelife.MainActivity
import app.morelife.R
import app.morelife.core.LinkState
import app.morelife.core.MLog
import app.morelife.core.Stage
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * 车把按键捕获。
 *
 * 原理：仪表的手把键不是通过 Wi-Fi/PXC 过来的，而是**蓝牙 AVRCP**——仪表以为手机
 * 在放音乐，所以按下手把键时发的是标准的“上一首/下一首/播放暂停”传输指令。
 * 想收到它们，只有一个办法：把自己伪装成一个正在播放的媒体播放器。
 *
 *  1. 注册一个 [MediaSession]，状态设成 PLAYING，挂一条静音循环音轨；
 *  2. 仪表看到有活跃播放器，就会把手把键的 AVRCP 指令发给系统，系统再转给我们；
 *  3. [MediaSession.Callback.onMediaButtonEvent] 拿到 KeyEvent，按短按/长按拆成语义动作；
 *  4. 非触屏仪表发的是 AVRCP **绝对音量**写入而不是按键，所以还要盯住 STREAM_MUSIC：
 *     把音量钉在中位，每次变化的方向就是“上/下”，然后立刻钉回去。
 *
 * 几个刻意保留的防护：
 *  - 静音音轨声明 ALLOW_CAPTURE_BY_NONE，免得被 CarWith 的 REMOTE_SUBMIX 旁路
 *    采进去，往发送端音频里混一段静音；
 *  - 音量只在车机 A2DP 真的连着时才钉，否则用户会发现“我没按，音量自己变了”；
 *  - 停止时把用户原来的音量还回去。
 */
class HandlebarController(
    private val context: Context,
    private val log: (String) -> Unit = { MLog.i(it) },
    private val onAction: (HbAction) -> Unit,
) {
    private companion object {
        const val KEEP_ALIVE_MS = 4_000L
        const val MEDIA_CHANNEL = "morelife_handlebar"
        const val MEDIA_NOTIFICATION_ID = 0x4B59
        const val SETTLE_MS = 1_500L

        /**
         * 一次物理 SET 按下会来 2~3 个事件：85(PLAY_PAUSE)、127(PAUSE)，外加 onPause() 回调。
         * 全都当确认，仪表上的列表会一次跳好几格。这个窗口用来合并它们。
         */
        const val SELECT_DEDUPE_MS = 350L

        /** SET 长按（返回）之后紧跟的点击必须吞掉，否则“返回”会变成“返回 + 确认”。 */
        const val SELECT_AFTER_LONG_MS = 800L

        /** 媒体焦点被别的播放器抢走时，最多抢回来几次（之后就让位，别和用户放歌死磕）。 */
        const val MAX_FOCUS_RETAKES = 4
    }

    private val handler = Handler(Looper.getMainLooper())
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)

    private var session: MediaSession? = null
    private var volumeObserver: ContentObserver? = null
    private var started = false

    private val held = HashMap<String, HeldState>()
    private var pinnedVolume: Int? = null
    private var userVolume = -1
    private var focusRequest: AudioFocusRequest? = null
    private var silence: AudioTrack? = null
    private var silenceDeviceId = -1
    private var reasserted = false
    private var lastSelectTapAt = 0L
    private var lastSelectLongAt = 0L
    private var lastEmitAction: HbAction? = null
    private var lastEmitAt = 0L

    @Volatile
    private var keyEventCount = 0

    @Volatile
    private var volumeEventCount = 0

    /** 只要收到过一次真正的 AVRCP 传输键，就说明这台仪表的车把键不是走绝对音量。 */
    @Volatile
    private var sawTransportKey = false

    private var keepAliveTicks = 0
    /** 连续失败次数：抢回来就清零，用来决定什么时候别再和别的播放器死磕。 */
    private var focusRetakes = 0

    /** 本次接管累计抢回次数，只给心跳/诊断看。 */
    private var focusRetakeTotal = 0
    private var volumeProbeLogged = 0

    private data class HeldState(
        var downAt: Long,
        var longFired: Boolean,
        var repeat: Runnable? = null,
    )

    private val mediaAttrs: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            // 静音轨不该被发送端的录音旁路采到，否则会把静音混进 CarLife 音频
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()
    }

    private val playbackState: PlaybackState by lazy {
        PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_FAST_FORWARD or
                    PlaybackState.ACTION_REWIND,
            )
            .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
            .build()
    }

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val key = IntentCompat.getParcelableExtra(
                mediaButtonIntent,
                Intent.EXTRA_KEY_EVENT,
                KeyEvent::class.java,
            ) ?: return false
            keyEventCount++
            HandlebarKeys.keysSeen = keyEventCount
            HandlebarKeys.lastKeyAt = SystemClock.elapsedRealtime()
            val channel = channelOf(key.keyCode)
            if (channel != null) sawTransportKey = true
            // 没映射过的键全量打出来，方便新车型/新固件换键值时对着日志改
            if (channel == null) {
                log(
                    "[BTN] AVRCP 未识别按键 code=${key.keyCode}(${keyName(key.keyCode)}) " +
                        "action=${key.action} repeat=${key.repeatCount} device=${key.deviceId}",
                )
            } else if (key.repeatCount <= 1) {
                log(
                    "[BTN] AVRCP 按键 code=${key.keyCode}(${keyName(key.keyCode)}) " +
                        "action=${actionName(key.action)} repeat=${key.repeatCount} channel=$channel",
                )
            }
            when (key.action) {
                KeyEvent.ACTION_DOWN -> onKeyDown(key.keyCode, key.repeatCount)
                KeyEvent.ACTION_UP -> onKeyUp(key.keyCode)
            }
            return true
        }

        override fun onSkipToPrevious() {
            log("[BTN] AVRCP transport 上一首")
            emit(HbGesture.NAV_UP)
        }

        override fun onSkipToNext() {
            log("[BTN] AVRCP transport 下一首")
            emit(HbGesture.NAV_DOWN)
        }

        override fun onPlay() {
            log("[BTN] AVRCP transport 播放")
            enterPress()
        }

        override fun onPause() {
            log("[BTN] AVRCP transport 暂停")
            enterPress()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val name = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_DUCK"
            else -> "OTHER($change)"
        }
        log("[BTN] 音频焦点变化 $name")
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            /*
             * 焦点被永久抢走，通常就是“手机开始放音乐/导航说话了”。系统会立刻把 AVRCP
             * 媒体键交给那个真正在放歌的播放器（实测是 QQ 音乐），车把键于是全变成
             * 暂停 / 上一首 / 下一首。这里等一秒再抢回来：那一刻对方已被系统暂停，
             * 我们重新成为唯一“正在播放”的会话，仪表就把键发给我们了。
             *
             * 瞬时丢失（导航播报、来电）**不抢也不算次数**：那种情况下媒体键归属不变，
             * 心跳每 4 秒本来就会重新 setPlaybackState，用不着为一次语音播报打乱节奏。
             */
            scheduleFocusRetake()
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusRetakes = 0
        }
    }

    /** 抢回媒体焦点。连续失败时按 1s / 2s / 4s / 8s 退避，最多 4 次，避免和用户放歌死磕。 */
    private fun scheduleFocusRetake() {
        if (!started) return
        if (focusRetakes >= MAX_FOCUS_RETAKES) {
            log("[BTN] 媒体焦点已连续丢失 ${focusRetakes} 次，暂停抢占（车把键可能被其它播放器接管）")
            return
        }
        val delay = 1_000L shl focusRetakes.coerceAtMost(3)
        handler.postDelayed({
            if (!started) return@postDelayed
            focusRetakes++
            focusRetakeTotal++
            log("[BTN] 重新抢占媒体焦点（连续第 $focusRetakes 次，累计 $focusRetakeTotal 次）")
            session?.isActive = true
            session?.setPlaybackState(playbackState)
            takeMediaFocus()
        }, delay)
    }

    private val keepAlive = object : Runnable {
        override fun run() {
            if (!started) return
            // 每次心跳都重新激活：有的 ROM 会在息屏/切后台时把 session 静默掉，
            // 表现就是“刚开始能按，过一会儿怎么按都没反应”。
            session?.let {
                it.isActive = true
                it.setPlaybackState(playbackState)
            }
            routeSilenceToBike()
            if (pinnedVolume == null) pinVolume()
            keepAliveTicks++
            // 8 秒一条：既要能看出“会话还在不在系统里”，又不至于把环形日志刷满
            if (keepAliveTicks % 2 == 0) {
                val link = BikeBluetooth.linkState(context)
                LinkState.setKeys(
                    "接管中 · 键 $keyEventCount / 音量 $volumeEventCount · $link",
                    if (link.contains("已连")) Stage.OK else Stage.WAIT,
                )
                log(
                    "[BTN] 心跳 #$keepAliveTicks 会话=${if (session?.isActive == true) "活" else "停"} " +
                        "按键=$keyEventCount 音量事件=$volumeEventCount 钉住=${pinnedVolume ?: "未钉"} " +
                        "焦点重抢=$focusRetakeTotal 车机蓝牙=$link" +
                        when {
                            keyEventCount + volumeEventCount > 0 -> ""
                            // 链路在、但一个键都没收到，和“蓝牙没连”是两回事，不能混成一句话
                            link.contains("已连") -> "（链路正常，还没收到按键；按一下车把试试）"
                            else -> "（先把手机与仪表的蓝牙连上，再按车把）"
                        },
                )
            }
            handler.postDelayed(this, KEEP_ALIVE_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        keyEventCount = 0
        volumeEventCount = 0
        sawTransportKey = false
        keepAliveTicks = 0
        lastSelectTapAt = 0L
        lastSelectLongAt = 0L
        reasserted = false
        focusRetakes = 0
        focusRetakeTotal = 0
        volumeProbeLogged = 0
        HandlebarKeys.capturing = true
        log("[BTN] ===== 车把按键捕获启动 =====")
        log(
            "[BTN] 长按阈值 ${HandlebarKeys.longPressMs(context)}ms · 连发间隔 ${HandlebarKeys.REPEAT_MS}ms · " +
                "上/下长按连发=${HandlebarKeys.holdsEnabled(context)}",
        )
        log(
            "[BTN] 按键走蓝牙 AVRCP，不是投屏链路：手机必须先和仪表蓝牙配对（媒体音频）",
        )
        // MediaSession 必须在有 Looper 的线程建。解码线程上建会直接抛
        // "Looper.mQueue on a null object reference"，而且异常被吞掉后看着像“没启动”。
        handler.post { initOnMainThread() }
    }

    private fun initOnMainThread() {
        if (!started) return
        try {
            val s = MediaSession(context, "MoreLife 车把按键")
            s.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            s.setCallback(callback)
            s.setPlaybackToLocal(mediaAttrs)
            s.setSessionActivity(openAppIntent())
            s.isActive = true
            s.setPlaybackState(playbackState)
            session = s
            log("[BTN] MediaSession 已建立（主线程）")
            takeMediaFocus()
            pinVolume()
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) = onVolumeChanged()
            }
            volumeObserver = observer
            context.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                observer,
            )
            handler.postDelayed(keepAlive, KEEP_ALIVE_MS)
            log("[BTN] 音量监听已挂上，捕获就绪")
        } catch (error: Throwable) {
            log("[BTN] 初始化失败 ${error.javaClass.simpleName}: ${error.message}")
            log(
                "[BTN] 调用栈 " + error.stackTrace.take(4).joinToString(" | ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                },
            )
        }
    }

    /** 投屏真的出画面后再握一次手：有的仪表是在 PXC 链路 up 之后才去读 AVRCP 播放器。 */
    fun onMirrorReady() {
        if (!started || reasserted) return
        reasserted = true
        handler.postDelayed({
            if (!started) return@postDelayed
            log("[BTN] 画面已出，重新激活媒体会话让仪表重读播放器")
            /*
             * 只翻转会话的 active 位，不释放焦点、不拆静音轨。
             * 早先这里走的是 releaseMediaFocus()：那会把音量还原、撤掉常驻通知，
             * 500ms 后再重新申请焦点钉回去——日志里能看到“音量已还原为 30”紧跟
             * “钉在 75/150”，用户耳朵里就是画面刚出来时音量跳一下。
             */
            session?.isActive = false
            handler.postDelayed({
                if (!started) return@postDelayed
                session?.isActive = true
                session?.setPlaybackState(playbackState)
                takeMediaFocus()
                pinVolume()
                log("[BTN] 媒体会话已重新激活")
            }, 500L)
        }, SETTLE_MS)
    }

    fun stop() {
        if (!started) return
        started = false
        reasserted = false
        HandlebarKeys.capturing = false
        handler.removeCallbacksAndMessages(null)
        held.values.forEach { state -> state.repeat?.let(handler::removeCallbacks) }
        held.clear()
        volumeObserver?.let { context.contentResolver.unregisterContentObserver(it) }
        volumeObserver = null
        releaseMediaFocus()
        session?.isActive = false
        session?.release()
        session = null
        pinnedVolume = null
        lastSelectTapAt = 0L
        lastSelectLongAt = 0L
        log(
            "[BTN] ===== 车把按键捕获停止：共收到 $keyEventCount 个按键、$volumeEventCount 次音量事件 =====",
        )
    }

    // ---------------- 按键 ----------------

    private fun onKeyDown(keyCode: Int, repeatCount: Int) {
        val channel = channelOf(keyCode) ?: return
        val state = held.getOrPut(channel) { HeldState(0L, false) }
        if (repeatCount == 0) {
            state.downAt = SystemClock.elapsedRealtime()
            state.longFired = false
            scheduleLongPress(channel, state)
        } else if (!state.longFired && HandlebarKeys.holdsEnabled(context)) {
            // 有些车把用按键自动重复表达“长按”，没有单独的 up 时机
            state.repeat?.let(handler::removeCallbacks)
            state.repeat = null
            state.longFired = true
            state.downAt = 0L
            log("[BTN] 长按（按键重复）channel=$channel repeat=$repeatCount")
            if (channel == "sel") emitSelectLong() else emit(longGestureOf(channel))
        }
    }

    private fun scheduleLongPress(channel: String, state: HeldState) {
        state.repeat?.let(handler::removeCallbacks)
        state.repeat = null
        // SET 长按＝返回，只发一次，不需要连发
        if (channel == "sel") return
        if (!HandlebarKeys.holdsEnabled(context)) return
        val runnable = object : Runnable {
            override fun run() {
                val current = held[channel] ?: return
                if (current.downAt == 0L || !started) return
                if (!current.longFired) current.longFired = true
                emit(longGestureOf(channel))
                handler.postDelayed(this, HandlebarKeys.REPEAT_MS)
            }
        }
        state.repeat = runnable
        handler.postDelayed(runnable, HandlebarKeys.longPressMs(context))
    }

    private fun onKeyUp(keyCode: Int) {
        val channel = channelOf(keyCode) ?: return
        val state = held[channel] ?: return
        state.repeat?.let(handler::removeCallbacks)
        state.repeat = null
        if (state.longFired) {
            // 长按已经发过动作了，抬手不再补一次点击
            state.longFired = false
            state.downAt = 0L
            return
        }
        // downAt 为 0 说明这次按下已经被长按路径消费掉了，别再补一次动作
        if (state.downAt == 0L) return
        val heldMs = SystemClock.elapsedRealtime() - state.downAt
        state.downAt = 0L
        val longMs = HandlebarKeys.longPressMs(context)
        if (channel != "sel" && heldMs >= longMs && HandlebarKeys.holdsEnabled(context)) {
            emit(longGestureOf(channel))
        } else if (channel == "sel" && heldMs >= longMs) {
            emitSelectLong()
        } else if (channel == "sel") {
            emitSelectTap()
        } else {
            emit(tapGestureOf(channel))
        }
    }

    /** 播放/暂停回调也可能来自仪表“SET”键，和 KeyEvent 共用同一个去重窗口。 */
    private fun enterPress() {
        emitSelectTap()
    }

    /**
     * SET 短按。85 / 127 / onPause 三条路径都会走到这里，靠时间窗合并成一次确认。
     */
    private fun emitSelectTap() {
        val now = SystemClock.elapsedRealtime()
        if (lastSelectLongAt > 0 && now - lastSelectLongAt < SELECT_AFTER_LONG_MS) {
            log("[BTN] SET 长按(返回)之后的重复点击，丢弃")
            return
        }
        if (lastSelectTapAt > 0 && now - lastSelectTapAt < SELECT_DEDUPE_MS) {
            log("[BTN] SET 重复事件（间隔 ${now - lastSelectTapAt}ms），丢弃")
            return
        }
        lastSelectTapAt = now
        emit(HbGesture.SELECT)
    }

    /** SET 长按（返回）。同样合并，避免长按过程中被连发多次。 */
    private fun emitSelectLong() {
        val now = SystemClock.elapsedRealtime()
        if (lastSelectLongAt > 0 && now - lastSelectLongAt < SELECT_DEDUPE_MS) return
        lastSelectLongAt = now
        emit(HbGesture.SELECT_LONG)
    }

    private fun emit(gesture: HbGesture) {
        val action = actionOf(gesture)
        val now = SystemClock.elapsedRealtime()
        // 长按连发每 140ms 一次，全记下来会把环形日志刷满，同样的动作就只记首尾
        if (action != lastEmitAction || now - lastEmitAt > 600L) {
            log("[BTN] 动作 ${gestureLabel(gesture)} → ${action.label}")
            lastEmitAction = action
            lastEmitAt = now
        }
        onAction(action)
    }

    /** 短按：上 → 方向上，下 → 方向下，SET → 确认。 */
    private fun tapGestureOf(channel: String): HbGesture = when (channel) {
        "up" -> HbGesture.NAV_UP
        "down" -> HbGesture.NAV_DOWN
        else -> HbGesture.SELECT
    }

    private fun longGestureOf(channel: String): HbGesture = when (channel) {
        "up" -> HbGesture.NAV_UP_LONG
        "down" -> HbGesture.NAV_DOWN_LONG
        else -> HbGesture.SELECT_LONG
    }

    private fun actionOf(gesture: HbGesture): HbAction = when (gesture) {
        HbGesture.NAV_UP, HbGesture.NAV_UP_LONG -> HbAction.UP
        HbGesture.NAV_DOWN, HbGesture.NAV_DOWN_LONG -> HbAction.DOWN
        HbGesture.SELECT -> HbAction.SELECT
        HbGesture.SELECT_LONG -> HbAction.BACK
    }

    private fun gestureLabel(gesture: HbGesture): String = when (gesture) {
        HbGesture.NAV_UP -> "上·短按"
        HbGesture.NAV_UP_LONG -> "上·长按"
        HbGesture.NAV_DOWN -> "下·短按"
        HbGesture.NAV_DOWN_LONG -> "下·长按"
        HbGesture.SELECT -> "SET·短按"
        HbGesture.SELECT_LONG -> "SET·长按"
    }

    private fun channelOf(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_VOLUME_UP,
        -> "up"

        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        -> "down"

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_HEADSETHOOK,
        -> "sel"

        else -> null
    }

    private fun keyName(code: Int): String = when (code) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MEDIA_PREVIOUS"
        KeyEvent.KEYCODE_MEDIA_REWIND -> "MEDIA_REWIND"
        KeyEvent.KEYCODE_MEDIA_NEXT -> "MEDIA_NEXT"
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "MEDIA_FAST_FORWARD"
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "MEDIA_PLAY_PAUSE"
        KeyEvent.KEYCODE_MEDIA_PLAY -> "MEDIA_PLAY"
        KeyEvent.KEYCODE_MEDIA_PAUSE -> "MEDIA_PAUSE"
        KeyEvent.KEYCODE_MEDIA_STOP -> "MEDIA_STOP"
        KeyEvent.KEYCODE_HEADSETHOOK -> "HEADSETHOOK"
        KeyEvent.KEYCODE_VOLUME_UP -> "VOLUME_UP"
        KeyEvent.KEYCODE_VOLUME_DOWN -> "VOLUME_DOWN"
        else -> "KEY_$code"
    }

    private fun actionName(action: Int): String = when (action) {
        KeyEvent.ACTION_DOWN -> "DOWN"
        KeyEvent.ACTION_UP -> "UP"
        else -> "OTHER($action)"
    }

    // ---------------- 绝对音量 ----------------

    /**
     * 非触屏仪表按下手把键时发的是“把音量调到 X”，不是按键事件。
     * 所以把音量钉在中位，任何变化都当作一次按键，方向看变化量正负，读完立刻钉回去。
     */
    private fun onVolumeChanged() {
        val now0 = safeVolume() ?: return
        val pinned = pinnedVolume
        if (pinned == null) {
            // 没钉住时也记几行：用来判断这台仪表到底发不发“绝对音量”（短按音量键）。
            if (volumeProbeLogged < 3) {
                volumeProbeLogged++
                log(
                    "[BTN] 媒体音量变化到 $now0（未钉住，车机蓝牙=" +
                        (if (BikeBluetooth.bikeLinked(context)) "已连" else "未连") +
                        "，这次只记录不拦截）",
                )
            }
            return
        }
        if (now0 == pinned) return
        val maxVolume = runCatching { audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 25 }
            .getOrDefault(25)
        val jump = now0 - pinned
        val magnitude = abs(jump)
        val up = jump > 0
        // 先钉回去再做别的：否则下一次按键会从一个漂移的基准算起，
        // 音量到 0 或最大时还会彻底收不到事件。
        repinVolume()
        // 同一个物理按键有可能同时送来“传输键 + 音量写入”（有的固件短按发音量、长按发下一曲）。
        // 只丢掉紧跟传输键 400ms 内那一次，避免一次按下被算成两步；更早的音量变化仍按按键处理。
        val sinceKey = SystemClock.elapsedRealtime() - HandlebarKeys.lastKeyAt
        if (sawTransportKey && HandlebarKeys.lastKeyAt > 0 && sinceKey < 400L) {
            log("[BTN] 媒体音量变化 ${if (up) "+" else "-"}$magnitude，与刚收到的传输键同一次按下，丢弃")
            return
        }
        volumeEventCount++
        HandlebarKeys.volumeSeen = volumeEventCount
        if (magnitude > maxGestureSteps(maxVolume)) {
            log("[BTN] 音量跳变 ${if (up) "+" else "-"}$magnitude（钉住 $pinned → $now0），判为拖动，忽略")
            return
        }
        log("[BTN] AVRCP 绝对音量 ${if (up) "+" else "-"}$magnitude → ${if (up) "上" else "下"}")
        emit(if (up) HbGesture.NAV_UP else HbGesture.NAV_DOWN)
    }

    private fun safeVolume(): Int? =
        runCatching { audio?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()

    /**
     * 只在车机蓝牙真的连着（HFP 或 A2DP 任一条）时钉音量。
     *
     * 以前要求 A2DP，对 CFMOTO 这类“没有喇叭、只有 HFP/AVRCP”的仪表等于永远不钉，
     * 结果短按上/下发的绝对音量全被当成用户调音量吞掉。按键能用的是 AVRCP，
     * 而 AVRCP 挂在 HFP 上一样工作，所以判定条件改成 bikeLinked。
     */
    private fun pinVolume() {
        val am = audio ?: return
        if (pinnedVolume != null) return
        if (!BikeBluetooth.bikeLinked(context)) return
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(25)
        if (userVolume < 0) userVolume = safeVolume() ?: (max / 2)
        val target = (max / 2).coerceIn(1, (max - 1).coerceAtLeast(1))
        pinnedVolume = target
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        log("[BTN] 媒体音量钉在 $target/$max（原值 $userVolume，停止时还原）")
    }

    private fun repinVolume() {
        val am = audio ?: return
        val pin = pinnedVolume ?: return
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, pin, 0) }
    }

    private fun unpinVolume() {
        val am = audio ?: return
        val restore = userVolume
        pinnedVolume = null
        userVolume = -1
        if (restore >= 0) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restore, 0) }
            log("[BTN] 音量已还原为 $restore")
        }
    }

    private fun maxGestureSteps(maxVolume: Int): Int =
        max(4, ceil(maxVolume * 0.28).toInt())

    // ---------------- 媒体会话支撑 ----------------

    private fun takeMediaFocus() {
        if (!started) return
        try {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(mediaAttrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusRequest = request
            val granted = audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (granted) focusRetakes = 0
            log("[BTN] 音频焦点 granted=$granted")
        } catch (error: Exception) {
            log("[BTN] 申请音频焦点失败 ${error.javaClass.simpleName}: ${error.message}")
        }
        startSilence()
        routeSilenceToBike()
        publishMetadata()
        postMediaNotification()
        session?.isActive = true
        session?.setPlaybackState(playbackState)
    }

    /**
     * A2DP 可能比静音轨晚连上。把静音轨指到车机那一路，
     * 仪表的 AVRCP 播放器才会看到“正在播放”。CarLife 的真实声音是另一条
     * AudioTrack，仍按用户设置走扬声器/耳机，不受这里影响。
     */
    private fun routeSilenceToBike() {
        val track = silence ?: return
        val outputs = runCatching { audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrNull() ?: return
        val bike = outputs.firstOrNull {
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && BikeBluetooth.matches(it.productName?.toString())
        } ?: return
        if (silenceDeviceId == bike.id) return
        if (track.setPreferredDevice(bike)) {
            silenceDeviceId = bike.id
            log("[BTN] 静音轨已指向车机蓝牙 ${bike.productName}")
        }
    }

    private fun startSilence() {
        if (silence != null) return
        try {
            val rate = 8_000
            val frames = rate
            val zeros = ShortArray(frames)
            val track = AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(frames * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(zeros, 0, zeros.size)
            track.setLoopPoints(0, frames, -1)
            track.setVolume(0f)
            track.play()
            silence = track
            log("[BTN] 静音音轨已启动（让仪表认为手机在放音乐）")
        } catch (error: Exception) {
            log("[BTN] 静音音轨启动失败 ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun stopSilence() {
        try {
            silence?.pause()
            silence?.flush()
            silence?.release()
        } catch (_: Exception) {
        }
        silence = null
        silenceDeviceId = -1
    }

    private fun releaseMediaFocus() {
        cancelMediaNotification()
        stopSilence()
        try {
            focusRequest?.let { audio?.abandonAudioFocusRequest(it) }
        } catch (error: Exception) {
            log("[BTN] 归还音频焦点失败 ${error.javaClass.simpleName}")
        }
        focusRequest = null
        unpinVolume()
    }

    private fun publishMetadata() {
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "MoreLife · 车把按键")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "蓝牙 AVRCP")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "MoreLife")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 3_600_000L)
                .build(),
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun postMediaNotification() {
        val active = session ?: return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    MEDIA_CHANNEL,
                    "车把按键",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "车把按键接管期间常驻，可在这里点回 App"
                    setShowBadge(false)
                },
            )
            val notification = Notification.Builder(context, MEDIA_CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("MoreLife · 车把按键")
                .setContentText("已接管手把键（上 / 下 / SET）")
                .setStyle(Notification.MediaStyle().setMediaSession(active.sessionToken))
                .setContentIntent(openAppIntent())
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .build()
            manager.notify(MEDIA_NOTIFICATION_ID, notification)
        } catch (error: Exception) {
            log("[BTN] 常驻通知创建失败 ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun cancelMediaNotification() {
        runCatching {
            context.getSystemService(NotificationManager::class.java).cancel(MEDIA_NOTIFICATION_ID)
        }
    }
}
