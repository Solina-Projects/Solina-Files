package ir.solina.files.core.native

import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Batch B1, gap 13 — native library (.so) patcher at the APK level.
 *
 * Flow: list the .so entries of an APK -> extract one -> inspect/patch it
 * with [ElfFile] -> write the patched .so back into the APK ([ZipEditor],
 * which keeps .so entries uncompressed, as Android requires).
 *
 * Like every APK edit, patching a .so breaks the APK signature: a patched
 * APK must be re-signed before Android will install it (the UI offers the
 * existing Sign flow right after saving). The original APK is only
 * replaced after the patched library is fully written; a failed patch
 * leaves it untouched.
 */
object SoPatcher {

    data class NativeLib(
        val entry: String, // lib/arm64-v8a/libfoo.so
        val abi: String,
        val name: String,
        val size: Long,
        val compressedSize: Long,
    )

    /** All .so entries of [apk], grouped by ABI in the order stored. */
    fun listLibraries(apk: File): List<NativeLib> {
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        return ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.startsWith("lib/") && it.name.endsWith(".so") && !it.isDirectory }
                .map { e ->
                    val parts = e.name.split('/')
                    NativeLib(
                        entry = e.name,
                        abi = parts.getOrNull(1) ?: "",
                        name = e.name.substringAfterLast('/'),
                        size = e.size,
                        compressedSize = e.compressedSize,
                    )
                }.toList()
        }
    }

    /** Extract one library entry to [dir] and return the extracted file. */
    fun extract(apk: File, entry: String, dir: File): File {
        val out = File(dir.apply { mkdirs() }, entry.substringAfterLast('/'))
        ZipFile(apk).use { zip ->
            val e = zip.getEntry(entry)
                ?: throw IOException(tr(R.string.b1_so_no_entry, entry, apk.name))
            zip.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out
    }

    /**
     * Apply [patches] to [entry] inside [apk]. Returns the patched size.
     * The .so is extracted to a temp file, patched in memory, and written
     * back with [ZipEditor.put] (STORE method, as Android expects for .so).
     */
    fun patch(apk: File, entry: String, patches: List<ElfFile.Patch>, tempDir: File, log: BuildListener = BuildListener.NONE): Long {
        require(patches.isNotEmpty()) { tr(R.string.b1_so_no_patches) }
        require(apk.isFile) { tr(R.string.apk_error_not_a_file, apk.name) }
        log.step(tr(R.string.b1_so_step_extract, entry.substringAfterLast('/')))
        val dir = File(tempDir, "so").apply { mkdirs() }
        val extracted = extract(apk, entry, dir)
        val bytes = extracted.readBytes()
        if (!ElfFile.isElf(bytes)) throw IOException(tr(R.string.b1_so_not_elf, extracted.name))
        log.step(tr(R.string.b1_so_step_patch))
        val patched = ElfFile.applyPatches(bytes, patches)
        log.info(tr(R.string.b1_so_patched_bytes, patches.size, BuildRun.size(patched.size.toLong())))
        extracted.writeBytes(patched)
        log.step(tr(R.string.dex_step_write_apk))
        ZipEditor.put(apk, entry, extracted)
        log.info(tr(R.string.b1_manifest_stored, apk.name, BuildRun.size(apk.length())))
        return patched.size.toLong()
    }
}
