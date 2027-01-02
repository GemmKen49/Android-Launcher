package com.avesdrop.suite.feature.files

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Archive work (extract, create, add or remove a password, open one entry). It runs on an app-wide scope, so leaving
 * the screen does not cut it short, one job at a time. Entry names are checked so a crafted archive can't write
 * outside the target folder, and existing files are never overwritten.
 */
internal object ArchiveJobs {
    /** [total] 0 = not known. With [percent], [done] is a percentage of one file. */
    data class Progress(
        val title: String,
        val label: String,
        val done: Int = 0,
        val total: Int = 0,
        val percent: Boolean = false,
    )

    private const val VIEW_DIR = ARCHIVE_VIEW_DIR
    private const val VIEW_KEEP_MS = 24 * 60 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    val progress = MutableStateFlow<Progress?>(null)

    /** A file taken out of an archive for viewing, waiting for the screen to open it. */
    val opened = MutableStateFlow<File?>(null)

    fun cancel() {
        job?.cancel()
    }

    /** [block] returns what to tell the user when it is done (or null), and adds what it wrote to the list. */
    private fun start(
        context: Context,
        title: String,
        label: String,
        failure: String,
        block: suspend CoroutineScope.(Ticker, MutableList<File>) -> String?,
    ) {
        val app = context.applicationContext
        if (job?.isActive == true) {
            toast(app, "Another archive job is still running")
            return
        }
        progress.value = Progress(title, label)
        job = scope.launch {
            val written = mutableListOf<File>()
            try {
                block(Ticker { ensureActive() }, written)?.let { toast(app, it) }
            } catch (e: Exception) {
                // Some libraries wrap the cancellation in errors of their own.
                val message = when {
                    !isActive || e is CancellationException -> "Cancelled"
                    e is PasswordException -> e.message.orEmpty()
                    else -> listOfNotNull(failure, e.message).joinToString(": ")
                }
                toast(app, message)
            } catch (e: OutOfMemoryError) {
                toast(app, "Not enough memory for this archive")
            } finally {
                progress.value = null
                val paths = written.filterNot { it.path.startsWith(app.cacheDir.path) }.take(300).map { it.path }
                if (paths.isNotEmpty()) MediaScannerConnection.scanFile(app, paths.toTypedArray(), null, null)
                FileOps.changes.value++
            }
        }
    }

    /** [names] empty = everything; otherwise those entries, and everything below any folder in the list. */
    fun extract(context: Context, archive: File, password: CharArray?, names: List<String>, destination: File) {
        start(context, "Extracting", archive.name, "Couldn't extract") { ticker, written ->
            fun wanted(name: String) = names.isEmpty() || names.any { name == it || it.endsWith("/") && name.startsWith(it) }
            val total = ArchiveEngine.list(archive, password, ticker).entries.count { wanted(it.name) }
            destination.mkdirs()
            if (!destination.isDirectory) throw IOException("can't create the folder")
            val base = destination.canonicalPath + File.separator
            var done = 0
            var failures = 0
            ArchiveEngine.forEach(archive, password, ticker) { entry, write ->
                if (!wanted(entry.name)) return@forEach
                progress.value = Progress("Extracting", entry.name, done, total)
                val target = File(destination, entry.name)
                val inside = (target.canonicalPath + if (entry.isDirectory) File.separator else "").startsWith(base)
                if (!inside) {
                    failures++
                } else if (entry.isDirectory) {
                    if (target.mkdirs()) written += target
                } else {
                    var out: File? = null
                    try {
                        target.parentFile?.mkdirs()
                        val file = uniqueFile(target)
                        out = file
                        file.outputStream().use(write)
                        if (entry.modified > 0) file.setLastModified(entry.modified)
                        written += file
                    } catch (e: Exception) {
                        out?.delete()
                        if (!isActive || e is CancellationException || e is PasswordException) throw e
                        failures++
                    }
                }
                done++
            }
            if (failures == 0) "Extracted $done items" else "Extracted ${done - failures} items, $failures failed"
        }
    }

    fun create(context: Context, sources: List<File>, target: File, output: ArchiveOutput, password: CharArray?) {
        start(context, "Archiving", target.name, "Couldn't make the archive") { ticker, written ->
            val count = ArchiveEngine.create(sources, target, output, password, ticker) { name, done, total ->
                progress.value = Progress("Archiving", name, done, total)
            }
            written += target
            "${target.name}: $count items"
        }
    }

    fun repack(
        context: Context,
        source: File,
        sourcePassword: CharArray?,
        target: File,
        output: ArchiveOutput,
        password: CharArray?,
    ) {
        val title = if (password == null) "Removing password" else "Encrypting"
        start(context, title, source.name, "Couldn't make the archive") { ticker, written ->
            ArchiveEngine.repack(source, sourcePassword, target, output, password, ticker) { name, done, total ->
                progress.value = Progress(title, name, done, total)
            }
            written += target
            "Saved ${target.name}. The original is kept."
        }
    }

    /** Writes "name.ext.aes" beside each file. The originals are kept. */
    fun encrypt(context: Context, files: List<File>, password: CharArray) {
        start(context, "Encrypting", files.first().name, "Couldn't encrypt") { ticker, written ->
            try {
                files.forEach { file ->
                    val target = uniqueFile(File(file.parentFile, "${file.name}.aes"))
                    val report = byteProgress("Encrypting", file, ticker)
                    writeThrough(target) { out ->
                        file.inputStream().buffered().use { AesCrypt.encrypt(it, out, password, onBytes = report) }
                    }
                    written += target
                }
            } finally {
                password.fill('\u0000')
            }
            if (files.size == 1) "Saved ${written.first().name}. The original is kept."
            else "Encrypted ${files.size} files. The originals are kept."
        }
    }

    /** [choice] Automatic reads each file to find out how it was encrypted. The encrypted files are kept. */
    fun decrypt(context: Context, files: List<File>, password: CharArray, choice: CipherChoice) {
        start(context, "Decrypting", files.first().name, "Couldn't decrypt") { ticker, written ->
            try {
                files.forEach { file ->
                    progress.value = Progress("Decrypting", file.name)
                    val found = when (choice) {
                        CipherChoice.Automatic -> detectEncryption(file, ticker)
                        CipherChoice.AesCrypt -> Detected.AesCryptFile
                        CipherChoice.Zip -> Detected.PasswordArchive(ArchiveType.Zip, "ZIP")
                    }
                    written += when (found) {
                        Detected.AesCryptFile -> {
                            val target = uniqueFile(File(file.parentFile, decryptedName(file)))
                            val report = byteProgress("Decrypting", file, ticker)
                            writeThrough(target) { out ->
                                file.inputStream().buffered().use { AesCrypt.decrypt(it, out, password, report) }
                            }
                            target
                        }
                        is Detected.PasswordArchive -> unpack(file, found.type, password, ticker)
                        Detected.Unknown -> throw IOException("${file.name} isn't an encrypted file this app knows")
                    }
                }
            } finally {
                password.fill('\u0000')
            }
            if (files.size == 1) "Saved ${written.first().name}" else "Decrypted ${files.size} files"
        }
    }

    private fun byteProgress(title: String, file: File, ticker: Ticker): (Long) -> Unit {
        val length = file.length().coerceAtLeast(1)
        var shown = -1
        return { bytes ->
            ticker.tick()
            val percent = (bytes * 100 / length).toInt().coerceIn(0, 100)
            if (percent > shown) {
                shown = percent
                progress.value = Progress(title, file.name, percent, 100, percent = true)
            }
        }
    }

    /** Fills a ".part" file first, so a wrong password, a damaged file or Cancel leaves nothing behind. */
    private fun writeThrough(target: File, fill: (OutputStream) -> Unit) {
        val part = File.createTempFile(".archive", ".part", target.parentFile)
        try {
            part.outputStream().buffered().use(fill)
            if (!part.renameTo(target)) throw IOException("Couldn't save ${target.name}")
        } finally {
            part.delete()
        }
    }

    /**
     * A password archive holding one file gives that file back; anything more goes into a folder of the archive's
     * name. Everything is unpacked out of sight and moved into place only when all of it came out.
     */
    private fun unpack(archive: File, type: ArchiveType, password: CharArray, ticker: Ticker): File {
        val parent = archive.parentFile ?: throw IOException("no folder to save into")
        val entries = ArchiveEngine.list(archive, password, ticker, type).entries
        val single = entries.singleOrNull()?.takeIf { !it.isDirectory && '/' !in it.name && it.name != ".." && it.name != "." }
        val staging = File(parent, ".archive-${System.nanoTime()}.part")
        if (!staging.mkdir()) throw IOException("can't write to this folder")
        try {
            val base = staging.canonicalPath + File.separator
            var done = 0
            ArchiveEngine.forEach(archive, password, ticker, type = type) { entry, write ->
                progress.value = Progress("Decrypting", entry.name, done++, entries.size)
                val out = File(staging, entry.name)
                if (!(out.canonicalPath + if (entry.isDirectory) File.separator else "").startsWith(base)) {
                    throw IOException("the archive has an unsafe file name")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    val file = uniqueFile(out)
                    file.outputStream().use(write)
                    if (entry.modified > 0) file.setLastModified(entry.modified)
                }
            }
            val target = if (single != null) {
                uniqueFile(File(parent, single.name))
            } else {
                val name = ArchiveType.baseName(archive.name)
                uniqueArchive(parent, if (name == archive.name) "$name (decrypted)" else name, "")
            }
            val source = if (single != null) File(staging, single.name) else staging
            if (!source.renameTo(target)) throw IOException("Couldn't save ${target.name}")
            return target
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Takes one file out of an unencrypted archive into the app's cache, read-only, and hands it to [opened].
     * Copies older than a day are cleared here.
     */
    fun view(context: Context, archive: File, entryName: String) {
        val root = File(context.applicationContext.cacheDir, VIEW_DIR)
        start(context, "Opening", entryName.substringAfterLast('/'), "Couldn't open it") { ticker, _ ->
            val old = System.currentTimeMillis() - VIEW_KEEP_MS
            root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }

            val key = "${archive.path}|${archive.lastModified()}|${archive.length()}|$entryName".hashCode()
            val folder = File(root, Integer.toHexString(key))
            val name = entryName.substringAfterLast('/').takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file"
            val target = File(folder, name)
            if (!target.isFile) {
                folder.mkdirs()
                val part = File(folder, "$name.part")
                var found = false
                try {
                    ArchiveEngine.forEach(archive, null, ticker) { entry, write ->
                        if (!found && !entry.isDirectory && entry.name == entryName) {
                            found = true
                            part.outputStream().use(write)
                        }
                    }
                    if (!found || !part.renameTo(target)) throw IOException("the file couldn't be read")
                } finally {
                    part.delete()
                }
                target.setWritable(false)
            }
            folder.setLastModified(System.currentTimeMillis())
            opened.value = target
            null
        }
    }

    private fun toast(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}

/** A file that does not exist yet next to [target]: "name.ext", then "name (1).ext", … */
private fun uniqueFile(target: File): File {
    if (!target.exists()) return target
    var n = 1
    while (true) {
        val name = if (target.extension.isEmpty()) "${target.name} ($n)" else "${target.nameWithoutExtension} ($n).${target.extension}"
        val candidate = File(target.parentFile, name)
        if (!candidate.exists()) return candidate
        n++
    }
}

/** The same for names with a two-part ending such as ".tar.gz": the number goes before all of it. */
internal fun uniqueArchive(folder: File, name: String, suffix: String): File {
    var candidate = File(folder, name + suffix)
    var n = 1
    while (candidate.exists()) candidate = File(folder, "$name (${n++})$suffix")
    return candidate
}
