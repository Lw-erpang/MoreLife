package app.morelife.core

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings

/**
 * 应用内下载更新包。
 *
 * 不用浏览器打开链接：MIUI 会把 `*.apk` 的 http(s) 链接劫持到应用商店，
 * 点「下载更新」跳进小米商店，用户拿不到我们的包。改走系统 DownloadManager：
 * 下载到应用自己的目录，完成后拿 content:// 交给系统安装器。
 */
object ApkDownload {

    private const val MIME = "application/vnd.android.package-archive"
    private const val DIR = "updates"

    data class Progress(val state: Int, val done: Long, val total: Long) {
        val fraction: Float
            get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    fun fileName(tag: String): String = "MoreLife-$tag.apk"

    /** 入队返回下载 id；失败返回 null（DownloadManager 不可用或参数被拒）。 */
    fun start(context: Context, url: String, tag: String): Long? {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return null
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("MoreLife $tag")
            .setDescription("正在下载更新")
            .setMimeType(MIME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, "$DIR/${fileName(tag)}")
            .setAllowedOverRoaming(false)
        return runCatching { manager.enqueue(request) }.getOrNull()
    }

    /** 查下载状态；id 已失效（比如系统清了记录）返回 null。 */
    fun progress(context: Context, id: Long): Progress? {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return null
        val cursor = runCatching {
            manager.query(DownloadManager.Query().setFilterById(id))
        }.getOrNull() ?: return null
        cursor.use {
            if (!it.moveToFirst()) return null
            val state = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val done = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            return Progress(state, done, total)
        }
    }

    /**
     * 把下载好的包交给系统安装器。
     *
     * 返回失败原因（可直接展示），成功返回 null。系统装不了的情况只有两种：
     * 我们的进程读不到那个 content://（极少），或者设备上压根没有安装器。
     */
    fun install(context: Context, id: Long): String? {
        val manager = context.getSystemService(DownloadManager::class.java)
            ?: return "系统下载器不可用"
        val uri = manager.getUriForDownloadedFile(id) ?: return "找不到下载好的安装包"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            null
        } catch (e: Exception) {
            e.message ?: "系统没有可用的安装器"
        }
    }

    /** 是否已经允许「安装未知应用」；没允许时系统安装器会直接弹窗拦住。 */
    fun canInstall(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 跳到「安装未知应用」授权页；有的机型没有这一页，退回到应用详情。 */
    fun openInstallSettings(context: Context) {
        val direct = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(direct)
        } catch (e: Exception) {
            runCatching { context.startActivity(fallback) }
        }
    }
}
