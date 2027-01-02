package com.avesdrop.suite.feature.workspace

import kotlinx.coroutines.CoroutineScope
import androidx.compose.material3.CircularProgressIndicator
import android.graphics.Bitmap
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.avesdrop.suite.core.storage.AllFilesAccessScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun isImagePath(path: String): Boolean =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(File(path).extension.lowercase())?.startsWith("image/") == true

/** A picture of nothing but [color], which is what a color clip is made of. */
internal fun writeColorPicture(color: Int, file: File): File {
    val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(color)
    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file
}

/** Three seconds of one color, [picture] being made of it. */
internal fun colorClip(picture: File, color: Int): Clip =
    Clip(System.nanoTime(), picture.path, "Color", IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Image, fill = color)

/** A new project holding several sent files one after another, or null when none can be read. */
private fun projectFromAll(store: ProjectStore, paths: List<String>): SavedProject? {
    if (paths.size == 1) return projectFrom(store, paths.first())
    val clips = paths.filter { File(it).isFile }.mapNotNull { path ->
        when {
            isImagePath(path) ->
                Clip(System.nanoTime(), path, File(path).name, IMAGE_MAX_MS, 0L, IMAGE_DEFAULT_MS, kind = ClipKind.Image)
            isAudioPath(path) ->
                readAudio(path)?.let { Clip(System.nanoTime(), it.path, it.title, it.durationMs, 0L, it.durationMs, kind = ClipKind.Audio) }
            else -> readVideo(path)?.let { Clip(System.nanoTime(), it.path, it.name, it.durationMs, 0L, it.durationMs) }
        }
    }
    if (clips.isEmpty()) return null
    return store.create(File(paths.first()).nameWithoutExtension, ProjectKind.Media, Project().adding(clips, 0L).encode())
}

/** A new project made from a file sent by another part of the suite, or null when it can't be read. */
private fun projectFrom(store: ProjectStore, path: String): SavedProject? {
    if (!File(path).isFile) return null
    val name = File(path).nameWithoutExtension
    if (isImagePath(path)) return store.create(name, ProjectKind.Photo, EditRecipe(path = path).toJson())
    val clip = if (isAudioPath(path)) {
        readAudio(path)?.let { Clip(System.nanoTime(), it.path, it.title, it.durationMs, 0L, it.durationMs, kind = ClipKind.Audio) }
    } else {
        readVideo(path)?.let { Clip(System.nanoTime(), it.path, it.name, it.durationMs, 0L, it.durationMs) }
    } ?: return null
    return store.create(name, ProjectKind.Media, Project(clips = listOf(clip)).encode())
}

@Composable
internal fun WorkspaceScreen(
    hasAccess: Boolean,
    onRequestAccess: () -> Unit,
    openRequest: String?,
    onOpenRequestHandled: () -> Unit,
    openId: String?,
    onOpen: (String?) -> Unit,
    onBusy: (Boolean) -> Unit,
    onLeave: (() -> Unit)? = null, // set in a window made for sent files: closing the editor closes the window
) {
    if (!hasAccess) {
        AllFilesAccessScreen("Workspace", onRequestAccess)
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ProjectStore(context) }
    var busy by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<ClipKind?>(null) } // a new video or audio project
    var pickingPhoto by remember { mutableStateOf(false) }
    // A color is being chosen for a new video; this holds what was picked before asking for it.
    var coloring by remember { mutableStateOf<List<Clip>?>(null) }
    // A project made from a sent file and not changed yet: closing it again leaves nothing behind.
    var untouched by remember { mutableStateOf<SavedProject?>(null) }

    fun setBusy(value: Boolean) {
        busy = value
        onBusy(value)
    }

    fun close() {
        val id = openId
        val fresh = untouched
        untouched = null
        if (onLeave == null) onOpen(null)
        if (id != null && fresh?.id == id) {
            // The window may be on its way out, so this must not end with it.
            CoroutineScope(Dispatchers.Main).launch {
                delay(500) // the editor's last save has to land first
                withContext(Dispatchers.IO) { if (store.load(id)?.data == fresh.data) store.delete(id) }
            }
        }
        onLeave?.invoke()
    }

    fun create(make: () -> SavedProject?) {
        scope.launch {
            val project = withContext(Dispatchers.IO) { make() }
            if (project == null) Toast.makeText(context, "Couldn't create the project", Toast.LENGTH_SHORT).show() else onOpen(project.id)
        }
    }

    LaunchedEffect(openRequest, busy) {
        val paths = openRequest?.split('\n') ?: return@LaunchedEffect
        if (busy) return@LaunchedEffect
        val project = withContext(Dispatchers.IO) { projectFromAll(store, paths) }
        if (project == null) {
            Toast.makeText(context, "Workspace can't edit this file", Toast.LENGTH_SHORT).show()
            onLeave?.invoke()
        } else {
            untouched = project
            onOpen(project.id)
        }
        onOpenRequestHandled()
    }

    // The editors are dark whatever the theme, so the system bar icons must be light while one is open.
    val activity = context as? ComponentActivity
    DisposableEffect(openId != null) {
        if (openId != null) {
            val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            activity?.enableEdgeToEdge(statusBarStyle = dark, navigationBarStyle = dark)
        } else {
            activity?.enableEdgeToEdge()
        }
        onDispose { }
    }

    if (openId == null && onLeave != null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else if (openId == null) {
        ProjectsScreen(
            store = store,
            onOpen = { onOpen(it) },
            onNewMedia = { picking = ClipKind.Video },
            onNewPhoto = { pickingPhoto = true },
        )
    } else {
        key(openId) {
            val project by produceState<Pair<Boolean, SavedProject?>>(false to null) {
                value = true to withContext(Dispatchers.IO) { store.load(openId) }
            }
            MaterialTheme(colorScheme = EditorColors) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        val saved = project.second
                        when {
                            !project.first -> Unit
                            saved == null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("This project can't be opened.")
                                TextButton(onClick = { close() }) { Text("Close") }
                            }
                            saved.kind == ProjectKind.Media -> EditorPage(
                                initial = saved.data,
                                still = store.stillFile(saved.id),
                                newFrameFile = store::newFrameFile,
                                newReverseFile = store::newReverseFile,
                                newDrawingFile = store::newDrawingFile,
                                onSave = { store.save(saved.id, it) },
                                onExported = {
                                    store.save(saved.id, it)
                                    store.markExported(saved.id)
                                    untouched = null
                                },
                                onClose = { close() },
                                onBusy = ::setBusy,
                            )
                            else -> PhotoEditorPage(saved, store, onClose = { close() }, onKept = { untouched = null }, onBusy = ::setBusy)
                        }
                    }
                }
            }
        }
    }

    fun projectName() = "Project " + SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date())

    picking?.let { kind ->
        MediaPickerDialog(
            kind = kind,
            onKind = { picking = it },
            onPick = { picked ->
                picking = null
                val new = Project().adding(picked, 0L)
                create { store.create(projectName(), ProjectKind.Media, new.encode()) }
            },
            onDismiss = { picking = null },
            onColor = { coloring = it },
        )
    }

    coloring?.let { picked ->
        ColorDialog(
            initial = 0xFFFFFFFF.toInt(),
            onPick = { color ->
                coloring = null
                picking = null
                val solid = color or (0xFF shl 24)
                create {
                    runCatching {
                        val picture = writeColorPicture(solid, store.newDrawingFile())
                        // Behind everything, filling the canvas; anything picked already goes on top of it.
                        val behind = colorClip(picture, solid).copy(background = true, row = BACKGROUND_ROW)
                        val started = Project().adding(picked, 0L)
                        store.create(projectName(), ProjectKind.Media, started.copy(clips = started.clips + behind).encode())
                    }.getOrNull()
                }
            },
            onDismiss = { coloring = null },
        )
    }

    if (pickingPhoto) {
        PhotoPickerDialog(
            onPick = { path ->
                pickingPhoto = false
                create { projectFrom(store, path) }
            },
            onDismiss = { pickingPhoto = false },
        )
    }
}
