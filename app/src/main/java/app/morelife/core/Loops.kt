package app.morelife.core

/**
 * 后台线程的两个基本积木。
 *
 * 之前这里是崩溃源头：停止/重建链路时会 `interrupt()` 工作线程，而 `Thread.sleep`
 * 被打断会抛 `InterruptedException`；Kotlin 的 `thread {}` 不吞异常，异常一路逃到
 * 线程顶层，Android 判为“未捕获异常”直接杀掉整个进程——表现就是仪表一断开、
 * App 立刻闪退。真机日志里的 FATAL EXCEPTION: morelife-pxc-heartbeat 就是这个。
 *
 * 所以这里的约定是：
 *  - 所有循环里的等待一律用 [sleepQuietly]，返回 false 表示“该退出了”，由调用方 break；
 *  - 所有后台线程一律用 [worker] 启动，最外层兜底，任何漏网的异常只记录不杀进程。
 */

/**
 * 可被打断的等待。被 `interrupt()` 时安静返回 false（当作退出信号），不抛异常。
 */
fun sleepQuietly(millis: Long): Boolean = try {
    Thread.sleep(millis)
    true
} catch (_: InterruptedException) {
    false
}

/**
 * 启动一个后台守护线程，并把所有异常关在内部。
 *
 * 注意：只用来跑“出问题也不该影响整个 App”的轮询/监听循环。真正的逻辑错误
 * 仍然要写日志，否则会被静默吞掉。
 */
fun worker(name: String, block: () -> Unit): Thread =
    Thread({
        try {
            block()
        } catch (_: InterruptedException) {
            // 正常停止路径，不记账
        } catch (error: Throwable) {
            MLog.e("[APP] $name 异常退出", error)
        }
    }, name).apply {
        isDaemon = true
        start()
    }
