package com.avesdrop.suite.core.media

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Asks Android to index [folders] of shared storage again (Environment.DIRECTORY_* names), so files added by other
 * means show up. Gives up waiting after a while; the scan itself carries on.
 */
suspend fun rescanFolders(context: Context, vararg folders: String) {
    @Suppress("DEPRECATION")
    val paths = folders.map { Environment.getExternalStoragePublicDirectory(it) }.filter(File::isDirectory).map { it.path }
    if (paths.isEmpty()) return
    withTimeoutOrNull(10_000) {
        suspendCancellableCoroutine { continuation ->
            val left = AtomicInteger(paths.size)
            MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null) { _, _ ->
                if (left.decrementAndGet() == 0 && continuation.isActive) continuation.resume(Unit)
            }
        }
    }
}
