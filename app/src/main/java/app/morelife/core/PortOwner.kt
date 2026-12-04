package app.morelife.core

import android.content.Context
import android.os.Process
import java.io.File

/**
 * 端口占用者定位。
 *
 * 监听三个固定端口，最怕的不是“绑不上”，而是只知道“绑定失败”却不知道是谁占着——
 * 常见原因是上一个实例没退干净，或者同时装了别的投屏 App。Android 上没有 netstat，
 * 这里直接读 /proc/net/tcp{,6}：处于 LISTEN（状态 0A）且本地端口匹配的那一行，
 * 第 8 列就是 socket 的 uid，再翻成包名。
 *
 * 读不到（权限受限、格式变化）就返回 null，绝不影响主流程。
 */
object PortOwner {

    fun describe(context: Context, port: Int): String? {
        val uid = listeningUid(port) ?: return null
        val name = runCatching { context.packageManager.getNameForUid(uid) }.getOrNull()
        return when {
            !name.isNullOrBlank() -> "$name（uid $uid）"
            uid == Process.myUid() -> "本应用的上一个实例（uid $uid）"
            else -> "uid $uid"
        }
    }

    private fun listeningUid(port: Int): Int? {
        val hexPort = Integer.toHexString(port).uppercase().padStart(4, '0')
        for (path in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val uid = runCatching { scan(File(path), hexPort) }.getOrNull()
            if (uid != null) return uid
        }
        return null
    }

    private fun scan(file: File, hexPort: String): Int? {
        if (!file.canRead()) return null
        file.bufferedReader().useLines { lines ->
            lines.drop(1).forEach { line ->
                val columns = line.trim().split(WHITESPACE)
                if (columns.size < 8) return@forEach
                // sl local_address rem_address st ... uid ...
                if (columns[3] != "0A") return@forEach
                if (!columns[1].endsWith(":$hexPort")) return@forEach
                return columns[7].toIntOrNull()
            }
        }
        return null
    }

    private val WHITESPACE = Regex("\\s+")
}
