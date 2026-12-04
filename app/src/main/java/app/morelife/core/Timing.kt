package app.morelife.core

import android.os.SystemClock

/**
 * “点开始 → 车机出画”的耗时埋点。
 *
 * MotoLife 6.12.24 反编译里能看到作者自己打了三处点（热点已连上 / 服务已拉起 / 探活完成），
 * 说明它的“快”是一秒一秒量出来的，不是感觉出来的。这里留同一套口径：
 * 用 [mark] 记下按开始的那一刻，各处日志带上 [since]，比较不同版本才有依据。
 */
object Timing {

    @Volatile
    private var castStartAt = 0L

    /** 用户按下“开始投屏”的那一刻。 */
    fun mark() {
        castStartAt = SystemClock.elapsedRealtime()
    }

    fun reset() {
        castStartAt = 0L
    }

    /** 距按开始过了多少毫秒；没记过返回 -1。 */
    fun since(): Long {
        val start = castStartAt
        if (start <= 0L) return -1L
        return SystemClock.elapsedRealtime() - start
    }

    /** 日志用文案：`· 1.8s`，没记过就是空串。 */
    fun tag(): String {
        val ms = since()
        if (ms < 0) return ""
        return "· %.1fs".format(java.util.Locale.US, ms / 1000.0)
    }
}
