// Batch C: minimal .docx writer (OOXML = ZIP + XML, stdlib only, no Apache POI).
// Honest subset: plain paragraphs only. No tables, images, fonts or styles
// from the source document survive; text, paragraph breaks and page breaks do.
package ir.solina.files.core.docs

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DocxWriter {

    private fun xmlEscape(text: String): String {
        val out = StringBuilder(text.length + 16)
        for (c in text) {
            when (c) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&apos;")
                else -> if (c.code >= 0xfffe || c.code < 0x20 && c != '\n' && c != '\r' && c != '\t') out.append(' ') else out.append(c)
            }
        }
        return out.toString()
    }

    private fun contentTypes(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/><Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/><Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/></Types>"""

    private fun rels(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/><Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties" Target="docProps/app.xml"/></Relationships>"""

    private fun documentRels(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>"""

    private fun styles(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:asciiTheme="minorHAnsi" w:hAnsiTheme="minorHAnsi"/><w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="120" w:line="276" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style></w:styles>"""

    private fun coreProps(title: String): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><dc:title>${xmlEscape(title)}</dc:title><dc:creator>Solina Files</dc:creator><cp:lastModifiedBy>Solina Files</cp:lastModifiedBy></cp:coreProperties>"""

    private fun appProps(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties"><Application>Solina Files</Application></Properties>"""

    private fun rtl(line: String): Boolean {
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            when (Character.getDirectionality(cp)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun templates(title: String) = linkedMapOf(
        "[Content_Types].xml" to contentTypes(),
        "_rels/.rels" to rels(),
        "word/_rels/document.xml.rels" to documentRels(),
        "word/styles.xml" to styles(),
        "docProps/core.xml" to coreProps(title),
        "docProps/app.xml" to appProps(),
    )

    internal fun native(pages: List<List<String>>, title: String): ByteArray? {
        if (pages.size > 20_000 || pages.sumOf { it.size.toLong() } > 250_000 || title.length > 65536) return null
        // Worst case UTF-8 bytes per UTF-16 unit. Bound the entire request
        // before allocating temporary arrays or calling through JNI.
        val units = pages.sumOf { page -> page.sumOf { it.length.toLong() } }
        if (units > 5_000_000) return null
        val packet = ByteArrayOutputStream()
        java.io.DataOutputStream(packet).use { out ->
            fun text(s: String) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.writeInt(0x44585731)
            templates(title).values.forEach(::text)
            out.writeInt(pages.size)
            for (page in pages) {
                out.writeInt(page.size)
                for (line in page) {
                    out.writeBoolean(rtl(line))
                    text(line)
                }
            }
        }
        return ir.solina.files.core.nativebridge.NativeBridge.tryToolBytes(65,packet.toByteArray())
    }

    fun writeDocx(pages: List<List<String>>, title: String): ByteArray {
        if (ir.solina.files.BuildConfig.NATIVE_TOOLING) native(pages,title)?.let { return it }
        return jvm(pages,title)
    }

    internal fun jvm(pages: List<List<String>>, title: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name,text) in templates(title)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("word/document.xml"))
            val writer = zip.bufferedWriter(Charsets.UTF_8)
            writer.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
            for ((pageIndex, lines) in pages.withIndex()) {
                if (pageIndex > 0) writer.write("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
                for (line in lines) {
                    if (line.isEmpty()) { writer.write("<w:p/>"); continue }
                    writer.write("<w:p>")
                    if (rtl(line)) writer.write("<w:pPr><w:bidi/></w:pPr>")
                    writer.write("""<w:r><w:t xml:space="preserve">""")
                    var start = 0
                    for (i in line.indices) {
                        val c = line[i]
                        if (c != '\t' && c != '\r' && c != '\n') continue
                        writer.write(xmlEscape(line.substring(start,i)))
                        start = i+1
                        if (c == '\r' && line.getOrNull(i+1) == '\n') continue
                        writer.write(if (c == '\t') "</w:t><w:tab/>" else "</w:t><w:br/>")
                        writer.write("""<w:t xml:space="preserve">""")
                    }
                    writer.write(xmlEscape(line.substring(start)))
                    writer.write("</w:t></w:r></w:p>")
                }
            }
            writer.write("</w:body></w:document>")
            writer.flush()
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    fun writeDocxText(text: String, title: String): ByteArray {
        val pages = text.split("\n\n").map { it.split('\n') }
        return writeDocx(pages, title)
    }
}
