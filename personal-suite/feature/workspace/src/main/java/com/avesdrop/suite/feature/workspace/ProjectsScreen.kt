package com.avesdrop.suite.feature.workspace

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.rememberKeptGridState
import com.avesdrop.suite.core.media.NamePromptDialog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.avesdrop.suite.core.R as CoreR

/** What a project's card shows, worked out from its saved text. */
private class ProjectCard(
    val project: SavedProject,
    val cover: Pair<String, Long>?,
    val detail: String,
    val whole: Boolean = false, // a photo is shown with nothing cut off
)

private fun cardFor(project: SavedProject, still: File): ProjectCard {
    if (project.kind == ProjectKind.Photo) {
        val recipe = runCatching { decodeRecipe(project.data) }.getOrNull()
        val drawn = recipe != null &&
            (still.isFile && still.lastModified() >= project.updatedAt || savePhotoStill(recipe, still))
        val cover = if (drawn) still.path to still.lastModified() else recipe?.let { it.path to 0L }
        return ProjectCard(project, cover, "Photo", whole = true)
    }
    val media = decodeProject(project.data)
    val kind = if (media.clips.isAudioOnly) "Audio" else "Video"
    // The file's time goes with it, so a newly drawn thumbnail is read again.
    val cover = if (still.isFile) still.path to still.lastModified() else media.cover()
    return ProjectCard(project, cover, "$kind · ${timelineClock(media.clips.totalMs())}")
}

/** Workspace's first screen: start a new project, or go on with a saved one. */
@Composable
internal fun ProjectsScreen(store: ProjectStore, onOpen: (String) -> Unit, onNewMedia: () -> Unit, onNewPhoto: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<SavedProject?>(null) }
    var deleting by remember { mutableStateOf<SavedProject?>(null) }
    val cards by produceState<List<ProjectCard>?>(null, tick) {
        value = withContext(Dispatchers.IO) { store.list().map { cardFor(it, store.stillFile(it.id)) } }
    }

    fun change(action: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) { action() }
            tick++
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Text("Workspace", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(16.dp))
            Button(
                onClick = { choosing = true },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(72.dp),
            ) {
                Icon(painterResource(CoreR.drawable.ic_s_add), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("New project", style = MaterialTheme.typography.titleMedium)
            }
            Text("Projects", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))

            val list = cards
            when {
                list == null -> Unit
                list.isEmpty() -> Text(
                    "No projects yet",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(160.dp),
                    state = rememberKeptGridState("workspace:projects"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(list, key = { it.project.id }) { card ->
                        ProjectTile(
                            card,
                            onOpen = { onOpen(card.project.id) },
                            onRename = { renaming = card.project },
                            onDuplicate = { change { store.duplicate(card.project.id) } },
                            onDelete = { deleting = card.project },
                        )
                    }
                }
            }
        }
    }

    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("New project") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        Triple("Video or audio", R.drawable.ic_ws_video, onNewMedia),
                        Triple("Photo", R.drawable.ic_ws_photo, onNewPhoto),
                    ).forEach { (label, icon, action) ->
                        OutlinedButton(
                            onClick = {
                                choosing = false
                                action()
                            },
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                        ) {
                            Icon(painterResource(icon), contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
        )
    }

    renaming?.let { project ->
        NamePromptDialog(
            title = "Rename project",
            initial = project.name,
            confirmLabel = "Rename",
            onConfirm = { name ->
                renaming = null
                change { store.rename(project.id, name.trim()) }
            },
            onDismiss = { renaming = null },
        )
    }

    deleting?.let { project ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${project.name}?") },
            text = { Text("The project is removed. Your photos, videos, songs and exported files are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    change { store.delete(project.id) }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ProjectTile(card: ProjectCard, onOpen: () -> Unit, onRename: () -> Unit, onDuplicate: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.clickable(onClick = onOpen)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val cover = card.cover
            if (cover != null) {
                Frame(cover.first, cover.second, Modifier.matchParentSize(), whole = card.whole)
            } else {
                Icon(painterResource(R.drawable.ic_ws_music), contentDescription = null)
            }
            Text(
                if (card.project.isDraft) "Draft" else "Exported",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(top = 6.dp)) {
                Text(card.project.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${card.detail} · ${DateUtils.getRelativeTimeSpanString(card.project.updatedAt)}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(painterResource(CoreR.drawable.ic_s_more_vert), contentDescription = "More")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    listOf("Rename" to onRename, "Duplicate" to onDuplicate, "Delete" to onDelete).forEach { (label, action) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                menu = false
                                action()
                            },
                        )
                    }
                }
            }
        }
    }
}
