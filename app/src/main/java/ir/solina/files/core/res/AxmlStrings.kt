package ir.solina.files.core.res

import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Batch B2, gap 37 — literal strings inside binary XML (AXML) files.
 *
 * Most app text lives in resources.arsc and is translated through
 * [ApkTranslator]. Some apps also hard-code text straight into layout,
 * menu or xml files (android:text="..."). Those strings never reach the
 * ARSC table, so this scans the decoded XML ([AxmlDecoder]) for literal
 * attribute values, and writes an edited file back by re-encoding the
 * whole XML text ([AxmlCodec.encodeForApk], the same pattern
 * [ir.solina.files.core.apk.ManifestEditor] uses for the manifest).
 *
 * Honest limits:
 * - Only literal values are listed; "@string/..." references are left
 *   alone because they already resolve through the ARSC translation.
 * - Re-encoding a layout that uses attributes the encoder cannot resolve
 *   fails with a line number and leaves the APK untouched, exactly like
 *   the manifest editor: the file is only replaced after a clean encode.
 */
data class AxmlString(
    val entry: String,
    val line: Int,
    val attribute: String,
    val value: String,
)

data class AxmlFileStrings(
    val entry: String,
    val text: String,
    val strings: List<AxmlString>,
)

object AxmlStrings {

    private val TEXT_ATTRIBUTES = setOf(
        "text", "hint", "title", "contentDescription", "label", "summary",
        "textOn", "textOff", "dialogTitle", "subtitle",
    )

    private val ATTR_PATTERN = Regex("""([A-Za-z0-9_:\-.]+)="([^"]*)"""")

    fun isXmlEntry(entry: String): Boolean {
        val e = entry.lowercase()
        return e.endsWith(".xml") && (e.startsWith("res/layout") || e.startsWith("res/menu") || e.startsWith("res/xml"))
    }

    /** Decode every layout/menu/xml entry of [apk] and collect literals. */
    fun scan(apk: File): List<AxmlFileStrings> {
        val out = ArrayList<AxmlFileStrings>()
        ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }
                .filter { isXmlEntry(it.name) }.toList()
            for (entry in entries) {
                val bytes = runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull() ?: continue
                val text = runCatching { AxmlDecoder.decode(bytes) }.getOrNull() ?: continue
                val found = parse(entry.name, text)
                if (found.strings.isNotEmpty()) out += found
            }
        }
        return out
    }

    /** Collect literal text attributes from one decoded XML document. */
    fun parse(entry: String, text: String): AxmlFileStrings {
        val found = ArrayList<AxmlString>()
        text.lineSequence().forEachIndexed { index, line ->
            for (m in ATTR_PATTERN.findAll(line)) {
                val attr = m.groupValues[1]
                val raw = m.groupValues[2]
                if (attr.substringAfter(':') !in TEXT_ATTRIBUTES) continue
                if (raw.isBlank()) continue
                if (raw.startsWith("@") || raw.startsWith("?")) continue
                found += AxmlString(entry, index + 1, attr, unescape(raw))
            }
        }
        return AxmlFileStrings(entry, text, found)
    }

    /**
     * Replace one literal in [xmlText]: the first occurrence of
     * attribute="oldValue". Returns null when the value is no longer
     * found (the file changed under us); the caller must not save then.
     */
    fun replaceValue(xmlText: String, item: AxmlString, newValue: String): String? {
        val needle = "${item.attribute}=\"${escapeAttr(item.value)}\""
        val idx = xmlText.indexOf(needle)
        if (idx < 0) return null
        return xmlText.substring(0, idx) + "${item.attribute}=\"${escapeAttr(newValue)}\"" +
            xmlText.substring(idx + needle.length)
    }

    /**
     * Encode [xmlText] and write it back into [apk] as [entry].
     * Throws [AxmlEncodeException] (with a line number) when the XML is
     * invalid — the APK is untouched in that case.
     */
    fun save(apk: File, entry: String, xmlText: String, tempDir: File, log: BuildListener = BuildListener.NONE) {
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        log.step(tr(R.string.b1_manifest_step_encode))
        val bytes = AxmlCodec.encodeForApk(xmlText, apk)
        log.info(BuildRun.size(bytes.size.toLong()))
        val tmp = File.createTempFile("axml", ".xml", tempDir.apply { mkdirs() })
        try {
            tmp.writeBytes(bytes)
            log.step(tr(R.string.dex_step_write_apk))
            ZipEditor.put(apk, entry, tmp)
            log.info(tr(R.string.b1_manifest_stored, apk.name, BuildRun.size(apk.length())))
        } finally {
            tmp.delete()
        }
    }

    /** Same escaping [AxmlDecoder] applies when it decodes attributes. */
    fun escapeAttr(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\n' -> append("&#10;")
            '\r' -> append("&#13;")
            '\t' -> append("&#9;")
            else -> append(c)
        }
    }

    fun unescape(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#10;", "\n")
        .replace("&#13;", "\r")
        .replace("&#9;", "\t")
        .replace("&amp;", "&")
}
