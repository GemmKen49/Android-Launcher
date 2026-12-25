package com.avesdrop.suite.core.apps

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/** The user's own names and icons for apps. They only apply inside this suite. */
object AppOverrides {
    private const val ICON_SIDE = 512

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("app_overrides", Context.MODE_PRIVATE)

    fun name(context: Context, key: String): String? = prefs(context).getString("name:$key", null)

    /** Changes whenever the custom icon does; 0 means the app's own icon. */
    fun iconStamp(context: Context, key: String): Long = prefs(context).getLong("icon:$key", 0L)

    fun iconFile(context: Context, key: String): File =
        File(File(context.applicationContext.filesDir, "app_icons"), Uri.encode(key) + ".png")

    /** A blank name goes back to the app's own. */
    fun setName(context: Context, key: String, name: String) {
        val clean = name.trim()
        prefs(context).edit().apply {
            if (clean.isEmpty()) remove("name:$key") else putString("name:$key", clean)
        }.apply()
        AppCatalog.get(context).refresh()
    }

    /** Stores the middle square of the picked image. Blocking: call off the main thread. */
    fun setIcon(context: Context, key: String, uri: Uri) {
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val shortest = min(info.size.width, info.size.height)
            if (shortest > ICON_SIDE) {
                val factor = ICON_SIDE.toFloat() / shortest
                decoder.setTargetSize(
                    (info.size.width * factor).roundToInt().coerceAtLeast(1),
                    (info.size.height * factor).roundToInt().coerceAtLeast(1),
                )
            }
        }
        val side = min(decoded.width, decoded.height)
        val square = Bitmap.createBitmap(decoded, (decoded.width - side) / 2, (decoded.height - side) / 2, side, side)
        val target = iconFile(context, key)
        target.parentFile?.mkdirs()
        target.outputStream().use { check(square.compress(Bitmap.CompressFormat.PNG, 100, it)) { "The image could not be saved" } }
        prefs(context).edit().putLong("icon:$key", System.currentTimeMillis()).apply()
        AppCatalog.get(context).refresh()
    }

    fun clearIcon(context: Context, key: String) {
        iconFile(context, key).delete()
        prefs(context).edit().remove("icon:$key").apply()
        AppCatalog.get(context).refresh()
    }
}
