package com.avesdrop.suite.core.apps

import com.avesdrop.suite.core.prefs.LocalAppearance
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import android.graphics.Color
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

/** Fills a square with [drawable], ignoring the phone maker's own icon mask. */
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
    } else {
        // Old-style icons have their own outline: put them on a plain backing so they fill the shape too.
        canvas.drawColor(Color.rgb(236, 236, 240))
        val inset = px * 14 / 100
        drawable.setBounds(inset, inset, px - inset, px - inset)
        drawable.draw(canvas)
    }
    return bitmap.asImageBitmap()
}
