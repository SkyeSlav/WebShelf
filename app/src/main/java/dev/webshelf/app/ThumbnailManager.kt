package dev.webshelf.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Card thumbnails captured from the runner WebView, stored as
 * filesDir/thumbs/<app-id>.png. Included in backups by BackupManager.
 */
class ThumbnailManager(context: Context) {
    private val root = File(context.filesDir, "thumbs").apply { mkdirs() }

    fun fileFor(appId: String) = File(root, "$appId.png")

    suspend fun save(appId: String, bitmap: Bitmap) = withContext(Dispatchers.IO) {
        val scaled = if (bitmap.width > MAX_WIDTH) {
            val height = (bitmap.height.toLong() * MAX_WIDTH / bitmap.width).toInt()
                .coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, MAX_WIDTH, height, true)
        } else bitmap
        fileFor(appId).outputStream().buffered().use { out ->
            scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
    }

    suspend fun load(appId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val file = fileFor(appId)
        if (!file.isFile) null
        else runCatching { BitmapFactory.decodeFile(file.path)?.asImageBitmap() }
            .getOrNull()
    }

    private companion object {
        const val MAX_WIDTH = 480
    }
}
