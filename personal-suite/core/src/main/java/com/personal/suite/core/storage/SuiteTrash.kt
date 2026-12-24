package com.personal.suite.core.storage

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.util.UUID

/**
 * The suite's recoverable trashcan, shared by Files and Gallery. A trashed item lives in
 * `<volume>/.SuiteTrash/<id>` with its original path and time in `<id>.meta`; the Files > Trashcan page restores it.
 */
object SuiteTrash {
    const val DIR = ".SuiteTrash"

    /** The volume root (internal storage, SD card, ...) that holds [file], or null. */
    @Suppress("DEPRECATION")
    fun volumeRootOf(context: Context, file: File): File? {
        val manager = context.getSystemService(StorageManager::class.java) ?: return null
        val volume = manager.getStorageVolume(file) ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            volume.directory
        } else if (volume.isPrimary) {
            Environment.getExternalStorageDirectory()
        } else {
            null
        }
    }

    /** Moves [file] into the trash of [volumeRoot]. Blocking: call off the main thread. */
    fun move(file: File, volumeRoot: File): Boolean {
        val dir = File(volumeRoot, DIR)
        if (file.path == dir.path || file.path.startsWith(dir.path + "/")) return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        runCatching { File(dir, ".nomedia").let { if (!it.exists()) it.createNewFile() } }
        val id = UUID.randomUUID().toString()
        val meta = File(dir, "$id.meta")
        meta.writeText("${file.path}\n${System.currentTimeMillis()}\n${file.name}")
        val target = File(dir, id)
        val moved = file.renameTo(target) ||
            runCatching { file.copyRecursively(target, overwrite = false) && file.deleteRecursively() }.getOrDefault(false)
        if (!moved) meta.delete()
        return moved
    }

    /** Same, finding the volume itself. Blocking: call off the main thread. */
    fun trash(context: Context, file: File): Boolean {
        val root = volumeRootOf(context, file) ?: return false
        return move(file, root)
    }
}
