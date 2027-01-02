package com.avesdrop.suite.feature.documents

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Passwords typed this session, so switching tabs doesn't ask again. In memory only, never written anywhere. */
internal object PdfPasswords {
    private val known = HashMap<String, String>()

    operator fun get(path: String): String? = known[path]
    operator fun set(path: String, password: String) {
        known[path] = password
    }

    fun forget() = known.clear()
}

/** Writes password-free or password-protected copies of a PDF (PdfBox-Android). The original is never changed. */
internal object PdfSecurity {

    /** Saves a copy anyone can open, using the [password] that opens [source]. */
    suspend fun unlockedCopy(context: Context, source: File, password: String): File =
        copy(context, source, password, "unlocked") { it.setAllSecurityToBeRemoved(true) }

    /** Saves a copy that asks for [newPassword] (AES-256). [password] opens [source], empty if it has none. */
    suspend fun protectedCopy(context: Context, source: File, password: String, newPassword: String): File =
        copy(context, source, password, "protected") { document ->
            val policy = StandardProtectionPolicy(newPassword, newPassword, AccessPermission())
            policy.setEncryptionKeyLength(256)
            policy.setPreferAES(true)
            document.protect(policy)
        }

    private suspend fun copy(
        context: Context,
        source: File,
        password: String,
        tag: String,
        change: (PDDocument) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        PDFBoxResourceLoader.init(context.applicationContext)
        val folder = saveFolder(context, source)
        var target = File(folder, "${source.nameWithoutExtension} ($tag).pdf")
        var number = 2
        while (target.exists()) target = File(folder, "${source.nameWithoutExtension} ($tag ${number++}).pdf")
        val part = File.createTempFile(".pdf", ".part", folder)
        try {
            // Large documents spill to a temporary file instead of filling memory.
            val memory = MemoryUsageSetting.setupMixed(32L * 1024 * 1024).setTempDir(context.cacheDir)
            PDDocument.load(source, password, memory).use { document ->
                change(document)
                document.save(part)
            }
            if (!part.renameTo(target)) throw IOException("Couldn't save ${target.name}")
        } finally {
            part.delete()
        }
        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.path), null, null)
        target
    }

    /** Beside the original; Downloads for a temporary copy of a file another app sent. */
    private fun saveFolder(context: Context, source: File): File {
        val parent = source.parentFile
        val temporary = source.path.startsWith(context.cacheDir.path)
        if (parent != null && !temporary && parent.canWrite()) return parent
        return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
    }
}
