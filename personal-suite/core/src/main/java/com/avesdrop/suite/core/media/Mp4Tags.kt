package com.avesdrop.suite.core.media

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The tags of MP4, M4A and MOV files. They live in the "moov" box. The sound and pictures are never moved, as the file
 * points at them by position: a moov that has grown goes to the end of the file and leaves blank space behind.
 */
internal object Mp4Tags {
    private const val MAX_MOOV = 64 * 1024 * 1024
    private const val EPOCH_1904 = 2_082_844_800L // seconds from 1904 to 1970
    private const val UTF8 = 1
    private const val JPEG = 13
    private const val PNG = 14

    /** A box of the file: [header] bytes of size and type, [size] in all. */
    private class Top(val type: String, val at: Long, val size: Long, val header: Int, val toEnd: Boolean)

    /** A box inside moov, held in memory. */
    private class Box(val type: String, var body: ByteArray)

    private fun uint(data: ByteArray, at: Int): Long =
        (0..3).fold(0L) { total, i -> (total shl 8) or (data[at + i].toLong() and 0xFF) }

    private fun long(data: ByteArray, at: Int): Long = (uint(data, at) shl 32) or uint(data, at + 4)

    private fun bytes(value: Long, count: Int) = ByteArray(count) { (value ushr (8 * (count - 1 - it))).toByte() }

    private fun latin(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    private fun scan(file: RandomAccessFile): List<Top> {
        val boxes = ArrayList<Top>()
        val end = file.length()
        var at = 0L
        while (at + 8 <= end) {
            val head = file.bytesAt(at, 8)
            var size = uint(head, 0)
            var header = 8
            val toEnd = size == 0L
            if (size == 1L) {
                size = long(file.bytesAt(at + 8, 8), 0)
                header = 16
            } else if (toEnd) {
                size = end - at
            }
            tagCheck(size >= header && size <= end - at) { "This file is damaged or incomplete" }
            boxes += Top(String(head, 4, 4, Charsets.ISO_8859_1), at, size, header, toEnd)
            at += size
        }
        tagCheck(at == end) { "This file has something unreadable at its end" }
        return boxes
    }

    /** The boxes inside [data] from [from] on. Trailing zeros, which some programs leave, are ignored. */
    private fun children(data: ByteArray, from: Int = 0): MutableList<Box> {
        val boxes = ArrayList<Box>()
        var at = from
        while (at + 8 <= data.size) {
            var size = uint(data, at)
            var header = 8
            if (size == 1L && at + 16 <= data.size) {
                size = long(data, at + 8)
                header = 16
            } else if (size == 0L) {
                if ((at until data.size).all { data[it] == 0.toByte() }) break
                size = (data.size - at).toLong()
            }
            tagCheck(size >= header && size <= data.size - at) { "This file's information is damaged" }
            boxes += Box(String(data, at + 4, 4, Charsets.ISO_8859_1), data.copyOfRange(at + header, at + size.toInt()))
            at += size.toInt()
        }
        return boxes
    }

    private fun box(type: String, body: ByteArray): ByteArray = bytes(body.size + 8L, 4) + latin(type) + body

    private fun join(boxes: List<Box>): ByteArray {
        val out = ByteArrayOutputStream()
        boxes.forEach { out.write(box(it.type, it.body)) }
        return out.toByteArray()
    }

    /** A "meta" box starts with four bytes of version in MP4, and in QuickTime files goes straight to its boxes. */
    private class Meta(val prefix: ByteArray, val boxes: MutableList<Box>) {
        fun body(): ByteArray = prefix + join(boxes)
        val handler: String
            get() = boxes.firstOrNull { it.type == "hdlr" }?.body?.takeIf { it.size >= 12 }
                ?.let { String(it, 8, 4, Charsets.ISO_8859_1) }.orEmpty()
    }

    private fun meta(body: ByteArray): Meta {
        val plain = body.size >= 8 && String(body, 4, 4, Charsets.ISO_8859_1) == "hdlr"
        val skip = if (plain) 0 else minOf(4, body.size)
        return Meta(body.copyOfRange(0, skip), children(body, skip))
    }

    /** The names of an Apple "keys" box, in order; items of the list beside it are numbered by them from 1. */
    private fun keyNames(meta: Meta): List<String> {
        val body = meta.boxes.firstOrNull { it.type == "keys" }?.body ?: return emptyList()
        if (body.size < 8) return emptyList()
        return children(body, 8).map { String(it.body, Charsets.UTF_8) }
    }

    private fun itemNumber(type: String): Int = uint(latin(type), 0).toInt()

    /** The first "data" box of an item of the list: its kind and its content. */
    private fun dataOf(item: Box): Pair<Int, ByteArray>? {
        val data = children(item.body).firstOrNull { it.type == "data" }?.body ?: return null
        if (data.size < 8) return null
        return (uint(data, 0).toInt() and 0xFFFFFF) to data.copyOfRange(8, data.size)
    }

    private fun item(type: String, kind: Int, content: ByteArray): Box =
        Box(type, box("data", bytes(kind.toLong(), 4) + ByteArray(4) + content))

    /** The older QuickTime form of a text: its length, a language, and the text itself. */
    private fun shortText(body: ByteArray): String? {
        if (body.size < 4) return null
        val length = (body[0].toInt() and 0xFF shl 8) or (body[1].toInt() and 0xFF)
        if (length > body.size - 4) return null
        return String(body, 4, length, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun shortTextBody(text: String): ByteArray {
        val data = text.toByteArray(Charsets.UTF_8)
        return bytes(data.size.toLong(), 2) + byteArrayOf(0x15, 0xC7.toByte()) + data
    }

    private class Names(val atoms: List<String>, val keys: List<String>)

    private val NAMES = mapOf(
        EditField.Title to Names(listOf("\u00A9nam"), listOf("title")),
        EditField.Artist to Names(listOf("\u00A9ART"), listOf("artist")),
        EditField.Album to Names(listOf("\u00A9alb"), listOf("album")),
        EditField.AlbumArtist to Names(listOf("aART"), emptyList()),
        EditField.Year to Names(listOf("\u00A9day"), listOf("year", "creationdate")),
        EditField.Date to Names(listOf("\u00A9day"), listOf("creationdate", "year")),
        EditField.Genre to Names(listOf("\u00A9gen", "gnre"), listOf("genre")),
        EditField.Track to Names(listOf("trkn"), emptyList()),
        EditField.Cover to Names(listOf("covr"), listOf("artwork")),
        EditField.Description to Names(listOf("desc", "\u00A9des"), listOf("description")),
        EditField.Location to Names(listOf("\u00A9xyz", "loci"), listOf("location.ISO6709")),
    )

    private const val OWN = "----" // a field stored under a name of its own
    private const val OWN_MEAN = "com.apple.iTunes"

    /** The name of an own field, or null. */
    private fun ownName(item: Box): String? {
        if (item.type != OWN) return null
        val body = children(item.body).firstOrNull { it.type == "name" }?.body ?: return null
        return if (body.size > 4) String(body, 4, body.size - 4, Charsets.UTF_8) else null
    }

    private fun ownItem(name: String, value: String): Box = Box(
        OWN,
        box("mean", ByteArray(4) + OWN_MEAN.toByteArray()) + box("name", ByteArray(4) + name.toByteArray(Charsets.UTF_8)) +
            box("data", bytes(UTF8.toLong(), 4) + ByteArray(4) + value.toByteArray(Charsets.UTF_8)),
    )

    private fun numberAt(data: ByteArray, at: Int): Int =
        if (at + 1 < data.size) (data[at].toInt() and 0xFF shl 8) or (data[at + 1].toInt() and 0xFF) else 0

    private fun matches(key: String, names: List<String>) =
        names.any { key == it || key == "com.apple.quicktime.$it" }

    private fun moovOf(file: RandomAccessFile, boxes: List<Top>): Pair<Top, MutableList<Box>> {
        val moov = boxes.singleOrNull { it.type == "moov" } ?: throw TagException("This doesn't look like a video or M4A file")
        val length = moov.size - moov.header
        tagCheck(length <= MAX_MOOV) { "The information in this file is too large to edit" }
        val inner = children(file.bytesAt(moov.at + moov.header, length.toInt()))
        tagCheck(inner.none { it.type == "cmov" }) { "This kind of movie file can't be edited" }
        return moov to inner
    }

    private const val ISO = "yyyy-MM-dd'T'HH:mm:ssZ"

    private fun isoDate(text: String): Long? {
        val tidy = text.trim().replace("Z", "+0000").replace(Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2")
        for (pattern in listOf(ISO, "yyyy-MM-dd'T'HH:mm:ss", DATE_PATTERN)) {
            val position = ParsePosition(0)
            val date = SimpleDateFormat(pattern, Locale.US).parse(tidy, position)
            if (date != null && position.index == tidy.length) return date.time
        }
        return null
    }

    private fun format(millis: Long, pattern: String) = SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = TimeZone.getDefault()
    }.format(Date(millis))

    /** Latitude and longitude as written by cameras: "+03.1390+101.6869/". */
    private fun place(text: String): String? {
        val found = Regex("^([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").find(text.trim()) ?: return null
        val latitude = found.groupValues[1].toDouble()
        val longitude = found.groupValues[2].toDouble()
        return String.format(Locale.US, "%.4f, %.4f", latitude, longitude)
    }

    fun read(file: RandomAccessFile, kind: TagKind): Tags {
        val (_, moov) = moovOf(file, scan(file))
        val items = HashMap<String, Box>() // from iTunes-style lists
        val direct = HashMap<String, String>() // QuickTime texts right in "udta"
        val keyed = HashMap<String, Box>() // Apple "keys" lists
        val own = ArrayList<Box>()
        fun collect(meta: Meta) {
            val list = meta.boxes.firstOrNull { it.type == "ilst" } ?: return
            val keys = keyNames(meta)
            children(list.body).forEach { entry ->
                if (entry.type == OWN) {
                    own += entry
                } else if (keys.isEmpty()) {
                    items[entry.type] = entry
                } else {
                    keys.getOrNull(itemNumber(entry.type) - 1)?.let { keyed[it] = entry }
                }
            }
        }
        moov.filter { it.type == "meta" }.forEach { collect(meta(it.body)) }
        moov.filter { it.type == "udta" }.flatMap { children(it.body) }.forEach {
            when {
                it.type == "meta" -> collect(meta(it.body))
                it.type.startsWith("\u00A9") -> shortText(it.body)?.let { text -> direct[it.type] = text }
            }
        }

        fun textIn(names: Names): String? {
            names.atoms.forEach { atom ->
                val found = items[atom]?.let(::dataOf)?.takeIf { it.first == UTF8 }?.let { String(it.second, Charsets.UTF_8) }
                    ?: direct[atom]
                if (!found.isNullOrBlank()) return found
            }
            return keyed.entries.firstOrNull { matches(it.key, names.keys) }?.value?.let(::dataOf)
                ?.takeIf { it.first == UTF8 }?.let { String(it.second, Charsets.UTF_8) }?.takeIf { it.isNotBlank() }
        }

        fun text(field: EditField) = textIn(NAMES.getValue(field))

        val values = HashMap<EditField, String>()
        for (field in kind.fields) {
            val value = when (field) {
                EditField.Cover -> null
                EditField.Track -> pairText(items["trkn"])
                EditField.Year -> text(field)?.take(4)
                EditField.Date -> {
                    val millis = text(field)?.let(::isoDate) ?: created(moov)
                    millis?.let { format(it, DATE_PATTERN) }
                }
                EditField.Location -> text(field)?.let(::place)
                else -> text(field)
            }
            if (value != null) values[field] = value
        }
        val cover = items["covr"]?.let(::dataOf)?.second

        val extras = LinkedHashMap<String, String>()
        for (known in kind.extras) {
            val value = when (known.name) {
                "Disc number" -> pairText(items["disk"])
                "BPM" -> items["tmpo"]?.let(::dataOf)?.second
                    ?.fold(0L) { total, byte -> (total shl 8) or (byte.toLong() and 0xFF) }?.takeIf { it > 0 }?.toString()
                else -> textIn(Names(known.atoms, known.keys))
            }
            if (value != null) extras[known.name] = value
        }
        for (item in own) {
            val name = ownName(item) ?: continue
            // iTunes keeps its own workings here too; they are not for typing over.
            if (name.startsWith("iTun")) continue
            val value = dataOf(item)?.takeIf { it.first == UTF8 }?.let { String(it.second, Charsets.UTF_8) }
            if (!value.isNullOrBlank()) extras.putIfAbsent(kind.extra(name)?.name ?: name, value)
        }
        return Tags(values, cover, extras)
    }

    /** A "number of total" item, as for tracks and discs. */
    private fun pairText(item: Box?): String? {
        val data = item?.let(::dataOf)?.second?.takeIf { it.size >= 4 } ?: return null
        val number = numberAt(data, 2)
        val total = numberAt(data, 4)
        return if (number == 0) null else if (total == 0) "$number" else "$number/$total"
    }

    /** When "mvhd" says the video was made, or null when it doesn't. */
    private fun created(moov: List<Box>): Long? {
        val body = moov.firstOrNull { it.type == "mvhd" }?.body ?: return null
        val wide = body.isNotEmpty() && body[0].toInt() == 1
        if (body.size < if (wide) 20 else 12) return null
        val seconds = if (wide) long(body, 4) else uint(body, 4)
        return if (seconds > EPOCH_1904) (seconds - EPOCH_1904) * 1000 else null
    }

    private fun setCreated(moov: List<Box>, millis: Long?) {
        val header = moov.firstOrNull { it.type == "mvhd" } ?: return
        val body = header.body.copyOf()
        val wide = body.isNotEmpty() && body[0].toInt() == 1
        if (body.size < if (wide) 20 else 12) return
        val seconds = if (millis == null) 0L else millis / 1000 + EPOCH_1904
        if (wide) {
            bytes(seconds, 8).copyInto(body, 4)
        } else {
            tagCheck(seconds in 0..0xFFFFFFFFL) { "This file can't hold that date" }
            bytes(seconds, 4).copyInto(body, 4)
        }
        header.body = body
    }

    /** Takes the field out of an Apple "keys" list, so no old value stays behind. Returns whether anything changed. */
    private fun dropKeyed(meta: Meta, names: List<String>): Boolean {
        val keys = keyNames(meta)
        val list = meta.boxes.firstOrNull { it.type == "ilst" }
        if (keys.isEmpty() || list == null) return false
        val items = children(list.body)
        val changed = items.removeAll { entry -> keys.getOrNull(itemNumber(entry.type) - 1)?.let { matches(it, names) } == true }
        if (changed) list.body = join(items)
        return changed
    }

    private fun newList(): Meta {
        // The handler says this is the list of iTunes tags, which is what players look for.
        val handler = ByteArray(8) + latin("mdir") + latin("appl") + ByteArray(9)
        return Meta(ByteArray(4), mutableListOf(Box("hdlr", handler), Box("ilst", ByteArray(0))))
    }

    private fun change(moov: MutableList<Box>, kind: TagKind, field: EditField, value: String, cover: ByteArray?, name: String) {
        val known = if (field == EditField.Extra) kind.extra(name) else null
        val ownField = field == EditField.Extra && known?.atoms.isNullOrEmpty()
        val names = if (field == EditField.Extra) {
            Names(known?.atoms.orEmpty(), known?.keys ?: listOf(name))
        } else {
            NAMES.getValue(field)
        }
        // A field may also be stored by name, by this app or another.
        val byName = known?.name ?: name.takeIf { field == EditField.Extra }
        fun same(item: Box) = item.type in names.atoms || (byName != null && ownName(item).equals(byName, ignoreCase = true))
        moov.filter { it.type == "meta" }.forEach { box ->
            val meta = meta(box.body)
            if (dropKeyed(meta, names.keys)) box.body = meta.body()
        }

        var userData = moov.firstOrNull { it.type == "udta" }
        if (userData == null) userData = Box("udta", ByteArray(0)).also { moov.add(it) }
        // A second "udta" would keep old values: its copies of this field go too.
        moov.filter { it.type == "udta" && it !== userData }.forEach { other ->
            val boxes = children(other.body)
            if (boxes.removeAll { it.type in names.atoms }) other.body = join(boxes)
        }
        val boxes = children(userData.body)
        boxes.removeAll { it.type in names.atoms }

        var target: Pair<Box, Meta>? = null
        boxes.filter { it.type == "meta" }.forEach { box ->
            val meta = meta(box.body)
            if (keyNames(meta).isNotEmpty()) {
                if (dropKeyed(meta, names.keys)) box.body = meta.body()
            } else if (meta.handler == "mdir" && target == null) {
                target = box to meta
            }
        }

        if (field == EditField.Location) {
            if (value.isNotEmpty()) {
                val place = requireNotNull(parseLocation(value))
                boxes.add(Box("\u00A9xyz", shortTextBody(String.format(Locale.US, "%+08.4f%+09.4f/", place.first, place.second))))
            }
        } else {
            val adding = if (field == EditField.Cover) cover != null else value.isNotEmpty()
            var found = target
            if (found == null && adding) {
                val meta = newList()
                val box = Box("meta", meta.body())
                boxes.add(box)
                found = box to meta
            }
            if (found != null) {
                val (box, meta) = found
                var list = meta.boxes.firstOrNull { it.type == "ilst" }
                if (list == null) list = Box("ilst", ByteArray(0)).also { meta.boxes.add(it) }
                val items = children(list.body)
                items.removeAll(::same)
                if (adding) {
                    items.add(
                        when {
                            field != EditField.Extra -> newItem(field, value, cover)
                            ownField -> ownItem(known?.name ?: name, value)
                            else -> extraItem(names.atoms.first(), value)
                        },
                    )
                }
                list.body = join(items)
                box.body = meta.body()
            }
        }
        if (field == EditField.Date) {
            val millis = if (value.isEmpty()) null else requireNotNull(parseDate(value))
            setCreated(moov, millis)
        }
        userData.body = join(boxes)
    }

    private fun extraItem(atom: String, value: String): Box = when (atom) {
        "disk" -> {
            val numbers = value.split('/').map { it.toInt() }
            item(atom, 0, ByteArray(2) + bytes(numbers[0].toLong(), 2) + bytes(numbers.getOrElse(1) { 0 }.toLong(), 2))
        }
        "tmpo" -> item(atom, 21, bytes(value.toLong(), 2))
        else -> item(atom, UTF8, value.toByteArray(Charsets.UTF_8))
    }

    private fun newItem(field: EditField, value: String, cover: ByteArray?): Box {
        val atom = NAMES.getValue(field).atoms.first()
        return when (field) {
            EditField.Cover -> {
                val picture = requireNotNull(cover)
                item(atom, if (coverMime(picture) == "image/png") PNG else JPEG, picture)
            }
            EditField.Track -> {
                val numbers = value.split('/').map { it.toInt() }
                item(atom, 0, ByteArray(2) + bytes(numbers[0].toLong(), 2) + bytes(numbers.getOrElse(1) { 0 }.toLong(), 2) + ByteArray(2))
            }
            EditField.Date -> item(atom, UTF8, format(requireNotNull(parseDate(value)), ISO).toByteArray())
            else -> item(atom, UTF8, value.toByteArray(Charsets.UTF_8))
        }
    }

    fun rewrite(
        file: RandomAccessFile,
        kind: TagKind,
        field: EditField,
        value: String,
        cover: ByteArray?,
        name: String,
    ): List<Part> {
        val boxes = scan(file)
        val (moov, inner) = moovOf(file, boxes)
        change(inner, kind, field, value, cover, name)
        val content = join(inner)
        val new = box("moov", content)

        val end = file.length()
        val index = boxes.indexOf(moov)
        // Blank boxes right after moov are room it can grow into.
        var next = index + 1
        while (next < boxes.size && (boxes[next].type == "free" || boxes[next].type == "skip")) next++
        val room = (if (next < boxes.size) boxes[next].at else end) - moov.at
        val before = Part.Copy(0, moov.at)
        val after = moov.at + room

        fun blank(length: Long) = listOf(Part.Bytes(bytes(length, 4) + latin("free")), Part.Zeros(length - 8))

        val spare = room - new.size
        if (spare == 0L || spare >= 8) {
            val filler = if (spare == 0L) emptyList() else blank(spare)
            return listOf(before, Part.Bytes(new)) + filler + Part.Copy(after, end - after)
        }
        if (after == end) return listOf(before, Part.Bytes(new))

        tagCheck(boxes.none { it.type == "moof" }) { "This kind of video (recorded in fragments) can't take a longer value" }
        // The old moov is blanked, so that nothing removed can be read from it, and the new one goes last.
        val parts = ArrayList<Part>()
        parts += before
        parts += blank(room)
        val last = boxes.last()
        if (last.toEnd) {
            // A box that runs "to the end of the file" would swallow what is added, so it gets its real size.
            tagCheck(last.size <= 0xFFFFFFFFL) { "This video is too large to take a longer value" }
            parts += Part.Copy(after, last.at - after)
            parts += Part.Bytes(bytes(last.size, 4))
            parts += Part.Copy(last.at + 4, end - last.at - 4)
        } else {
            parts += Part.Copy(after, end - after)
        }
        parts += Part.Bytes(new)
        return parts
    }
}
