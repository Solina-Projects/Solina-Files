package ir.solina.files.core.apk

import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.res.AxmlCodec
import ir.solina.files.core.res.AxmlDecoder
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Batch B1, gap 32 — Manifest editor.
 *
 * Files previously had only read-only manifest info ([ApkManifestInfo]) plus
 * the AXML *encoder* ([AxmlCodec]). This closes the loop:
 *
 *   decode (binary AXML -> readable XML text, [AxmlDecoder])
 *   -> edit as text in the UI
 *   -> encode ([AxmlCodec]) -> write back into the APK ([ZipEditor]).
 *
 * Editing the manifest breaks the APK signature, so a saved APK always
 * needs re-signing before Android will install it — the UI says so and
 * offers the existing Sign flow right after saving. The original file is
 * only replaced after the new manifest encodes cleanly; a broken XML
 * leaves the APK untouched ([AxmlCodec] throws with a line number).
 */
object ManifestEditor {

    const val ENTRY = "AndroidManifest.xml"

    /** Decode the manifest of [apk] to readable XML text. */
    fun decode(apk: File): String {
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        val bytes = ZipFile(apk).use { zip ->
            val entry = zip.getEntry(ENTRY)
                ?: throw IOException(tr(R.string.b1_manifest_no_entry, apk.name))
            zip.getInputStream(entry).use { it.readBytes() }
        }
        return AxmlDecoder.decode(bytes)
    }

    /** True when [apk] contains an AndroidManifest.xml entry at all. */
    fun hasManifest(apk: File): Boolean = runCatching {
        ZipFile(apk).use { it.getEntry(ENTRY) != null }
    }.getOrDefault(false)

    /**
     * Encode [xmlText] and write it back into [apk] as AndroidManifest.xml.
     * Throws [ir.solina.files.core.res.AxmlEncodeException] (with a line
     * number) when the XML is invalid — the APK is untouched in that case.
     */
    fun save(apk: File, xmlText: String, tempDir: File, log: BuildListener = BuildListener.NONE) {
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        log.step(tr(R.string.b1_manifest_step_encode))
        val bytes = AxmlCodec.encodeForApk(xmlText, apk)
        log.info(BuildRun.size(bytes.size.toLong()))
        val tmp = File.createTempFile("manifest", ".xml", tempDir.apply { mkdirs() })
        try {
            tmp.writeBytes(bytes)
            log.step(tr(R.string.dex_step_write_apk))
            ZipEditor.put(apk, ENTRY, tmp)
            log.info(tr(R.string.b1_manifest_stored, apk.name, BuildRun.size(apk.length())))
        } finally {
            tmp.delete()
        }
    }
}
