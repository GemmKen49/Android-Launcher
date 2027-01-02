package com.avesdrop.suite

import android.os.Environment
import android.media.MediaScannerConnection
import com.avesdrop.suite.feature.workspace.OpenedWorkspaceActivity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.avesdrop.suite.core.design.SuiteTheme
import com.avesdrop.suite.core.opened.OpenedCopies
import com.avesdrop.suite.core.opened.startOpened
import com.avesdrop.suite.core.storage.canManageAllFiles
import com.avesdrop.suite.feature.documents.OpenedPdfActivity
import com.avesdrop.suite.feature.files.ARCHIVE_VIEW_DIR
import com.avesdrop.suite.feature.files.OpenedArchiveActivity
import com.avesdrop.suite.feature.files.OpenedTextActivity
import com.avesdrop.suite.feature.files.isArchiveName
import com.avesdrop.suite.feature.files.isTextName
import com.avesdrop.suite.feature.gallery.OpenedImageActivity
import com.avesdrop.suite.feature.music.OpenedAudioActivity
import com.avesdrop.suite.feature.player.OpenedVideoActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private enum class Kind(val window: Class<out android.app.Activity>) {
    Video(OpenedVideoActivity::class.java),
    Audio(OpenedAudioActivity::class.java),
    Image(OpenedImageActivity::class.java),
    Pdf(OpenedPdfActivity::class.java),
    Archive(OpenedArchiveActivity::class.java),
    Text(OpenedTextActivity::class.java),
}

/** One thing that was sent: its name and kind are known before it is fetched. */
private class Incoming(val uri: Uri, val name: String, val kind: Kind)

private fun kindOf(name: String, mime: String?): Kind? {
    val byName = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
    val types = listOfNotNull(mime?.lowercase(), byName)
    return when {
        isArchiveName(name) -> Kind.Archive
        types.any { it.startsWith("video/") } -> Kind.Video
        types.any { it.startsWith("audio/") || it == "application/ogg" } -> Kind.Audio
        types.any { it.startsWith("image/") } -> Kind.Image
        types.any { it == "application/pdf" } -> Kind.Pdf
        isTextName(name) || types.any { it.startsWith("text/") || it == "application/json" || it == "application/xml" } -> Kind.Text
        else -> null
    }
}

/** A name that stays inside the folder it is put in, with an extension when the type is known. */
private fun safeName(name: String, mime: String?): String {
    var clean = name.substringAfterLast('/').replace('\u0000', '_').trim().takeLast(120)
    if (clean.isEmpty() || clean == "." || clean == "..") clean = "file"
    if ('.' !in clean) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { clean += ".$it" }
    return clean
}

private fun ContentResolver.column(uri: Uri, column: String): String? = runCatching {
    query(uri, arrayOf(column), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()

private fun Context.describe(uri: Uri, sentType: String?): Incoming? {
    val content = uri.scheme == ContentResolver.SCHEME_CONTENT
    if (!content && uri.scheme != ContentResolver.SCHEME_FILE) return null
    val type = (if (content) contentResolver.getType(uri) else null) ?: sentType?.takeUnless { '*' in it }
    val shown = (if (content) contentResolver.column(uri, OpenableColumns.DISPLAY_NAME) else null)
        ?: uri.lastPathSegment.orEmpty()
    val name = safeName(shown, type)
    return kindOf(name, type)?.let { Incoming(uri, name, it) }
}

private fun isShared(file: File): Boolean = file.path.startsWith("/storage/")

/** The file on the phone's storage behind [uri], when it can be found and read. */
private fun Context.realFile(uri: Uri): File? {
    if (!canManageAllFiles()) return null
    val found = if (uri.scheme == ContentResolver.SCHEME_FILE) {
        uri.path?.let { File(it) }
    } else {
        runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { descriptor: ParcelFileDescriptor ->
                val target = File(Os.readlink("/proc/self/fd/${descriptor.fd}"))
                target.takeIf { it.length() == descriptor.statSize }
            }
        }.getOrNull()?.takeIf { isShared(it) && it.canRead() }
            ?: uri.takeIf { it.authority == MediaStore.AUTHORITY }
                ?.let { contentResolver.column(it, MediaStore.MediaColumns.DATA) }?.let { File(it) }
    }
    return runCatching { found?.canonicalFile }.getOrNull()?.takeIf { isShared(it) && it.isFile && it.canRead() }
}

/**
 * The suite's own provider can reach the app's private files, and another app may send such an address here. Only
 * shared storage and the files opened out of archives are let through.
 */
private fun Context.allowed(uri: Uri): Boolean {
    val path = when {
        uri.scheme == ContentResolver.SCHEME_FILE -> uri.path
        uri.authority?.substringAfterLast('@') == "$packageName.fileprovider" ->
            uri.path?.takeIf { it.startsWith("/root/") }?.removePrefix("/root")
        uri.authority?.substringAfterLast('@')?.startsWith(packageName) == true -> null
        else -> return true
    } ?: return false
    val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return false
    val unpacked = File(cacheDir, ARCHIVE_VIEW_DIR).canonicalPath + "/"
    return isShared(file) || file.path.startsWith(unpacked)
}

private fun unused(folder: File, name: String): File {
    var target = File(folder, name)
    var number = 1
    while (target.exists()) target = File(folder, "${number++} $name")
    return target
}

private suspend fun Context.copy(item: Incoming, folder: File): File =
    unused(folder, item.name).also { copyInto(item.uri, it) }

private suspend fun Context.copyInto(uri: Uri, target: File) {
    val input = contentResolver.openInputStream(uri) ?: throw IOException("nothing to read")
    input.use { from ->
        target.outputStream().use { to ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = from.read(buffer)
                if (read < 0) break
                to.write(buffer, 0, read)
            }
        }
    }
}

/** The media kinds Workspace can put on a timeline. */
private val EDITABLE = setOf(Kind.Video, Kind.Audio, Kind.Image)

/** A project keeps pointing at its files, so one that can't be traced is saved where it will stay: Downloads. */
private fun downloadsFolder(): File =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }

/**
 * Takes what other apps send with "Open with" or "Share" and shows it in a temporary window of the matching kind.
 * A file that can't be traced to a place on the phone is copied first; the copy goes when its window is closed.
 */
class OpenActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent
        setContent {
            SuiteTheme {
                // Ends with the window, so Cancel also stops a copy part-way.
                LaunchedEffect(Unit) {
                    val problem = try {
                        open(request)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Couldn't open it"
                    }
                    problem?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
                    finish()
                }
                AlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text("Opening…") },
                    text = { LinearProgressIndicator() },
                    confirmButton = {},
                    dismissButton = { TextButton(onClick = { finish() }) { Text("Cancel") } },
                )
            }
        }
    }

    /** Starts a Workspace project from [items]. Blocking work: call off the main thread. */
    private suspend fun edit(items: List<Incoming>, sent: Int): String? {
        if (items.isEmpty()) return "Workspace can't edit this file"
        val made = mutableListOf<File>()
        var done = false
        try {
            val files = items.map { item ->
                realFile(item.uri) ?: run {
                    val folder = downloadsFolder()
                    // Recorded before it is filled, so that a cancelled copy is removed too.
                    val target = unused(folder, item.name).also { made += it }
                    copyInto(item.uri, target)
                    target
                }
            }
            if (made.isNotEmpty()) {
                MediaScannerConnection.scanFile(applicationContext, made.map { it.path }.toTypedArray(), null, null)
            }
            withContext(Dispatchers.Main) { startOpened(OpenedWorkspaceActivity::class.java, files, false) }
            done = true
        } finally {
            if (!done) made.forEach { it.delete() }
        }
        return when {
            made.isNotEmpty() -> "Saved a copy to Downloads for the project"
            items.size < sent -> "Added ${items.size} of $sent"
            else -> null
        }
    }

    /** Returns what went wrong, or null. */
    @Suppress("DEPRECATION")
    private suspend fun open(request: Intent): String? {
        val uris: List<Uri> = when (request.action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> listOfNotNull(request.data)
            Intent.ACTION_SEND -> listOfNotNull(request.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> request.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        val sentText = request.getCharSequenceExtra(Intent.EXTRA_TEXT)
        // Picked "Workspace" in the chooser (or asked to edit): edit the files instead of showing them.
        val editing = request.action == Intent.ACTION_EDIT || request.component?.className?.endsWith(".OpenWorkspace") == true
        var copies: File? = null
        var kept = false
        try {
            return withContext(Dispatchers.IO) {
                // Text shared on its own, such as a selection or a link.
                if (uris.isEmpty() && request.action == Intent.ACTION_SEND && sentText != null) {
                    val folder = OpenedCopies.newFolder(this@OpenActivity).also { copies = it }
                    val file = File(folder, "Shared text.txt").apply { writeText(sentText.toString()) }
                    withContext(Dispatchers.Main) { startOpened(Kind.Text.window, listOf(file), true) }
                    kept = true
                    return@withContext null
                }
                val found = uris.filter { allowed(it) }.mapNotNull { describe(it, request.type) }
                if (editing) return@withContext edit(found.filter { it.kind in EDITABLE }, uris.size)
                val kind = found.firstOrNull()?.kind ?: return@withContext "Can't open this kind of file"
                val items = found.filter { it.kind == kind }
                val real = items.map { realFile(it.uri) }
                // One window holds either the files themselves or copies, never a mix.
                val temporary = real.any { it == null }
                val files = if (temporary) {
                    val folder = OpenedCopies.newFolder(this@OpenActivity).also { copies = it }
                    items.map { copy(it, folder) }
                } else {
                    real.filterNotNull()
                }
                withContext(Dispatchers.Main) { startOpened(kind.window, files, temporary) }
                kept = true
                if (items.size < uris.size) "Opened ${items.size} of ${uris.size}" else null
            }
        } finally {
            // Cancelled or failed part-way: nothing will come back for the copies.
            if (!kept) copies?.deleteRecursively()
        }
    }
}
