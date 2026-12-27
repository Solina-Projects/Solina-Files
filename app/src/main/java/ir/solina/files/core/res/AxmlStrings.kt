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
object AxmlStrings {

    fun isXmlEntry(entry: String): Boolean {
        val e = entry.lowercase()
        return e.endsWith(".xml") && (e.startsWith("res/layout") || e.startsWith("res/menu") || e.startsWith("res/xml"))
    }

    private const val MAX_ENTRY = 32 * 1024 * 1024
    private const val MAX_TOTAL = 128L * 1024 * 1024
    private fun readEntry(zip: ZipFile, entry: java.util.zip.ZipEntry): ByteArray {
        require(entry.size in 1..MAX_ENTRY.toLong())
        return zip.getInputStream(entry).use { input ->
            val bytes = ByteArray(entry.size.toInt())
            java.io.DataInputStream(input).readFully(bytes)
            require(input.read() == -1)
            bytes
        }
    }

    /** Decode bounded layout/menu/XML entries; never read an unbounded ZIP member. */
    fun scan(apk: File): List<AxmlFileStrings> {
        val out = ArrayList<AxmlFileStrings>()
        ZipFile(apk).use { zip ->
            if (zip.size() > 50_000) throw IOException(tr(R.string.b2_translate_axml_limit))
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }
                .filter { isXmlEntry(it.name) }.toList()
            require(entries.map { it.name }.distinct().size == entries.size)
            var total = 0L
            for (entry in entries) {
                if (entry.size > MAX_ENTRY) throw IOException(tr(R.string.b2_translate_axml_limit))
                if (entry.size <= 0) continue
                total += entry.size
                if (total > MAX_TOTAL) throw IOException(tr(R.string.b2_translate_axml_limit))
                val bytes = runCatching { readEntry(zip,entry) }.getOrNull() ?: continue
                val text = runCatching { AxmlDecoder.decode(bytes) }.getOrNull() ?: continue
                if (text.length > AxmlLiteralText.MAX_UNITS) throw IOException(tr(R.string.b2_translate_axml_limit))
                val found = parse(entry.name,text)
                if (found.strings.isNotEmpty()) out += found
            }
        }
        return out
    }

    fun parse(entry: String,text: String): AxmlFileStrings = AxmlLiteralText.parse(entry,text)

    /** Replace the selected occurrence only, and reject a stale revision. */
    fun replaceValue(xmlText: String,item: AxmlString,newValue: String): String? =
        AxmlLiteralText.replace(xmlText,item,newValue)

    /**
     * Encode [xmlText] and write it back into [apk] as [entry].
     * Throws [AxmlEncodeException] (with a line number) when the XML is
     * invalid — the APK is untouched in that case.
     */
    fun save(apk: File, entry: String, xmlText: String, tempDir: File, log: BuildListener = BuildListener.NONE, expectedText: String? = null) {
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        require(isXmlEntry(entry) && entry.split('/').none { it.isEmpty() || it == "." || it == ".." } && '\\' !in entry)
        fun checkExpected() {
            if (expectedText == null) return
            val unchanged = ZipFile(apk).use { zip ->
                if (zip.size() > 50_000) throw IOException(tr(R.string.b2_translate_axml_limit))
                val matches = zip.entries().asSequence().filter { it.name == entry }.toList()
                matches.size == 1 && AxmlDecoder.decode(readEntry(zip,matches.single())) == expectedText
            }
            if (!unchanged) throw IOException(tr(R.string.arsc_invalid_value_short))
        }
        checkExpected()
        log.step(tr(R.string.b1_manifest_step_encode))
        val bytes = AxmlCodec.encodeForApk(xmlText, apk)
        log.info(BuildRun.size(bytes.size.toLong()))
        val tmp = File.createTempFile("axml", ".xml", tempDir.apply { mkdirs() })
        try {
            tmp.writeBytes(bytes)
            log.step(tr(R.string.dex_step_write_apk))
            checkExpected()
            ZipEditor.put(apk, entry, tmp)
            log.info(tr(R.string.b1_manifest_stored, apk.name, BuildRun.size(apk.length())))
        } finally {
            tmp.delete()
        }
    }

    fun escapeAttr(s: String): String = AxmlLiteralText.escape(s)
    fun unescape(s: String): String = AxmlLiteralText.unescape(s)
}
