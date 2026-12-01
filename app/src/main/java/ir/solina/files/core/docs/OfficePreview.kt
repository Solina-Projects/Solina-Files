// Batch C: Office document preview (info + text extraction).
// Honest limits, recorded in the UI: this is NOT a renderer. Only the
// modern zipped formats (docx/xlsx/pptx/odt/ods/odp) can be read; their
// text and core properties are extracted. Legacy OLE2 files (.doc/.xls/.ppt)
// and OFD files cannot be rendered or read on-device without a renderer,
// so they only get a file-info card.
package ir.solina.files.core.docs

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

    fun read(file: File): OfficeInfo {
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
                val props = readCoreProps(zip)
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
                            zip.getInputStream(entry).use { readDocxText(it, ::addLine) }
                        }
                        units = lines.size
                        unitLabel = "paragraphs"
                    }
                    OfficeKind.XLSX -> {
                        val shared = zip.getEntry("xl/sharedStrings.xml")?.let { entry ->
                            zip.getInputStream(entry).use { readSharedStrings(it) }
                        } ?: emptyList()
                        val sheets = zip.entries().asSequence().filter { it.name.startsWith("xl/worksheets/sheet") && it.name.endsWith(".xml") }.toList()
                        for (sheet in sheets) {
                            zip.getInputStream(sheet).use { readSheet(it, shared, ::addLine) }
                            if (truncated) break
                        }
                        units = sheets.size
                        unitLabel = "sheets"
                    }
                    OfficeKind.PPTX -> {
                        val slides = zip.entries().asSequence().filter { it.name.startsWith("ppt/slides/slide") && it.name.endsWith(".xml") }.toList()
                        for (slide in slides) {
                            zip.getInputStream(slide).use { readPptxText(it, ::addLine) }
                            if (truncated) break
                        }
                        units = slides.size
                        unitLabel = "slides"
                    }
                    OfficeKind.ODT, OfficeKind.ODS, OfficeKind.ODP -> {
                        zip.getEntry("content.xml")?.let { entry ->
                            zip.getInputStream(entry).use { readOdfText(it, ::addLine) }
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

    private fun readCoreProps(zip: ZipFile): CoreProps {
        val entry = zip.getEntry("docProps/core.xml") ?: zip.getEntry("meta.xml") ?: return CoreProps("", "", "", "")
        return zip.getInputStream(entry).use { input ->
            val parser = newParser()
            parser.setInput(input, "UTF-8")
            var title = ""
            var creator = ""
            var created = ""
            var modified = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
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
        val parser = newParser()
        parser.setInput(input, "UTF-8")
        var inItem = false
        val current = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> if (parser.name == "si") {
                    inItem = true
                    current.clear()
                }
                XmlPullParser.END_TAG -> if (parser.name == "si" && inItem) {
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
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        inRow = true
                        row.clear()
                    }
                    "c" -> {
                        if (!inRow) continue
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
