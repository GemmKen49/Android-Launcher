package com.avesdrop.suite.core.apps

import com.avesdrop.suite.core.prefs.LocalAppearance
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.BitmapFactory
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val iconCache = LruCache<String, ImageBitmap>(256)

/** The one shape of every app icon: a square with the corner rounding from the launcher settings (50% = circle). */
@Composable
fun appIconShape() = RoundedCornerShape(percent = LocalAppearance.current.iconCorner.toInt().coerceIn(0, 50))

/** Loads the item's icon off the main thread and caches it. */
@Composable
fun AppIcon(item: LauncherItem, modifier: Modifier = Modifier, size: Dp = 56.dp) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    val cacheKey = "${item.key}@$px@${item.iconStamp}"
    // Held per key: a slot that now shows another app must not keep the old app's picture.
    val icon = remember(cacheKey) { mutableStateOf(iconCache.get(cacheKey)) }
    LaunchedEffect(cacheKey) {
        if (icon.value == null) {
            icon.value = withContext(Dispatchers.Default) {
                loadIcon(context, item, px).also { iconCache.put(cacheKey, it) }
            }
        }
    }
    val bitmap = icon.value
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = modifier.size(size).clip(appIconShape()),
            contentScale = ContentScale.Crop,
        )
    } else {
        Spacer(modifier.size(size))
    }
}

/** A full square picture of the icon; the shape is cut when it is drawn. */
private fun loadIcon(context: Context, item: LauncherItem, px: Int): ImageBitmap {
    if (item.iconStamp != 0L) {
        BitmapFactory.decodeFile(AppOverrides.iconFile(context, item.key).path)?.let {
            return Bitmap.createScaledBitmap(it, px, px, true).asImageBitmap()
        }
    }
    val drawable: Drawable = when (item) {
        is LauncherItem.Installed ->
            try {
                context.packageManager.getActivityIcon(item.component)
            } catch (e: PackageManager.NameNotFoundException) {
                context.packageManager.defaultActivityIcon
            }
        is LauncherItem.Internal -> requireNotNull(context.getDrawable(item.entry.iconRes))
    }
    return shapedBitmap(drawable, px)
}

/** Fills a square with [drawable] edge to edge, ignoring the phone maker's own icon mask. */
fun shapedBitmap(drawable: Drawable, px: Int): ImageBitmap {
    val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    if (drawable is AdaptiveIconDrawable) {
        // The layers are 108 units wide with the middle 72 visible.
        val bleed = px / 4
        listOfNotNull(drawable.background, drawable.foreground).forEach { layer ->
            layer.setBounds(-bleed, -bleed, px + bleed, px + bleed)
            layer.draw(canvas)
        }
        // A see-through background would leave the shape empty.
        canvas.drawColor(PLAIN_BACKING, PorterDuff.Mode.DST_OVER)
    } else {
        drawFilling(drawable, canvas, px)
    }
    return bitmap.asImageBitmap()
}

private val PLAIN_BACKING = Color.rgb(236, 236, 240)

/**
 * Old-style icons come with their own outline and margins: the margins are cut off so the picture reaches the edges,
 * and what its outline leaves open is filled with the colour found just inside it.
 */
private fun drawFilling(drawable: Drawable, canvas: Canvas, px: Int) {
    val drawn = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    drawable.setBounds(0, 0, px, px)
    drawable.draw(Canvas(drawn))
    val pixels = IntArray(px * px)
    drawn.getPixels(pixels, 0, px, 0, 0, px, px)
    var left = px
    var top = px
    var right = -1
    var bottom = -1
    for (y in 0 until px) {
        for (x in 0 until px) {
            // Soft shadows don't count as part of the icon.
            if (Color.alpha(pixels[y * px + x]) > 128) {
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
            }
        }
    }
    if (right < left || bottom < top) {
        canvas.drawColor(PLAIN_BACKING)
        return
    }
    canvas.drawColor(edgeColor(pixels, px, left, top, right, bottom))
    // A square cut around the picture's middle, as large as its longer side, so nothing is stretched or lost.
    val side = maxOf(right - left, bottom - top) + 1
    val x = (left + right + 1 - side) / 2
    val y = (top + bottom + 1 - side) / 2
    canvas.drawBitmap(drawn, Rect(x, y, x + side, y + side), Rect(0, 0, px, px), Paint(Paint.FILTER_BITMAP_FLAG))
}

/** The average of the solid pixels a little way in from the middle of each side. */
private fun edgeColor(pixels: IntArray, px: Int, left: Int, top: Int, right: Int, bottom: Int): Int {
    val inX = (right - left) / 12
    val inY = (bottom - top) / 12
    val middleX = (left + right) / 2
    val middleY = (top + bottom) / 2
    val samples = listOf(
        pixels[middleY * px + left + inX],
        pixels[middleY * px + right - inX],
        pixels[(top + inY) * px + middleX],
        pixels[(bottom - inY) * px + middleX],
    ).filter { Color.alpha(it) > 128 }
    if (samples.isEmpty()) return PLAIN_BACKING
    return Color.rgb(samples.sumOf { Color.red(it) } / samples.size, samples.sumOf { Color.green(it) } / samples.size, samples.sumOf { Color.blue(it) } / samples.size)
}
