package com.avesdrop.suite.core.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private const val KEEP_AS_IS_BYTES = 1_500_000
private const val MAX_SIDE = 1600
private const val MAX_PICKED_BYTES = 40_000_000

/** Shows the cover art and offers another picture or none, asking once more before the file is changed. */
@Composable
internal fun CoverDialog(row: DetailRow, fileName: String, onDismiss: () -> Unit, onSave: (ByteArray?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var chosen by remember { mutableStateOf<ByteArray?>(null) } // a picture picked here
    var removing by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        reading = true
        scope.launch {
            val picture = withContext(Dispatchers.IO) { runCatching { coverFrom(context, uri) }.getOrNull() }
            if (picture == null) Toast.makeText(context, "Couldn't read that picture", Toast.LENGTH_SHORT).show()
            chosen = picture
            reading = false
        }
    }

    if (removing) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Change the original file?") },
            text = { Text("$fileName\n${row.label}: removed") },
            confirmButton = { TextButton(onClick = { onSave(null) }) { Text("Change") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
        return
    }

    val shown = chosen ?: row.picture
    val preview = remember(shown) { shown?.let { decodeWithin(it, 512)?.asImageBitmap() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(row.label) },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    reading -> Text("Loading…")
                    preview != null -> Image(preview, contentDescription = "Cover art", modifier = Modifier.size(200.dp))
                    else -> Text("No cover art")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { pick.launch("image/*") }, enabled = !reading) { Text("Choose picture") }
                    if (row.picture != null) TextButton(onClick = { removing = true }) { Text("Remove") }
                }
                if (chosen != null) Text("Save changes the original file $fileName.")
            }
        },
        confirmButton = { TextButton(onClick = { onSave(chosen) }, enabled = chosen != null && !reading) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun decodeWithin(data: ByteArray, side: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > side * 2) sample *= 2
    return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/** The picked picture as a JPEG or PNG of a sensible size; small ones of those kinds are taken as they are. */
private fun coverFrom(context: Context, uri: Uri): ByteArray {
    val data = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
            require(out.size() <= MAX_PICKED_BYTES)
        }
        out.toByteArray()
    }
    if (data.size <= KEEP_AS_IS_BYTES && coverMime(data) != null) return data
    val decoded = requireNotNull(decodeWithin(data, MAX_SIDE))
    val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(decoded.width, decoded.height))
    val small = Bitmap.createScaledBitmap(
        decoded,
        maxOf(1, (decoded.width * scale).toInt()),
        maxOf(1, (decoded.height * scale).toInt()),
        true,
    )
    // JPEG has no see-through parts: they become white, not black.
    val flat = Bitmap.createBitmap(small.width, small.height, Bitmap.Config.ARGB_8888)
    Canvas(flat).apply {
        drawColor(Color.WHITE)
        drawBitmap(small, 0f, 0f, null)
    }
    return ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
}
