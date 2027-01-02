package com.avesdrop.suite.feature.files

import com.github.junrar.Archive
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Date

/*
 * Reading and writing archives, with no Android in it. Everything here blocks; [Ticker] is called between chunks so
 * that a long job can be cancelled (it throws).
 */

internal enum class ArchiveType(val suffixes: List<String>) {
    Zip(listOf(".zip", ".jar", ".cbz")),
    SevenZ(listOf(".7z", ".cb7")),
    Rar(listOf(".rar", ".cbr")),
    TarGz(listOf(".tar.gz", ".tgz")),
    TarBz2(listOf(".tar.bz2", ".tbz2", ".tbz")),
    TarXz(listOf(".tar.xz", ".txz")),
    Tar(listOf(".tar", ".cbt")),

    // A single compressed file. Listed after the tar kinds, whose names end the same way.
    Gz(listOf(".gz")),
    Bz2(listOf(".bz2")),
    Xz(listOf(".xz"));

    companion object {
        fun of(name: String): ArchiveType? = entries.firstOrNull { type -> type.suffixes.any { name.endsWith(it, ignoreCase = true) } }

        /** The name without the archive ending: "a.tar.gz" gives "a". */
        fun baseName(name: String): String {
            val suffix = of(name)?.suffixes?.first { name.endsWith(it, ignoreCase = true) } ?: return name
            return name.dropLast(suffix.length).ifEmpty { "archive" }
        }
    }
}

/** What archives can be made as. Only ZIP and 7z can take a password. */
internal enum class ArchiveOutput(val label: String, val suffix: String, val canEncrypt: Boolean) {
    Zip("ZIP", ".zip", true),
    SevenZ("7Z", ".7z", true),
    TarGz("TAR.GZ", ".tar.gz", false),
}

/** [name] is the path inside the archive with "/" between parts; folders end with "/". [size] is -1 if unknown. */
internal data class ArcEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val encrypted: Boolean = false,
)

internal data class ArcListing(val entries: List<ArcEntry>, val encrypted: Boolean)

/** The archive needs a password and none was given, or the one given is wrong. */
internal class PasswordException(val wrong: Boolean) : IOException(if (wrong) "Wrong password" else "Password needed")

internal fun interface Ticker {
    fun tick()
}

private const val CHUNK = 64 * 1024

/** 7z files built with huge dictionaries would otherwise run a phone out of memory. */
private const val SEVEN_Z_MEMORY_KIB = 192 * 1024

private fun InputStream.pump(out: OutputStream, ticker: Ticker) {
    val buffer = ByteArray(CHUNK)
    while (true) {
        ticker.tick()
        val read = read(buffer)
        if (read < 0) return
        out.write(buffer, 0, read)
    }
}

private fun cleanName(raw: String, isDirectory: Boolean): String {
    var name = raw.replace('\\', '/')
    while (name.startsWith("/") || name.startsWith("./")) name = name.removePrefix(if (name.startsWith("/")) "/" else "./")
    name = name.trimEnd('/')
    return if (isDirectory && name.isNotEmpty()) "$name/" else name
}

/** Takes what it is given for one entry: call [write] to get its bytes, or don't, to skip it. */
internal fun interface EntryVisitor {
    fun visit(entry: ArcEntry, write: (OutputStream) -> Unit)
}

internal object ArchiveEngine {

    // ---------------- reading ----------------

    /** With a [password] the password is also checked, so a wrong one fails here and not halfway through a job. */
    fun list(file: File, password: CharArray? = null, ticker: Ticker = Ticker {}, type: ArchiveType? = null): ArcListing {
        val entries = mutableListOf<ArcEntry>()
        forEach(file, password, ticker, listOnly = true, type = type) { entry, _ -> entries += entry }
        val encrypted = entries.any { it.encrypted }
        if (encrypted && password != null) checkPassword(file, password, entries, ticker, type)
        return ArcListing(entries, encrypted)
    }

    /** Reads the smallest encrypted file to the end, which fails on a wrong password. */
    private fun checkPassword(file: File, password: CharArray, entries: List<ArcEntry>, ticker: Ticker, type: ArchiveType?) {
        val sample = entries.filter { it.encrypted && !it.isDirectory }.minByOrNull { it.size } ?: return
        var done = false
        forEach(file, password, ticker, type = type) { entry, write ->
            if (!done && entry.name == sample.name) {
                done = true
                write(object : OutputStream() {
                    override fun write(b: Int) = Unit
                    override fun write(b: ByteArray, off: Int, len: Int) = Unit
                })
            }
        }
    }

    /** Goes through the whole archive once, in its own order (which solid archives need). */
    /** [type] is for a file whose name doesn't say what it is; normally the name decides. */
    fun forEach(
        file: File,
        password: CharArray?,
        ticker: Ticker,
        listOnly: Boolean = false,
        type: ArchiveType? = null,
        visitor: EntryVisitor,
    ) {
        when (type ?: ArchiveType.of(file.name) ?: throw IOException("Not an archive")) {
            ArchiveType.Zip -> zip(file, password, ticker, visitor)
            ArchiveType.SevenZ -> sevenZ(file, password, ticker, visitor)
            ArchiveType.Rar -> rar(file, password, ticker, listOnly, visitor)
            ArchiveType.Tar -> tar(file.inputStream().buffered(), ticker, visitor)
            ArchiveType.TarGz -> tar(GzipCompressorInputStream(file.inputStream().buffered(), true), ticker, visitor)
            ArchiveType.TarBz2 -> tar(BZip2CompressorInputStream(file.inputStream().buffered(), true), ticker, visitor)
            ArchiveType.TarXz -> tar(XZCompressorInputStream(file.inputStream().buffered(), true), ticker, visitor)
            ArchiveType.Gz -> single(file, ticker, visitor) { GzipCompressorInputStream(it, true) }
            ArchiveType.Bz2 -> single(file, ticker, visitor) { BZip2CompressorInputStream(it, true) }
            ArchiveType.Xz -> single(file, ticker, visitor) { XZCompressorInputStream(it, true) }
        }
    }

    private fun zip(file: File, password: CharArray?, ticker: Ticker, visitor: EntryVisitor) {
        net.lingala.zip4j.ZipFile(file, password).use { zip ->
            zip.charset = Charsets.UTF_8
            if (!zip.isValidZipFile) throw IOException("Not a ZIP file")
            for (header in zip.fileHeaders) {
                ticker.tick()
                val name = cleanName(header.fileName, header.isDirectory)
                if (name.isEmpty()) continue
                val entry = ArcEntry(name, header.isDirectory, header.uncompressedSize, header.lastModifiedTimeEpoch, header.isEncrypted)
                visitor.visit(entry) { out ->
                    if (header.isEncrypted && password == null) throw PasswordException(wrong = false)
                    try {
                        zip.getInputStream(header).use { it.pump(out, ticker) }
                    } catch (e: IOException) {
                        // With the old ZIP encryption a wrong password only shows up as damaged data.
                        if (header.isEncrypted) throw PasswordException(wrong = true) else throw e
                    }
                }
            }
        }
    }

    private fun sevenZ(file: File, password: CharArray?, ticker: Ticker, visitor: EntryVisitor) {
        var encryptedEntry = false
        try {
            val builder = SevenZFile.builder().setFile(file).setMaxMemoryLimitKiB(SEVEN_Z_MEMORY_KIB)
            if (password != null) builder.setPassword(password)
            builder.get().use { archive ->
                while (true) {
                    ticker.tick()
                    val next: SevenZArchiveEntry = archive.nextEntry ?: break
                    val name = cleanName(next.name ?: ArchiveType.baseName(file.name), next.isDirectory)
                    if (name.isEmpty()) continue
                    encryptedEntry = next.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true
                    val entry = ArcEntry(
                        name, next.isDirectory, next.size,
                        if (next.hasLastModifiedDate) next.lastModifiedDate.time else 0L, encryptedEntry,
                    )
                    visitor.visit(entry) { out ->
                        if (entry.encrypted && password == null) throw PasswordException(wrong = false)
                        val buffer = ByteArray(CHUNK)
                        while (true) {
                            ticker.tick()
                            val read = archive.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
            }
        } catch (e: PasswordRequiredException) {
            throw PasswordException(wrong = false) // even the file names are encrypted
        } catch (e: PasswordException) {
            throw e
        } catch (e: IOException) {
            // Decrypting with the wrong key shows up as damaged data, in the names or in a file.
            if (password != null && (encryptedEntry || isEncryptedHeader(file))) throw PasswordException(wrong = true)
            throw e
        }
    }

    private fun isEncryptedHeader(file: File): Boolean = try {
        SevenZFile.builder().setFile(file).setMaxMemoryLimitKiB(SEVEN_Z_MEMORY_KIB).get().close()
        false
    } catch (e: PasswordRequiredException) {
        true
    } catch (e: IOException) {
        false
    }

    private fun rar(file: File, password: CharArray?, ticker: Ticker, listOnly: Boolean, visitor: EntryVisitor) {
        var protected = false
        try {
            val opened = if (password == null) Archive(file) else Archive(file, String(password))
            opened.use { archive ->
                val headers = archive.fileHeaders
                // With encrypted file names nothing can even be listed without the password.
                val hiddenNames = archive.isEncrypted
                protected = hiddenNames || headers.any { it.isEncrypted }
                if (hiddenNames && password == null) throw PasswordException(wrong = false)
                if (hiddenNames && headers.isEmpty()) throw PasswordException(wrong = true)
                // In a solid archive each file builds on the ones before it, so skipped ones are still decoded.
                val solid = !listOnly && headers.any { it.isSolid }
                for (header in headers) {
                    ticker.tick()
                    val name = cleanName(header.fileName, header.isDirectory)
                    if (name.isEmpty()) continue
                    val entry = ArcEntry(
                        name, header.isDirectory, header.fullUnpackSize, header.mTime?.time ?: 0L, hiddenNames || header.isEncrypted,
                    )
                    var read = false
                    visitor.visit(entry) { out ->
                        if (entry.encrypted && password == null) throw PasswordException(wrong = false)
                        read = true
                        archive.extractFile(header, TickingStream(out, ticker))
                    }
                    if (solid && !read && !header.isDirectory && (!entry.encrypted || password != null)) {
                        archive.extractFile(header, TickingStream(Nowhere, ticker))
                    }
                }
            }
        } catch (e: PasswordException) {
            throw e
        } catch (e: Exception) {
            // junrar reports a missing or wrong password with several types of its own.
            val kind = generateSequence(e as Throwable?) { it.cause }.joinToString(" ") { it.javaClass.simpleName }
            if ("Password" in kind || (password != null && (protected || rarHidesNames(file)))) {
                throw PasswordException(wrong = password != null)
            }
            throw if (e is IOException) e else IOException("Can't read this RAR file", e)
        }
    }

    private fun rarHidesNames(file: File): Boolean = try {
        Archive(file).use { it.isEncrypted }
    } catch (e: Exception) {
        false
    }

    private object Nowhere : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private class TickingStream(private val out: OutputStream, private val ticker: Ticker) : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) {
            ticker.tick()
            out.write(b, off, len)
        }
    }

    private fun tar(stream: InputStream, ticker: Ticker, visitor: EntryVisitor) {
        TarArchiveInputStream(stream).use { tar ->
            var any = false
            while (true) {
                ticker.tick()
                val next = tar.nextEntry ?: break
                any = true
                // Links and device files are left out.
                if (!next.isDirectory && !next.isFile) continue
                val name = cleanName(next.name, next.isDirectory)
                if (name.isEmpty() || name == ".") continue
                val entry = ArcEntry(name, next.isDirectory, next.size, next.lastModifiedDate?.time ?: 0L)
                visitor.visit(entry) { out -> tar.pump(out, ticker) }
            }
            if (!any && tar.bytesRead == 0L) throw IOException("Empty or damaged TAR file")
        }
    }

    private fun single(file: File, ticker: Ticker, visitor: EntryVisitor, open: (InputStream) -> InputStream) {
        open(file.inputStream().buffered()).use { input ->
            val entry = ArcEntry(ArchiveType.baseName(file.name), false, -1L, file.lastModified())
            visitor.visit(entry) { out -> input.pump(out, ticker) }
        }
    }

    // ---------------- writing ----------------

    private interface Writer : AutoCloseable {
        fun add(name: String, isDirectory: Boolean, size: Long, modified: Long, content: (OutputStream) -> Unit)
    }

    private class ZipWriter(file: File, private val password: CharArray?) : Writer {
        private val zip = ZipOutputStream(file.outputStream().buffered(), password, Charsets.UTF_8)

        override fun add(name: String, isDirectory: Boolean, size: Long, modified: Long, content: (OutputStream) -> Unit) {
            val parameters = ZipParameters()
            parameters.fileNameInZip = name
            parameters.lastModifiedFileTime = if (modified > 0) modified else System.currentTimeMillis()
            if (isDirectory) {
                parameters.compressionMethod = CompressionMethod.STORE
            } else {
                parameters.compressionMethod = CompressionMethod.DEFLATE
                if (password != null) {
                    parameters.isEncryptFiles = true
                    parameters.encryptionMethod = EncryptionMethod.AES
                    parameters.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                }
            }
            zip.putNextEntry(parameters)
            if (!isDirectory) content(zip)
            zip.closeEntry()
        }

        override fun close() = zip.close()
    }

    private class SevenZWriter(file: File, password: CharArray?) : Writer {
        private val archive = if (password == null) SevenZOutputFile(file) else SevenZOutputFile(file, password)

        override fun add(name: String, isDirectory: Boolean, size: Long, modified: Long, content: (OutputStream) -> Unit) {
            val entry = SevenZArchiveEntry()
            entry.name = name.trimEnd('/')
            entry.isDirectory = isDirectory
            if (modified > 0) entry.lastModifiedDate = Date(modified)
            archive.putArchiveEntry(entry)
            if (!isDirectory) {
                content(object : OutputStream() {
                    override fun write(b: Int) = archive.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = archive.write(b, off, len)
                })
            }
            archive.closeArchiveEntry()
        }

        override fun close() = archive.close()
    }

    private class TarGzWriter(file: File) : Writer {
        private val tar = TarArchiveOutputStream(GzipCompressorOutputStream(file.outputStream().buffered()), "UTF-8").apply {
            setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        }

        override fun add(name: String, isDirectory: Boolean, size: Long, modified: Long, content: (OutputStream) -> Unit) {
            val entry = TarArchiveEntry(name) // a trailing "/" makes it a folder
            if (!isDirectory) entry.size = size
            if (modified > 0) entry.setModTime(modified)
            tar.putArchiveEntry(entry)
            if (!isDirectory) content(tar)
            tar.closeArchiveEntry()
        }

        override fun close() = tar.close()
    }

    /** Writes through a ".part" file, so a failed or cancelled job leaves nothing behind. */
    private fun writeArchive(target: File, output: ArchiveOutput, password: CharArray?, fill: (Writer) -> Unit) {
        require(password == null || output.canEncrypt) { "${output.label} can't be encrypted" }
        if (target.exists()) throw IOException("${target.name} already exists")
        val part = File.createTempFile(".archive", ".part", target.parentFile)
        try {
            val writer = when (output) {
                ArchiveOutput.Zip -> ZipWriter(part, password)
                ArchiveOutput.SevenZ -> SevenZWriter(part, password)
                ArchiveOutput.TarGz -> TarGzWriter(part)
            }
            writer.use(fill)
            if (!part.renameTo(target)) throw IOException("Couldn't save ${target.name}")
        } finally {
            part.delete()
        }
    }

    private fun isLink(file: File) = Files.isSymbolicLink(file.toPath())

    /** Packs [sources] (files and folders, with everything in them). Links are not followed. */
    fun create(
        sources: List<File>,
        target: File,
        output: ArchiveOutput,
        password: CharArray?,
        ticker: Ticker,
        onItem: (name: String, done: Int, total: Int) -> Unit,
    ): Int {
        val items = mutableListOf<Pair<String, File>>()
        fun collect(file: File, name: String) {
            ticker.tick()
            if (isLink(file) || file.name.startsWith(".archive") && file.name.endsWith(".part")) return
            if (file.isDirectory) {
                items += "$name/" to file
                val children = file.listFiles() ?: throw IOException("Can't read ${file.name}")
                children.sortedBy { it.name }.forEach { collect(it, "$name/${it.name}") }
            } else {
                items += name to file
            }
        }
        sources.forEach { collect(it, it.name) }

        writeArchive(target, output, password) { writer ->
            items.forEachIndexed { index, (name, file) ->
                ticker.tick()
                onItem(name, index, items.size)
                val directory = name.endsWith("/")
                writer.add(name, directory, if (directory) 0L else file.length(), file.lastModified()) { out ->
                    file.inputStream().use { it.pump(out, ticker) }
                }
            }
        }
        return items.size
    }

    /**
     * Copies the contents of [source] into a new archive, straight from one to the other: this is how a password is
     * added or removed without unpacked files ever being written to storage. The source is left as it is.
     */
    fun repack(
        source: File,
        sourcePassword: CharArray?,
        target: File,
        output: ArchiveOutput,
        password: CharArray?,
        ticker: Ticker,
        onItem: (name: String, done: Int, total: Int) -> Unit,
    ) {
        require(output != ArchiveOutput.TarGz) { "TAR needs sizes in advance" }
        val total = list(source, sourcePassword, ticker).entries.size
        writeArchive(target, output, password) { writer ->
            var done = 0
            forEach(source, sourcePassword, ticker) { entry, write ->
                onItem(entry.name, done++, total)
                writer.add(entry.name, entry.isDirectory, entry.size, entry.modified, write)
            }
        }
    }
}
