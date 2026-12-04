package app.morelife

import android.app.Application
import android.os.Looper
import app.morelife.core.Config
import app.morelife.core.MLog
import app.morelife.dash.DashIdentity

/**
 * 进程入口。除了把日志落到磁盘、把崩溃堆栈写进同一份日志，还负责最后一道拦截。
 *
 * 真机联调最怕“闪一下就没了”，用户手上没有任何证据。所以：
 *  - 崩溃堆栈与正常日志连在一起，打开诊断报告就能看到；
 *  - 后台线程的未捕获异常只记录，不再让整个进程陪葬——投屏是个多线程长任务，
 *    任何一个轮询线程出错都不该把正在跑的画面一起打断。
 *    主线程的异常仍然按系统默认流程走（那才是真的“崩了”）。
 */
class MoreLifeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        MLog.install(this)
        Config.init(this)
        DashIdentity.init(this)

        // 我们放出来的声音不能再被别的东西抓走：发送端（CarWith/CarLife）正在用
        // REMOTE_SUBMIX 抓本机媒体音频，一旦把我们的输出也卷进那条旁路，
        // 手机喇叭和蓝牙都听不见（日志里却只有“已送出 xxKB”）。全进程声明不可采集，
        // AudioOut 里还按单个 AudioTrack 又声明了一次，双保险。
        runCatching {
            getSystemService(android.media.AudioManager::class.java)
                ?.setAllowedCapturePolicy(android.media.AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val onMain = thread === Looper.getMainLooper().thread
            runCatching {
                MLog.e(
                    if (onMain) "[APP] 主线程未捕获异常 @${thread.name}"
                    else "[APP] 后台线程未捕获异常 @${thread.name}（进程继续）",
                    error,
                )
                error.stackTrace.take(30).forEach { frame ->
                    MLog.e("[APP]   at $frame")
                }
                MLog.flushBlocking()
                // 主日志会轮转，崩溃单独留一份，导出的诊断包里不会被挤掉
                MLog.recordCrash(
                    buildString {
                        append("===== ")
                        append(
                            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                                .format(java.util.Date()),
                        )
                        append(" =====\n")
                        append(if (onMain) "主线程" else "后台线程").append(" @").append(thread.name)
                        append('\n')
                        append(android.util.Log.getStackTraceString(error)).append('\n')
                    },
                )
            }
            if (onMain) {
                previous?.uncaughtException(thread, error)
            }
            // 后台线程：仅该线程结束，投屏链路继续。
            // 工作线程都应该走 core/worker 启动，这里是兜底，正常不该被触发。
        }
    }
}
