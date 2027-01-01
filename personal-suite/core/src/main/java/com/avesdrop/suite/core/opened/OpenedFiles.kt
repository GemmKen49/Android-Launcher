package com.avesdrop.suite.core.opened

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.SuiteTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val EXTRA_PATHS = "com.avesdrop.suite.opened.PATHS"
private const val EXTRA_TEMPORARY = "com.avesdrop.suite.opened.TEMPORARY"
private const val COPIES_DIR = "shared"
private const val COPIES_KEEP_MS = 3L * 24 * 60 * 60 * 1000

/** Where the temporary copies of files sent by other apps live. */
object OpenedCopies {

    private fun root(context: Context) = File(context.cacheDir, COPIES_DIR)

    /** A fresh folder for one request. Folders left behind by windows that were swiped away are cleared here. */
    fun newFolder(context: Context): File {
        val old = System.currentTimeMillis() - COPIES_KEEP_MS
        root(context).listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        return File(root(context), java.util.UUID.randomUUID().toString()).apply { mkdirs() }
    }

    /** Removes the folders holding [files]; anything outside the copies folder is left alone. */
    fun discard(context: Context, files: List<File>) {
        files.mapNotNull { it.parentFile }.distinct()
            .filter { it.parentFile == root(context) }
            .forEach { it.deleteRecursively() }
    }
}

/**
 * Shows [activity] with [files] in a window of its own, which leaves Recents when it is closed and leaves the
 * suite's other windows as they were. [temporary] files are copies that are discarded with the window.
 */
fun Context.startOpened(activity: Class<out Activity>, files: List<File>, temporary: Boolean) {
    startActivity(
        Intent(this, activity)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putStringArrayListExtra(EXTRA_PATHS, ArrayList(files.map { it.path }))
            .putExtra(EXTRA_TEMPORARY, temporary),
    )
}

/** The base of the temporary windows that show files sent from other apps. */
abstract class OpenedActivity : ComponentActivity() {

    private var files = emptyList<File>()
    private var temporary = false

    @Composable
    protected abstract fun Content(files: List<File>, temporary: Boolean, close: () -> Unit)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        files = intent.getStringArrayListExtra(EXTRA_PATHS).orEmpty().map { File(it) }.filter { it.isFile }
        temporary = intent.getBooleanExtra(EXTRA_TEMPORARY, false)
        if (files.isEmpty()) {
            finishAndRemoveTask()
            return
        }
        setContent {
            SuiteTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column {
                        val bar = temporary
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .then(if (bar) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier),
                        ) { Content(files, temporary) { finishAndRemoveTask() } }
                        if (bar) SaveBar(files)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && temporary) OpenedCopies.discard(this, files)
    }
}

/** Blocking. Puts a copy of [file] in Downloads, under a name that isn't taken. */
private fun saveToDownloads(context: Context, file: File): Boolean {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.name)
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?.let { put(MediaStore.Downloads.MIME_TYPE, it) }
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val target = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
        ?: return false
    return runCatching {
        resolver.openOutputStream(target)!!.use { output -> file.inputStream().use { it.copyTo(output) } }
        resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }.onFailure { runCatching { resolver.delete(target, null, null) } }.isSuccess
}

@Composable
private fun SaveBar(files: List<File>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    Surface(tonalElevation = 6.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Temporary copy", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(
                enabled = !saving,
                onClick = {
                    saving = true
                    val app = context.applicationContext
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) { files.count { it.isFile && saveToDownloads(app, it) } }
                        val text = if (saved == files.size) "Saved to Downloads" else "Saved $saved of ${files.size}"
                        Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
                        saving = false
                    }
                },
            ) { Text(if (files.size > 1) "Save all (${files.size})" else "Save to Downloads") }
        }
    }
}
