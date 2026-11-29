package app.morelife.core

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 画面截图落盘。
 *
 * 走 MediaStore 存进相册 `Pictures/MoreLife`，Android 10+ 不需要任何存储权限；
 * 万一 MediaStore 被 ROM 拦下，再退回应用私有目录，至少不丢图。
 */
object Shots {

    private val nameStamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    /** 返回给用户看的位置描述；失败返回 null。 */
    fun save(context: Context, bitmap: Bitmap): String? {
        val name = "MoreLife-${nameStamp.format(Date())}.png"
        val album = runCatching { saveToGallery(context, bitmap, name) }.getOrNull()
        if (album != null) return album

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, name)
        val ok = runCatching {
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.isSuccess
        if (!ok) return null
        MLog.i("[APP] 截图已存到私有目录 ${file.absolutePath}")
        return file.absolutePath
    }

    private fun saveToGallery(context: Context, bitmap: Bitmap, name: String): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MoreLife")
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("insert failed")
        resolver.openOutputStream(uri)?.use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IllegalStateException("compress failed")
            }
        } ?: throw IllegalStateException("no output stream")
        MLog.i("[APP] 截图已存相册 Pictures/MoreLife/$name")
        return "相册 Pictures/MoreLife/$name"
    }
}
