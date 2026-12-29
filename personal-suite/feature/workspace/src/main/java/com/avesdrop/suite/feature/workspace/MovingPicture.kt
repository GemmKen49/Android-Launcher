package com.avesdrop.suite.feature.workspace

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.avesdrop.suite.core.media.Animation
import com.avesdrop.suite.core.media.animationKind
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Animated GIF, APNG and WebP pictures on the video timeline. They loop for as long as their clip lasts.

/** Files larger than this are used as still pictures rather than read into memory. */
private const val MAX_BYTES = 64L * 1024 * 1024

private val kinds = ConcurrentHashMap<String, String>()

/** True when the file holds an animation. Reads only the start of it, and only once. */
internal fun isAnimated(path: String): Boolean {
    val file = File(path)
    val key = "$path:${file.length()}:${file.lastModified()}"
    val kind = kinds.getOrPut(key) { if (file.length() > MAX_BYTES) "" else animationKind(file).orEmpty() }
    return kind.isNotEmpty()
}

private fun stillPixels(data: ByteArray): Pair<IntArray, Int>? {
    val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return (pixels to bitmap.width).also { bitmap.recycle() }
}

/** The frames of one animation. */
internal class MovingPicture(private val animation: Animation) {
    private var index = -1
    private var bitmap: Bitmap? = null

    val width: Int get() = animation.width
    val height: Int get() = animation.height

    /** Which frame shows [timeMs] into the clip. */
    fun indexAt(timeMs: Long): Int = animation.frameAt(timeMs.coerceAtLeast(0L) % animation.durationMs)

    val count: Int get() = animation.count

    /** Frame number [index], as a picture of its own. */
    @Synchronized
    fun frame(index: Int): Bitmap =
        Bitmap.createBitmap(animation.picture(index.coerceIn(0, animation.count - 1)), animation.width, animation.height, Bitmap.Config.ARGB_8888)

    /** The picture [timeMs] into the clip. */
    @Synchronized
    fun frameAt(timeMs: Long): Bitmap {
        val wanted = indexAt(timeMs)
        val held = bitmap
        if (held != null && wanted == index) return held
        index = wanted
        return Bitmap.createBitmap(animation.picture(wanted), animation.width, animation.height, Bitmap.Config.ARGB_8888)
            .also { bitmap = it }
    }
}

/** The animation in [path], or null for a still picture or one that can't be read. Blocking. */
internal fun loadMoving(path: String): MovingPicture? = runCatching {
    if (!isAnimated(path)) null else Animation.read(File(path).readBytes(), ::stillPixels)?.let { MovingPicture(it) }
}.getOrNull()
