package com.avesdrop.suite.feature.workspace

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.rememberKeptGridState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Picks the photo of a new photo project. */
@Composable
internal fun PhotoPickerDialog(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val images by produceState<List<ImageItem>?>(null) { value = withContext(Dispatchers.IO) { loadImages(context) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pick a photo") },
        text = {
            Box(Modifier.fillMaxWidth().height(420.dp), contentAlignment = Alignment.Center) {
                val list = images
                when {
                    list == null -> CircularProgressIndicator()
                    list.isEmpty() -> Text("No images found")
                    else -> LazyVerticalGrid(
                        columns = GridCells.Adaptive(80.dp),
                        modifier = Modifier.fillMaxSize(),
                        state = rememberKeptGridState("workspace:photos"),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(list, key = { it.path }) { image ->
                            ImageThumb(image, Modifier.aspectRatio(1f).clickable { onPick(image.path) })
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A photo project: the photo editor, keeping its edit in the project as you work. */
@Composable
internal fun PhotoEditorPage(
    saved: SavedProject,
    store: ProjectStore,
    onClose: () -> Unit,
    onKept: () -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var edit by remember { mutableStateOf(runCatching { decodeRecipe(saved.data) }.getOrNull()) }
    var saving by remember { mutableStateOf(false) }
    var deleted by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(edit)
    LaunchedEffect(edit) {
        delay(300)
        val recipe = edit ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { store.save(saved.id, recipe.toJson()) }
    }
    DisposableEffect(Unit) {
        onDispose { if (!deleted) latest?.let { store.save(saved.id, it.toJson()) } }
    }
    BackHandler { if (!saving) onClose() }

    val current = edit
    if (current == null || !File(current.path).isFile) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("The photo of this project is no longer there.")
            TextButton(onClick = onClose) { Text("Close") }
        }
        return
    }
    EditorScreen(
        path = current.path,
        recipe = current,
        onRecipe = { edit = it },
        onSaved = { output ->
            val message = if (output.overwritten) "Original replaced" else "Saved ${output.file.name}"
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            // Once the original is replaced, applying the same edit again would double it.
            val kept = if (output.overwritten) EditRecipe(path = current.path) else current
            edit = kept
            store.save(saved.id, kept.toJson())
            store.markExported(saved.id)
            onKept()
            onClose()
        },
        onDiscard = {
            deleted = true
            store.delete(saved.id)
            onClose()
        },
        onClose = { if (!saving) onClose() },
        onLibraryChanged = {},
        onBusy = {
            saving = it
            onBusy(it)
        },
    )
}
