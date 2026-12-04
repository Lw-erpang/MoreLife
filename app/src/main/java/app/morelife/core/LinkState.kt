package app.morelife.core

import android.os.Handler
import android.os.Looper

enum class Stage { OFF, WAIT, OK, ERROR }

data class Row(val text: String, val stage: Stage)

/**
 * 供界面观察的运行状态。所有写操作都在同一个锁里完成，读到的四个链路行总是自洽的。
 */
object LinkState {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var snapshot = Snapshot()

    data class Snapshot(
        val running: Boolean = false,
        val headline: String = "待连接",
        val headlineStage: Stage = Stage.OFF,
        val wifi: Row = Row("未配置", Stage.OFF),
        val sender: Row = Row("等待 CarLife 端口", Stage.OFF),
        val dash: Row = Row("未启动", Stage.OFF),
        val keys: Row = Row("未接管", Stage.OFF),
        val stream: Row = Row("—", Stage.OFF),
    )

    @Volatile
    var listener: ((Snapshot) -> Unit)? = null

    fun read(): Snapshot = snapshot

    fun setRunning(running: Boolean) = mutate { it.copy(running = running) }

    fun setHeadline(text: String, stage: Stage = Stage.WAIT) = mutate {
        it.copy(headline = text, headlineStage = stage)
    }

    fun setWifi(text: String, stage: Stage) = mutate { it.copy(wifi = Row(text, stage)) }

    fun setSender(text: String, stage: Stage) = mutate { it.copy(sender = Row(text, stage)) }

    fun setDash(text: String, stage: Stage) = mutate { it.copy(dash = Row(text, stage)) }

    fun setKeys(text: String, stage: Stage) = mutate { it.copy(keys = Row(text, stage)) }

    fun setStream(text: String, stage: Stage) = mutate { it.copy(stream = Row(text, stage)) }

    fun reset() = mutate {
        Snapshot(
            running = false,
            headline = "待连接",
            wifi = Row(if (it.wifi.stage == Stage.OK) it.wifi.text else "未配置", it.wifi.stage),
        )
    }

    private fun mutate(block: (Snapshot) -> Snapshot) {
        val next = synchronized(lock) {
            val updated = block(snapshot)
            snapshot = updated
            updated
        }
        main.post { listener?.invoke(next) }
    }
}
