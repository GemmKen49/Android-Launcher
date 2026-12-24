package com.avesdrop.suite.core.media

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.io.StringReader

// Metadata that android.media.ExifInterface doesn't hand out as tags: the JPEG's own structure, IPTC, XMP and the
// embedded colour profile. They are read straight from the JPEG segments that come before the picture data.

private class JpegSegment(val marker: Int, val data: ByteArray)

private const val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000"
private const val ICC_ID = "ICC_PROFILE\u0000"
private const val PHOTOSHOP_ID = "Photoshop 3.0\u0000"
private const val JFIF_ID = "JFIF\u0000"

private fun ByteArray.startsWith(prefix: String): Boolean {
    if (size < prefix.length) return false
    for (i in prefix.indices) {
        if (this[i].toInt() != prefix[i].code) return false
    }
    return true
}

private fun ByteArray.u16(at: Int): Int = ((this[at].toInt() and 0xFF) shl 8) or (this[at + 1].toInt() and 0xFF)

private fun ByteArray.u32(at: Int): Int = (u16(at) shl 16) or u16(at + 2)

private fun ByteArray.ascii(at: Int, length: Int): String = String(this, at, length, Charsets.ISO_8859_1)

private fun MutableList<DetailRow>.put(label: String, value: String?) {
    if (!value.isNullOrBlank()) add(DetailRow(label, value.trim()))
}

/**
 * Extra sections for image files (JPEG only for now): file format, IPTC, XMP and colour profile.
 * Blocking: call off the main thread. Anything unreadable is skipped.
 */
internal fun readExtraSections(file: File, mime: String?): List<DetailSection> =
    runCatching { if (mime == "image/jpeg") jpegSections(file) else emptyList() }.getOrDefault(emptyList())

/** The segments before the picture data (up to the start of scan), without their marker and length bytes. */
private fun readJpegSegments(file: File): List<JpegSegment>? =
    RandomAccessFile(file, "r").use { raf ->
        if (raf.length() < 4 || raf.read() != 0xFF || raf.read() != 0xD8) return@use null
        val segments = ArrayList<JpegSegment>()
        var budget = 4 * 1024 * 1024
        while (true) {
            var b = raf.read()
            while (b != -1 && b != 0xFF) b = raf.read()
            if (b == -1) break
            var marker = raf.read()
            while (marker == 0xFF) marker = raf.read()
            if (marker == -1 || marker == 0xD9 || marker == 0xDA) break // end of image / start of scan
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD8) continue // markers without a length
            val length = (raf.read() shl 8) or raf.read()
            if (length < 2) break
            val size = length - 2
            budget -= size
            if (budget < 0) break
            val data = ByteArray(size)
            raf.readFully(data)
            segments.add(JpegSegment(marker, data))
        }
        segments
    }

private fun isStartOfFrame(marker: Int): Boolean =
    marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC

private fun jpegSections(file: File): List<DetailSection> {
    val segments = readJpegSegments(file) ?: return emptyList()
    val format = ArrayList<DetailRow>()
    val comments = ArrayList<String>()
    val iccParts = ArrayList<ByteArray>()
    var xmp: String? = null
    var iptc: List<DetailRow> = emptyList()
    var jfif: ByteArray? = null
    var frame: JpegSegment? = null

    for (segment in segments) {
        val d = segment.data
        when {
            segment.marker == 0xE0 && d.startsWith(JFIF_ID) && d.size >= 14 -> jfif = d
            segment.marker == 0xE1 && d.startsWith(XMP_ID) -> {
                if (xmp == null) xmp = String(d, XMP_ID.length, d.size - XMP_ID.length, Charsets.UTF_8)
            }
            segment.marker == 0xE2 && d.startsWith(ICC_ID) && d.size > 14 -> iccParts.add(d)
            segment.marker == 0xED && d.startsWith(PHOTOSHOP_ID) -> iptc = iptcRows(d)
            segment.marker == 0xFE -> comments.add(String(d, Charsets.UTF_8).trim())
            isStartOfFrame(segment.marker) && frame == null -> frame = segment
        }
    }

    frame?.let { f ->
        val d = f.data
        if (d.size >= 6) {
            val encoding = when (f.marker) {
                0xC0 -> "Baseline"
                0xC1 -> "Extended sequential"
                0xC2 -> "Progressive"
                else -> "Other"
            }
            format.put("Encoding", encoding)
            format.put("Bit depth", "${d[0].toInt() and 0xFF} bits per channel")
            val components = d[5].toInt() and 0xFF
            format.put("Components", components.toString())
            if (components == 3 && d.size >= 15) {
                // Sampling factors (high nibble horizontal, low nibble vertical) of Y, Cb and Cr.
                val y = d[7].toInt() and 0xFF
                val cb = d[10].toInt() and 0xFF
                val cr = d[13].toInt() and 0xFF
                if (cb == 0x11 && cr == 0x11) {
                    val subsampling = when (y) {
                        0x11 -> "4:4:4"
                        0x21 -> "4:2:2"
                        0x22 -> "4:2:0"
                        0x12 -> "4:4:0"
                        0x41 -> "4:1:1"
                        else -> null
                    }
                    format.put("Chroma subsampling", subsampling)
                }
            }
        }
    }
    jfif?.let { d ->
        format.put("JFIF version", d[5].toInt().toString() + "." + String.format("%02d", d[6].toInt()))
        val x = d.u16(8)
        val y = d.u16(10)
        when (d[7].toInt()) {
            1 -> format.put("Density", "$x × $y dpi")
            2 -> format.put("Density", "$x × $y dots per cm")
            else -> format.put("Density", "$x:$y (aspect ratio only)")
        }
    }
    if (comments.isNotEmpty()) format.put("Comment", comments.joinToString("\n"))

    val sections = ArrayList<DetailSection>()
    if (format.isNotEmpty()) sections.add(DetailSection("File format", format))
    if (iptc.isNotEmpty()) sections.add(DetailSection("IPTC", iptc))
    val packet = xmp
    if (packet != null) {
        val rows = runCatching { xmpRows(packet) }.getOrDefault(emptyList())
        if (rows.isNotEmpty()) sections.add(DetailSection("XMP", rows))
    }
    if (iccParts.isNotEmpty()) {
        val rows = runCatching { iccRows(iccParts) }.getOrDefault(emptyList())
        if (rows.isNotEmpty()) sections.add(DetailSection("Color profile", rows))
    }
    return sections
}

// ---------------------------------------------------------------------------------------------------------------
// IPTC (Photoshop image resource 0x0404 in the APP13 segment)
// ---------------------------------------------------------------------------------------------------------------

private val IPTC_NAMES = mapOf(
    5 to "Title", 7 to "Edit status", 10 to "Urgency", 12 to "Subject reference", 15 to "Category",
    20 to "Supplemental category", 25 to "Keywords", 40 to "Instructions", 55 to "Date created",
    60 to "Time created", 80 to "By-line", 85 to "By-line title", 90 to "City", 92 to "Sub-location",
    95 to "State / province", 100 to "Country code", 101 to "Country", 103 to "Reference",
    105 to "Headline", 110 to "Credit", 115 to "Source", 116 to "Copyright", 120 to "Caption", 122 to "Writer",
)

private fun iptcRows(app13: ByteArray): List<DetailRow> {
    val values = LinkedHashMap<Int, MutableList<String>>()
    var pos = PHOTOSHOP_ID.length
    while (pos + 12 <= app13.size && app13.ascii(pos, 4) == "8BIM") {
        val id = app13.u16(pos + 4)
        // A Pascal string (length byte + text) padded to an even size, then the data size.
        val nameBytes = 1 + (app13[pos + 6].toInt() and 0xFF)
        var p = pos + 6 + nameBytes + (nameBytes % 2)
        if (p + 4 > app13.size) break
        val size = app13.u32(p)
        p += 4
        if (size < 0 || p + size > app13.size) break
        if (id == 0x0404) readIptcRecords(app13, p, p + size, values)
        pos = p + size + (size % 2)
    }
    val rows = ArrayList<DetailRow>()
    for ((dataset, texts) in values) {
        val label = IPTC_NAMES[dataset] ?: continue
        rows.put(label, formatIptc(dataset, texts))
    }
    return rows
}

private fun readIptcRecords(data: ByteArray, start: Int, end: Int, out: MutableMap<Int, MutableList<String>>) {
    var i = start
    while (i + 5 <= end) {
        if ((data[i].toInt() and 0xFF) != 0x1C) break
        val record = data[i + 1].toInt() and 0xFF
        val dataset = data[i + 2].toInt() and 0xFF
        var length = data.u16(i + 3)
        var p = i + 5
        if ((length and 0x8000) != 0) { // the length itself is stored in the next bytes
            val lengthBytes = length and 0x7FFF
            if (lengthBytes > 4 || p + lengthBytes > end) break
            length = 0
            for (k in 0 until lengthBytes) length = (length shl 8) or (data[p + k].toInt() and 0xFF)
            p += lengthBytes
        }
        if (length < 0 || p + length > end) break
        if (record == 2) {
            val text = String(data, p, length, Charsets.UTF_8).trim()
            if (text.isNotEmpty()) out.getOrPut(dataset) { ArrayList() }.add(text)
        }
        i = p + length
    }
}

private fun formatIptc(dataset: Int, texts: List<String>): String {
    val raw = texts.joinToString(", ")
    return when {
        dataset == 55 && raw.length == 8 && raw.all { it.isDigit() } ->
            raw.substring(0, 4) + "-" + raw.substring(4, 6) + "-" + raw.substring(6, 8)
        dataset == 60 && raw.length >= 6 && raw.take(6).all { it.isDigit() } -> {
            val time = raw.substring(0, 2) + ":" + raw.substring(2, 4) + ":" + raw.substring(4, 6)
            val zone = raw.drop(6)
            if (zone.length == 5) time + " " + zone.substring(0, 3) + ":" + zone.substring(3) else time
        }
        else -> raw
    }
}

// ---------------------------------------------------------------------------------------------------------------
// XMP (an XML packet in an APP1 segment)
// ---------------------------------------------------------------------------------------------------------------

private fun isXmpProperty(name: String): Boolean =
    !name.startsWith("rdf:") && !name.startsWith("x:") && !name.startsWith("?")

private fun isXmpNoise(attribute: String): Boolean =
    attribute.startsWith("xmlns") || attribute.startsWith("x:") ||
        attribute == "rdf:about" || attribute == "rdf:parseType" || attribute == "xml:lang"

private fun addXmpValue(values: MutableMap<String, String>, path: List<String>, value: String) {
    val label = path.joinToString(" › ")
    val old = values[label]
    values[label] = if (old == null) value else "$old, $value"
}

/**
 * Flattens the XMP into "property › sub-property = value" lines. The items of a list (keywords, authors, edit history)
 * are joined with commas under their property.
 */
private fun xmpRows(packet: String): List<DetailRow> {
    val closing = "</x:xmpmeta>"
    val start = packet.indexOf("<x:xmpmeta")
    val end = packet.lastIndexOf(closing)
    val xml = if (start >= 0 && end > start) packet.substring(start, end + closing.length) else packet

    val parser = Xml.newPullParser()
    parser.setInput(StringReader(xml))
    val values = LinkedHashMap<String, String>()
    val path = ArrayList<String>()
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                val name = parser.name
                if (name == "rdf:Description") {
                    // Properties written as attributes: <rdf:Description xmp:Rating="4" ...>
                    for (i in 0 until parser.attributeCount) {
                        val attribute = parser.getAttributeName(i)
                        if (!isXmpNoise(attribute)) addXmpValue(values, path + attribute, parser.getAttributeValue(i))
                    }
                } else if (isXmpProperty(name)) {
                    path.add(name)
                }
            }
            XmlPullParser.TEXT -> {
                val text = parser.text.trim()
                if (text.isNotEmpty() && path.isNotEmpty()) addXmpValue(values, path, text)
            }
            XmlPullParser.END_TAG -> {
                if (isXmpProperty(parser.name) && path.isNotEmpty()) path.removeAt(path.lastIndex)
            }
        }
        event = parser.next()
    }
    return values.map { (label, value) -> DetailRow(label, value.take(300)) }.take(150)
}

// ---------------------------------------------------------------------------------------------------------------
// ICC colour profile (APP2 segments)
// ---------------------------------------------------------------------------------------------------------------

private fun iccRows(parts: List<ByteArray>): List<DetailRow> {
    // Each part: "ICC_PROFILE\0", the part number, the part count, then the profile bytes.
    val profile = ByteArrayOutputStream()
    for (part in parts.sortedBy { it[12].toInt() and 0xFF }) profile.write(part, 14, part.size - 14)
    val d = profile.toByteArray()
    if (d.size < 132) return emptyList()

    val rows = ArrayList<DetailRow>()
    rows.put("Description", iccDescription(d))
    rows.put("Color space", d.ascii(16, 4).trim())
    val profileClass = d.ascii(12, 4)
    rows.put(
        "Profile class",
        when (profileClass) {
            "mntr" -> "Display"
            "scnr" -> "Input (scanner or camera)"
            "prtr" -> "Output (printer)"
            "spac" -> "Color space conversion"
            "abst" -> "Abstract"
            "link" -> "Device link"
            "nmcl" -> "Named color"
            else -> profileClass.trim()
        },
    )
    rows.put("Connection space", d.ascii(20, 4).trim())
    rows.put("Version", d[8].toInt().toString() + "." + ((d[9].toInt() and 0xF0) shr 4))
    rows.put("Size", d.u32(0).toString() + " bytes")
    return rows
}

/** The profile's name from its 'desc' tag (old "desc" text or the newer multi-language "mluc" text). */
private fun iccDescription(d: ByteArray): String? =
    runCatching {
        val tagCount = d.u32(128)
        var found: String? = null
        for (i in 0 until minOf(tagCount, 100)) {
            val entry = 132 + 12 * i
            if (d.ascii(entry, 4) != "desc") continue
            val offset = d.u32(entry + 4)
            when (d.ascii(offset, 4)) {
                "desc" -> found = d.ascii(offset + 12, (d.u32(offset + 8) - 1).coerceAtLeast(0))
                "mluc" -> found = String(d, offset + d.u32(offset + 24), d.u32(offset + 20), Charsets.UTF_16BE)
            }
            break
        }
        found
    }.getOrNull()
