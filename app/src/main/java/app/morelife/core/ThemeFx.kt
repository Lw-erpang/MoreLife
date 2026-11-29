package app.morelife.core

import android.content.Context
import android.content.res.Configuration

/**
 * 明暗主题。三种模式：跟随系统 / 强制浅色 / 强制深色。
 *
 * 工程里没有引入 AppCompat，所以不用 AppCompatDelegate，而是自己在
 * Activity.attachBaseContext 里覆写 uiMode——resources 会按 overridden 配置去挑
 * values-night，整套 @color 自动跟着换。切换模式时各页面 recreate() 即可。
 */
object ThemeFx {
    const val AUTO = "auto"
    const val LIGHT = "light"
    const val DARK = "dark"

    private const val FILE = "morelife"
    private const val KEY = "theme_mode"

    /** 没设置过就是深色：默认在车里看更省眼，也贴合车机仪表的一贯风格。 */
    private const val DEFAULT = DARK

    fun mode(context: Context): String {
        val raw = runCatching {
            prefs(context).getString(KEY, DEFAULT)
        }.getOrNull()
        // 注意：auto 是合法值，不能和「没存过」一起落到默认深色上，
        // 否则「跟随系统」会被判成深色，选了也没反应。
        return when (raw) {
            LIGHT, DARK, AUTO -> raw
            else -> DEFAULT
        }
    }

    fun setMode(context: Context, mode: String) {
        val stored = if (mode == LIGHT || mode == DARK) mode else AUTO
        prefs(context).edit().putString(KEY, stored).apply()
    }

    /** 当前实际生效的是不是深色（自动模式下看系统）。 */
    fun isDark(context: Context): Boolean = when (mode(context)) {
        LIGHT -> false
        DARK -> true
        else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    /** 在 Activity.attachBaseContext 里套一层，强制浅/深时把 uiMode 改掉。 */
    fun wrap(base: Context): Context {
        return when (mode(base)) {
            LIGHT -> withNight(base, false)
            DARK -> withNight(base, true)
            else -> base
        }
    }

    private fun withNight(base: Context, night: Boolean): Context = runCatching {
        val config = Configuration(base.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        base.createConfigurationContext(config)
    }.getOrDefault(base)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** 主题模式的中文标签，设置页与关于页共用。 */
fun themeModeLabel(mode: String): String = when (mode) {
    ThemeFx.LIGHT -> "浅色"
    ThemeFx.DARK -> "深色"
    else -> "跟随系统"
}
