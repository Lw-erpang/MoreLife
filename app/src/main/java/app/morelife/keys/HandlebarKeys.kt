package app.morelife.keys

import android.content.Context
import app.morelife.Bridge
import app.morelife.carlife.CarLifeWire

/**
 * 车把按键的语义层。
 *
 * 物理上只有三个键（上 / 下 / SET），靠短按、长按凑出更多动作：
 *   上 · 短按 → 方向上      上 · 长按 → 连续上
 *   下 · 短按 → 方向下      下 · 长按 → 连续下
 *   SET · 短按 → 确认       SET · 长按 → 返回
 *
 * 手势先落成 [HbGesture]（物理键 + 长/短），再翻译成 [HbAction]（语义动作），
 * 最后在发送端那边变成 CarLife 硬键。这样以后要换映射只改一层。
 */
internal enum class HbGesture(val id: String) {
    NAV_UP("navUp"),
    NAV_DOWN("navDown"),
    NAV_UP_LONG("navUpLong"),
    NAV_DOWN_LONG("navDownLong"),
    SELECT("select"),
    SELECT_LONG("selectLong"),
}

/** 语义动作。与具体硬键值解耦，方便以后换发送端或改键值。 */
enum class HbAction(val id: String, val label: String) {
    NONE("none", "无"),
    UP("up", "上"),
    DOWN("down", "下"),
    SELECT("select", "SET"),
    BACK("back", "返回"),
    HOME("home", "主页"),
    LEFT("left", "左"),
    RIGHT("right", "右"),
    PLAY("play", "播放"),
    PAUSE("pause", "暂停"),
    PREV("prev", "上一曲"),
    NEXT("next", "下一曲"),
    ;

    companion object {
        fun byId(id: String?): HbAction? = entries.firstOrNull { it.id == id }
    }
}

object HandlebarKeys {
    /** 长按判定：按住这么久算长按（上/下随后每 140ms 连发一次）。 */
    const val DEFAULT_LONG_PRESS_MS = 600L

    /** 长按之后连续移动的间隔。太快会在列表里飞过头，太慢像卡住。 */
    const val REPEAT_MS = 140L

    private const val PREF = "morelife_keys"
    private const val KEY_LONG_MS = "long_ms"
    private const val KEY_HOLDS = "holds"

    /** 正在捕获（服务已启动控制器）。音频模块据此避开无喇叭的车机蓝牙。 */
    @Volatile
    var capturing: Boolean = false

    /** 本次投屏收到过多少个传输键 / 音量事件。只给诊断报告用，回答“到底有没有收到键”。 */
    @Volatile
    var keysSeen: Int = 0

    @Volatile
    var volumeSeen: Int = 0

    @Volatile
    var lastKeyAt: Long = 0L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun longPressMs(context: Context): Long =
        prefs(context).getLong(KEY_LONG_MS, DEFAULT_LONG_PRESS_MS).coerceIn(300L, 1_500L)

    fun setLongPressMs(context: Context, value: Long) {
        prefs(context).edit().putLong(KEY_LONG_MS, value.coerceIn(300L, 1_500L)).apply()
    }

    /** 关掉后上/下只走短按，长按不再连发（SET 长按＝返回不受影响）。 */
    fun holdsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HOLDS, true)

    fun setHoldsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HOLDS, enabled).apply()
    }

    /** 语义动作 → CarLife 硬键值。没有对应硬键的动作返回 null。 */
    fun hardKeyOf(action: HbAction): Int? = when (action) {
        HbAction.UP -> CarLifeWire.HardKey.MOVE_UP
        HbAction.DOWN -> CarLifeWire.HardKey.MOVE_DOWN
        HbAction.LEFT -> CarLifeWire.HardKey.MOVE_LEFT
        HbAction.RIGHT -> CarLifeWire.HardKey.MOVE_RIGHT
        HbAction.SELECT -> CarLifeWire.HardKey.OK
        HbAction.BACK -> CarLifeWire.HardKey.BACK
        HbAction.HOME -> CarLifeWire.HardKey.HOME
        HbAction.PLAY -> CarLifeWire.HardKey.MEDIA_START
        HbAction.PAUSE -> CarLifeWire.HardKey.MEDIA_STOP
        HbAction.PREV -> CarLifeWire.HardKey.SEEK_SUB
        HbAction.NEXT -> CarLifeWire.HardKey.SEEK_ADD
        HbAction.NONE -> null
    }

    /**
     * 直接把一个动作发给发送端。全屏页的「返回」浮钮也走这里，
     * 保证「点屏幕」和「按车把」在协议层是完全一样的。
     */
    fun send(action: HbAction): Boolean {
        val code = hardKeyOf(action) ?: return false
        return Bridge.carLife?.sendHardKey(code) == true
    }
}
