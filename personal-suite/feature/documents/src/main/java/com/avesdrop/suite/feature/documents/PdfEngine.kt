package com.avesdrop.suite.feature.documents

import android.graphics.pdf.PdfRenderer
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.util.LruCache
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfTextPage
import io.legere.pdfiumandroid.PdfiumCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/** How opening a PDF went. */
internal sealed interface PdfOpening {
    data class Ready(val engine: PdfEngine) : PdfOpening
    data class Locked(val wrong: Boolean) : PdfOpening
    data object Failed : PdfOpening
}

/** A match of the search text: [length] characters from character index [start] on [page]. */
internal data class Hit(val page: Int, val start: Int, val length: Int)

/** Page width and height in PDF points. */
internal data class PageSize(val width: Float, val height: Float)

/** Rendered pages, shared by all open documents. Bitmaps are never recycled by hand: a page may still be drawing one. */
internal object PageBitmaps {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

/**
 * One open PDF (PDFium through io.legere:pdfiumandroid). Every call runs on one background thread, and the
 * few pages in use stay open (with their text) so dragging a selection is cheap. Call [close] when done.
 */
internal class PdfEngine private constructor(
    private val document: PdfDocument,
    private val descriptor: ParcelFileDescriptor,
    val sizes: List<PageSize>,
    val id: String,
) : Closeable {

    val pageCount: Int get() = sizes.size

    private val executor = Executors.newSingleThreadExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()

    @Volatile
    private var closed = false

    private class OpenPage(val page: PdfPage, val text: PdfTextPage) : Closeable {
        override fun close() {
            runCatching { text.close() }
            runCatching { page.close() }
        }
    }

    private val open = object : LinkedHashMap<Int, OpenPage>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, OpenPage>): Boolean {
            if (size <= 6) return false
            eldest.value.close()
            return true
        }
    }
    private val texts = HashMap<Int, String>()

    private fun obtain(index: Int): OpenPage {
        open[index]?.let { return it }
        val page = document.openPage(index) ?: error("page $index")
        val opened = OpenPage(page, page.openTextPage())
        open[index] = opened
        return opened
    }

    /** The page drawn into a [width] x [height] bitmap. */
    suspend fun render(index: Int, width: Int, height: Int): Bitmap? = onThread {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        obtain(index).page.renderPageBitmap(bitmap, 0, 0, width, height, false)
        bitmap
    }

    /** All the text of a page (cached). Character index n of the text is character n for the other calls. */
    suspend fun pageText(index: Int): String = onThread { textOf(index) } ?: ""

    private fun textOf(index: Int): String = texts.getOrPut(index) {
        val text = obtain(index).text
        val count = text.textPageCountChars()
        if (count <= 0) "" else text.textPageGetText(0, count).orEmpty()
    }

    /** Index of the character under a touch at ([x], [y]) in a page drawn [width] x [height]; -1 if none. */
    suspend fun charAt(index: Int, x: Int, y: Int, width: Int, height: Int): Int = onThread {
        val opened = obtain(index)
        val point = opened.page.mapDeviceCoordsToPage(0, 0, width, height, 0, x, y)
        opened.text.textPageGetCharIndexAtPos(point.x.toDouble(), point.y.toDouble(), 8.0, 8.0)
    } ?: -1

    /** The first and last character of the word around [char]. */
    suspend fun wordAround(index: Int, char: Int): Pair<Int, Int> = onThread {
        val text = textOf(index)
        var start = char.coerceIn(0, max(0, text.lastIndex))
        var end = start
        if (text.isNotEmpty() && !text[start].isWhitespace()) {
            while (start > 0 && !text[start - 1].isWhitespace()) start--
            while (end < text.lastIndex && !text[end + 1].isWhitespace()) end++
        }
        start to end
    } ?: (char to char)

    suspend fun substring(index: Int, start: Int, length: Int): String = onThread {
        obtain(index).text.textPageGetText(start, length).orEmpty()
    } ?: ""

    /** Rectangles (in a page drawn [width] x [height] pixels) covering [length] characters from [start], one per line. */
    suspend fun rects(index: Int, start: Int, length: Int, width: Int, height: Int): List<RectF> = onThread {
        val opened = obtain(index)
        val lines = mutableListOf<RectF>()
        var current: RectF? = null
        for (char in start until start + length) {
            val box = opened.text.textPageGetCharBox(char) ?: continue
            if (box.width() == 0f && box.height() == 0f) continue
            val device = opened.page.mapRectToDevice(0, 0, width, height, 0, box)
            val rect = RectF(
                min(device.left, device.right).toFloat(), min(device.top, device.bottom).toFloat(),
                max(device.left, device.right).toFloat(), max(device.top, device.bottom).toFloat(),
            )
            val line = current
            val sameLine = line != null &&
                min(line.bottom, rect.bottom) - max(line.top, rect.top) > 0.5f * min(line.height(), rect.height()) &&
                rect.left - line.right < line.height()
            if (sameLine) {
                line!!.union(rect)
            } else {
                current = rect
                lines += rect
            }
        }
        lines
    } ?: emptyList()

    /** Every match of [query] (ignoring case) in the whole document. [onProgress] gets the page being searched. */
    suspend fun search(query: String, onProgress: (Int) -> Unit): List<Hit> = withContext(dispatcher) {
        val hits = mutableListOf<Hit>()
        if (query.isBlank() || closed) return@withContext hits
        for (index in 0 until pageCount) {
            coroutineContext.ensureActive()
            if (index % 10 == 0) onProgress(index)
            val text = texts[index] ?: run {
                // Searching must not push the pages being viewed out of the open-page list.
                val loaded = document.openPage(index)?.use { page ->
                    page.openTextPage().use { t ->
                        val count = t.textPageCountChars()
                        if (count <= 0) "" else t.textPageGetText(0, count).orEmpty()
                    }
                }.orEmpty()
                texts[index] = loaded
                loaded
            }
            var from = 0
            while (true) {
                val at = text.indexOf(query, from, ignoreCase = true)
                if (at < 0) break
                hits += Hit(index, at, query.length)
                from = at + max(1, query.length)
            }
        }
        hits
    }

    private suspend fun <T> onThread(block: () -> T): T? = withContext(dispatcher) {
        if (closed) null else block()
    }

    override fun close() {
        if (closed) return
        closed = true
        executor.execute {
            open.values.forEach { it.close() }
            open.clear()
            runCatching { document.close() }
            runCatching { descriptor.close() }
        }
        executor.shutdown()
    }

    companion object {
        /** Opens [file], with [password] when it needs one. */
        suspend fun open(context: Context, file: File, password: String? = null): PdfOpening = withContext(Dispatchers.IO) {
            var descriptor: ParcelFileDescriptor? = null
            try {
                descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val document = PdfiumCore(context.applicationContext).newDocument(descriptor, password)
                val count = document.getPageCount()
                if (count <= 0) {
                    document.close()
                    descriptor.close()
                    return@withContext PdfOpening.Failed
                }
                var fallback = PageSize(612f, 792f)
                val sizes = (0 until count).map { i ->
                    document.openPage(i)?.use { page ->
                        PageSize(page.getPageWidthPoint().toFloat(), page.getPageHeightPoint().toFloat())
                            .takeIf { it.width > 0 && it.height > 0 }
                    }?.also { fallback = it } ?: fallback
                }
                PdfOpening.Ready(PdfEngine(document, descriptor, sizes, "${file.path}:${file.lastModified()}"))
            } catch (e: CancellationException) {
                runCatching { descriptor?.close() }
                throw e
            } catch (e: Exception) {
                runCatching { descriptor?.close() }
                if (needsPassword(file)) PdfOpening.Locked(wrong = password != null) else PdfOpening.Failed
            }
        }

        /** Android's own reader throws SecurityException for a document that is locked, and only then. */
        private fun needsPassword(file: File): Boolean = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { PdfRenderer(it).close() }
            false
        } catch (e: SecurityException) {
            true
        } catch (e: Exception) {
            false
        }
    }
}
