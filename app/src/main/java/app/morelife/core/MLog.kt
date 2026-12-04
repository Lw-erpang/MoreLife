package app.morelife.core

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 轻量环形日志：内存里保留最近若干行，供界面底部实时显示与故障排查。
 *
 * 同时滚动落盘（默认 2 × 384KB，超出就覆盖最旧的一份）。之前刻意不落盘，
 * 但真机联调时进程一被杀日志就没了，出了黑屏/崩退根本没法回溯——现在改成
 * 有上限的持久化，正常使用也就几百 KB，不会写满存储。
 */
object MLog {
    private const val TAG = "MoreLife"
    private const val MAX_LINES = 1500

    private const val FILE_MAX_BYTES = 384 * 1024L
    private const val FILE_NAME = "morelife.log"
    private const val FILE_PREV = "morelife.1.log"
    private const val CRASH_NAME = "morelife-crash.log"

    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var sink: ((String) -> Unit)? = null

    private val queue = LinkedBlockingQueue<String>(4096)

    @Volatile
    private var writer: Thread? = null

    @Volatile
    private var logFile: File? = null

    /** 落盘目录，供诊断导出时随包带走。 */
    fun file(): File? = logFile

    /**
     * 日志目录里所有还有内容的文件：当前日志、轮转出来的上一份、崩溃记录。
     * 顺序就是诊断包里希望看到的顺序（越新越靠前）。
     */
    fun files(): List<File> {
        val dir = logFile?.parentFile ?: return emptyList()
        return listOf(CRASH_NAME, FILE_NAME, FILE_PREV)
            .map { File(dir, it) }
            .filter { it.isFile && it.length() > 0 }
    }

    /**
     * 崩溃记录单独落一份。
     *
     * 主日志是滚动的，最坏情况下崩溃堆栈可能刚好被后来的日志挤进轮转文件甚至挤掉；
     * 单独一份只追加不轮转，代价是几百字节，换来的是“闪退后还有证据”。
     */
    fun recordCrash(text: String) {
        val dir = logFile?.parentFile ?: return
        runCatching {
            val file = File(dir, CRASH_NAME)
            if (file.length() > 256 * 1024L) file.delete()
            file.appendText(text)
        }
    }

    /**
     * 启动落盘线程。重复调用安全，只有第一次生效。
     * 放在 Application.onCreate 里调，保证服务、Activity、崩溃回调的日志都能留住。
     */
    fun install(context: Context) {
        if (writer != null) return
        synchronized(this) {
            if (writer != null) return
            val dir = File(context.applicationContext.filesDir, "logs")
            if (!dir.exists() && !dir.mkdirs()) return
            val file = File(dir, FILE_NAME)
            logFile = file
            val thread = Thread({ writeLoop(file) }, "morelife-logfile")
            thread.isDaemon = true
            thread.start()
            writer = thread
        }
        write("I", "===== 会话开始 v${appVersion(context)} =====")
    }

    fun i(message: String) = write("I", message)

    fun w(message: String) = write("W", message)

    fun e(message: String, error: Throwable? = null) = write(
        "E",
        if (error == null) message else "$message ← ${error.javaClass.simpleName}: ${error.message}",
    )

    /** 崩溃前给落盘线程一点时间把队列排空，别让最关键的堆栈丢掉。 */
    fun flushBlocking(timeoutMs: Long = 1_200L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (queue.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
    }

    private fun write(level: String, message: String) {
        val time = synchronized(stamp) { stamp.format(Date()) }
        val line = "$time $level $message"
        Log.println(if (level == "E") Log.ERROR else Log.DEBUG, TAG, message)
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        sink?.invoke(line)
        // 队列满了就丢（宁可少几行日志，也不能把网络线程堵住）
        queue.offer(line)
    }

    private fun writeLoop(file: File) {
        val buffer = StringBuilder()
        while (true) {
            val first = queue.poll(1, TimeUnit.SECONDS) ?: continue
            buffer.setLength(0)
            buffer.append(first).append('\n')
            while (buffer.length < 16 * 1024) {
                val next = queue.poll() ?: break
                buffer.append(next).append('\n')
            }
            runCatching { append(file, buffer) }
        }
    }

    private fun append(file: File, text: CharSequence) {
        if (file.length() > FILE_MAX_BYTES) rotate(file)
        FileOutputStream(file, true).use { out ->
            out.write(text.toString().toByteArray())
            out.flush()
        }
    }

    private fun rotate(file: File) {
        val prev = File(file.parentFile, FILE_PREV)
        runCatching { if (prev.exists()) prev.delete() }
        runCatching { file.renameTo(prev) }
    }

    private fun appVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }

    fun tail(count: Int): String = synchronized(lines) { lines.takeLast(count).joinToString("\n") }
}
