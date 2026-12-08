package io.github.jakeranch.voiceagent

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 系统相册：拍照除了进小悉自己的时间轴，也写一份到相册（Pictures/小悉），
 * 这样用户打开系统相册就能直接看到，不用先进 App。
 */
object Gallery {

    fun savePhoto(ctx: Context, jpeg: ByteArray, name: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/小悉")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val ok = runCatching {
                resolver.openOutputStream(uri)?.use { it.write(jpeg) } != null
            }.getOrDefault(false)
            if (!ok) {
                resolver.delete(uri, null, null)
                return false
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            LogBus.log("照片已存相册：" + uri)
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "小悉",
            )
            dir.mkdirs()
            val f = File(dir, name)
            f.writeBytes(jpeg)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
            LogBus.log("照片已存相册：" + f.absolutePath)
            true
        }
    }.getOrDefault(false)
}
