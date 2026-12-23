// Batch C: Office document preview (info + text extraction).
// Honest limits, recorded in the UI: this is NOT a renderer. Only the
// modern zipped formats (docx/xlsx/pptx/odt/ods/odp) can be read; their
// text and core properties are extracted. Legacy OLE2 files (.doc/.xls/.ppt)
// and OFD files cannot be rendered or read on-device without a renderer,
// so they only get a file-info card.
package ir.solina.files.core.docs

import ir.solina.files.core.nativebridge.NativeTooling
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.util.zip.ZipFile

enum class OfficeKind { DOCX, XLSX, PPTX, ODT, ODS, ODP, LEGACY, OFD, UNKNOWN }

data class OfficeInfo(
    val kind: OfficeKind,
    val fileName: String,
    val fileSize: Long,
    val title: String,
    val creator: String,
    val created: String,
    val modified: String,
    val unitCount: Int,
    val unitLabel: String,
    val textLines: List<String>,
    val textChars: Int,
    val truncated: Boolean,
    val note: String?,
)

object OfficePreview {

    const val MAX_LINES = 400
    const val MAX_CHARS = 20000
    private const val MAX_XML = 8 * 1024 * 1024
    private const val MAX_ROWS = 100_000
    private const val MAX_TOTAL_XML = 32 * 1024 * 1024
    private const val MAX_SHARED_CHARS = 4_000_000

    private class XmlBudget(var remaining: Int = MAX_TOTAL_XML)

    private fun xml(zip: ZipFile, entry: java.util.zip.ZipEntry, budget: XmlBudget): ByteArray {
        val max = minOf(MAX_XML, budget.remaining)
        if (max <= 0 || entry.size > max) throw IOException("Office XML limit")
        val data = zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0 || n > max - out.size()) throw IOException("Office XML limit")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        budget.remaining -= data.size
        // Both readers are UTF-8 only; reject declarations capable of entity
        // expansion before choosing a parser. No external entity is loaded.
        val header = String(data, Charsets.UTF_8)
        if ("<!DOCTYPE" in header || "<!ENTITY" in header) throw IOException("Office DTD is not supported")
        return data
    }

    private fun nativeLines(data: ByteArray, mode: Int, native: Boolean, shared: List<String> = emptyList()): List<String>? {
        if (!native || !NativeTooling.enabled) return null
        val input = if (mode == 3) {
            if (shared.size > MAX_ROWS) return null
            val strings = shared.map { it.toByteArray(Charsets.UTF_8) }
            val total = 8L + data.size + strings.sumOf { 4L + it.size }
            if (total > 32L * 1024 * 1024) return null
            ByteBuffer.allocate(total.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(data.size); put(data); putInt(strings.size)
                strings.forEach { putInt(it.size); put(it) }
            }.array()
        } else data
        val raw = NativeTooling.bytes(NativeTooling.OFFICE_XML, input, mode) ?: return null
        return runCatching {
            val p = NativeTooling.packet(raw)
            val count = p.int
            require(count in 0..MAX_ROWS && count <= p.remaining() / 4)
            val rows = List(count) {
                val len = p.int
                require(len in 0..p.remaining())
                String(ByteArray(len).also { p.get(it) }, Charsets.UTF_8)
            }
            require(!p.hasRemaining())
            rows
        }.getOrNull()
    }

    private fun text(data: ByteArray, mode: Int, native: Boolean, shared: List<String> = emptyList(), addLine: (String) -> Unit) {
        nativeLines(data, mode, native, shared)?.let { it.forEach(addLine); return }
        ByteArrayInputStream(data).use { input ->
            when (mode) {
                1 -> readDocxText(input, addLine)
                3 -> readSheet(input, shared, addLine)
                4 -> readPptxText(input, addLine)
                5 -> readOdfText(input, addLine)
            }
        }
    }

    fun kindOf(file: File): OfficeKind = when (file.extension.lowercase()) {
        "docx" -> OfficeKind.DOCX
        "xlsx" -> OfficeKind.XLSX
        "pptx" -> OfficeKind.PPTX
        "odt" -> OfficeKind.ODT
        "ods" -> OfficeKind.ODS
        "odp" -> OfficeKind.ODP
        "doc", "xls", "ppt" -> OfficeKind.LEGACY
        "ofd" -> OfficeKind.OFD
        else -> OfficeKind.UNKNOWN
    }

    fun read(file: File, native: Boolean = true): OfficeInfo {
        val kind = kindOf(file)
        val base = OfficeInfo(
            kind = kind,
            fileName = file.name,
            fileSize = file.length(),
            title = "",
            creator = "",
            created = "",
            modified = "",
            unitCount = 0,
            unitLabel = "",
            textLines = emptyList(),
            textChars = 0,
            truncated = false,
            note = when (kind) {
                OfficeKind.LEGACY -> "legacy"
                OfficeKind.OFD -> "ofd"
                OfficeKind.UNKNOWN -> "unknown"
                else -> null
            },
        )
        if (kind == OfficeKind.LEGACY || kind == OfficeKind.OFD || kind == OfficeKind.UNKNOWN) return base
        return runCatching {
            ZipFile(file).use { zip ->
                if (zip.size() > 100_000) throw IOException("Office archive entry limit")
                val budget = XmlBudget()
                val props = readCoreProps(zip, budget, native)
                val lines = ArrayList<String>()
                var chars = 0
                var truncated = false
                fun addLine(line: String) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) return
                    if (lines.size >= MAX_LINES || chars + trimmed.length > MAX_CHARS) {
                        truncated = true
                        return
                    }
                    lines += trimmed
                    chars += trimmed.length
                }
                var units = 0
                var unitLabel = ""
                when (kind) {
                    OfficeKind.DOCX -> {
                        zip.getEntry("word/document.xml")?.let { entry ->
                            text(xml(zip, entry, budget), 1, native, addLine = ::addLine)
                        }
                        units = lines.size
                        unitLabel = "paragraphs"
                    }
                    OfficeKind.XLSX -> {
                        val shared = zip.getEntry("xl/sharedStrings.xml")?.let { entry ->
                            val bytes = xml(zip, entry, budget)
                            (nativeLines(bytes, 2, native) ?: ByteArrayInputStream(bytes).use { readSharedStrings(it) })
                                .also { if (it.sumOf { v -> v.length.toLong() } > MAX_SHARED_CHARS) throw IOException("Shared string limit") }
                        } ?: emptyList()
                        val sheets = zip.entries().asSequence().filter { it.name.startsWith("xl/worksheets/sheet") && it.name.endsWith(".xml") }.toList()
                        for (sheet in sheets) {
                            text(xml(zip, sheet, budget), 3, native, shared, ::addLine)
                            if (truncated) break
                        }
                        units = sheets.size
                        unitLabel = "sheets"
                    }
                    OfficeKind.PPTX -> {
                        val slides = zip.entries().asSequence().filter { it.name.startsWith("ppt/slides/slide") && it.name.endsWith(".xml") }.toList()
                        for (slide in slides) {
                            text(xml(zip, slide, budget), 4, native, addLine = ::addLine)
                            if (truncated) break
                        }
                        units = slides.size
                        unitLabel = "slides"
                    }
                    OfficeKind.ODT, OfficeKind.ODS, OfficeKind.ODP -> {
                        zip.getEntry("content.xml")?.let { entry ->
                            text(xml(zip, entry, budget), 5, native, addLine = ::addLine)
                        }
                        units = lines.size
                        unitLabel = "paragraphs"
                    }
                    else -> Unit
                }
                base.copy(
                    title = props.title,
                    creator = props.creator,
                    created = props.created,
                    modified = props.modified,
                    unitCount = units,
                    unitLabel = unitLabel,
                    textLines = lines,
                    textChars = chars,
                    truncated = truncated,
                )
            }
        }.getOrElse { base.copy(note = "unreadable") }
    }

    private data class CoreProps(val title: String, val creator: String, val created: String, val modified: String)

    private fun newParser(): XmlPullParser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()

    private fun readCoreProps(zip: ZipFile, budget: XmlBudget, native: Boolean): CoreProps {
        val entry = zip.getEntry("docProps/core.xml") ?: zip.getEntry("meta.xml") ?: return CoreProps("", "", "", "")
        val bytes = xml(zip, entry, budget)
        nativeLines(bytes, 0, native)?.takeIf { it.size == 4 }?.let {
            return CoreProps(it[0], it[1], it[2], it[3])
        }
        return ByteArrayInputStream(bytes).use { input ->
            val parser = newParser()
            parser.setInput(input, "UTF-8")
            var title = ""
            var creator = ""
            var created = ""
            var modified = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (parser.depth > 128) throw IOException("Office XML nesting limit")
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "title" -> title = parser.nextText()
                        "creator" -> creator = parser.nextText()
                        "created" -> created = parser.nextText()
                        "modified" -> modified = parser.nextText()
                    }
                }
                event = parser.next()
            }
            CoreProps(title, creator, created, modified)
        }
    }

    private fun readDocxText(input: java.io.InputStream, addLine: (String) -> Unit) {
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        val line = StringBuilder()
        fun flush() {
            if (line.isNotEmpty()) {
                addLine(line.toString())
                line.clear()
            }
        }
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > 128) throw IOException("Office XML nesting limit")
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "p" -> flush()
                    "tab" -> line.append('\t')
                    "br" -> line.append('\n')
                }
                XmlPullParser.TEXT -> if (parser.name == null) line.append(parser.text)
            }
            event = parser.next()
        }
        flush()
    }

    private fun readSharedStrings(input: java.io.InputStream): List<String> {
        val out = ArrayList<String>()
        var chars = 0L
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        var inItem = false
        val current = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > 128) throw IOException("Office XML nesting limit")
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == "si") {
                    inItem = true
                    current.clear()
                }
                XmlPullParser.END_TAG -> if (parser.name == "si" && inItem) {
                    chars += current.length
                    if (out.size >= MAX_ROWS || chars > MAX_SHARED_CHARS) throw IOException("Shared string limit")
                    out += current.toString()
                    inItem = false
                }
                XmlPullParser.TEXT -> if (inItem) current.append(parser.text)
            }
            event = parser.next()
        }
        return out
    }

    private fun readSheet(input: java.io.InputStream, shared: List<String>, addLine: (String) -> Unit) {
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        val row = StringBuilder()
        var inRow = false
        var cellType: String? = null
        val cellValue = StringBuilder()
        var inValue = false
        var inInlineText = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > 128) throw IOException("Office XML nesting limit")
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        inRow = true
                        row.clear()
                    }
                    "c" -> if (inRow) {
                        cellType = parser.getAttributeValue(null, "t")
                        cellValue.clear()
                        inInlineText = false
                    }
                    "v" -> if (inRow) inValue = true
                    "is" -> if (inRow) inInlineText = true
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "row" -> if (inRow) {
                        addLine(row.toString())
                        inRow = false
                    }
                    "c" -> if (inRow) {
                        val raw = cellValue.toString()
                        val value = when {
                            cellType == "s" -> raw.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                            cellType == "e" -> ""
                            else -> raw
                        }
                        if (value.isNotEmpty()) {
                            if (row.isNotEmpty()) row.append('\t')
                            if (value.length > MAX_SHARED_CHARS - row.length) throw IOException("Office row limit")
                            row.append(value)
                        }
                        cellType = null
                        cellValue.clear()
                    }
                    "v" -> inValue = false
                    "is" -> inInlineText = false
                }
                XmlPullParser.TEXT -> if (inRow && (inValue || inInlineText)) cellValue.append(parser.text)
            }
            event = parser.next()
        }
    }

    private fun readPptxText(input: java.io.InputStream, addLine: (String) -> Unit) {
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        val line = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > 128) throw IOException("Office XML nesting limit")
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == "p") {
                    if (line.isNotEmpty()) {
                        addLine(line.toString())
                        line.clear()
                    }
                }
                XmlPullParser.TEXT -> line.append(parser.text)
            }
            event = parser.next()
        }
        if (line.isNotEmpty()) addLine(line.toString())
    }

    private fun readOdfText(input: java.io.InputStream, addLine: (String) -> Unit) {
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        val line = StringBuilder()
        fun flush() {
            if (line.isNotEmpty()) {
                addLine(line.toString())
                line.clear()
            }
        }
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > 128) throw IOException("Office XML nesting limit")
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "p", "h" -> flush()
                    "tab" -> line.append('\t')
                    "line-break" -> line.append('\n')
                }
                XmlPullParser.TEXT -> line.append(parser.text)
            }
            event = parser.next()
        }
        flush()
    }
}
