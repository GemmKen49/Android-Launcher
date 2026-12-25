package com.avesdrop.suite.feature.workspace

import android.widget.Toast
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

/** Workspace > Photo: pick a photo, then edit it. One edit is kept in storage until it is saved or discarded. */
@Composable
internal fun PhotoEditorPage(incoming: String?, onIncomingHandled: () -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    var edit by remember { mutableStateOf(EditStore.load(context)) }
    var replaceWith by remember { mutableStateOf<String?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    val latest by rememberUpdatedState(edit)
    LaunchedEffect(edit) {
        delay(300)
        withContext(Dispatchers.IO) { EditStore.save(context, edit) }
    }
    DisposableEffect(Unit) { onDispose { EditStore.save(context, latest) } }

    /** An edit already in progress on another photo is only replaced after asking. */
    fun open(path: String) {
        val current = edit
        if (current != null && current.path != path && current.isChanged) {
            replaceWith = path
        } else if (current == null || current.path != path) {
            edit = EditRecipe(path = path)
        }
    }

    LaunchedEffect(incoming) {
        if (incoming != null) {
            open(incoming)
            onIncomingHandled()
        }
    }

    val current = edit
    if (current == null) {
        val images by produceState<List<ImageItem>?>(null, reloadTick) { value = withContext(Dispatchers.IO) { loadImages(context) } }
        Column(Modifier.fillMaxSize()) {
            Text("Pick a photo to edit", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp))
            val list = images
            when {
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No images found") }
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    modifier = Modifier.fillMaxSize(),
                    state = rememberKeptGridState("workspace:photos"),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(list, key = { it.path }) { image ->
                        ImageThumb(image, Modifier.aspectRatio(1f).clickable { open(image.path) })
                    }
                }
            }
        }
    } else {
        key(current.path) {
            EditorScreen(
                path = current.path,
                recipe = current,
                onRecipe = { edit = it },
                onSaved = { output ->
                    edit = null
                    val message = if (output.overwritten) "Original replaced" else "Saved ${output.file.name}"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                },
                onDiscard = { edit = null },
                onLibraryChanged = { reloadTick++ },
                onBusy = onBusy,
            )
        }
    }

    replaceWith?.let { next ->
        AlertDialog(
            onDismissRequest = { replaceWith = null },
            title = { Text("Replace the edit in progress?") },
            text = { Text("You are editing ${edit?.let { File(it.path).name } ?: "another photo"}. Starting a new edit throws that progress away.") },
            confirmButton = {
                TextButton(onClick = {
                    replaceWith = null
                    edit = EditRecipe(path = next)
                }) { Text("Replace") }
            },
            dismissButton = { TextButton(onClick = { replaceWith = null }) { Text("Keep it") } },
        )
    }
}
