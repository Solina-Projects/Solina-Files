package ir.solina.files.core.dex

import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException

// Batch B2 — whole-APK smali patch engine.
//
// The safe way to patch an APK on-device: disassemble each class to
// smali text, let the caller rewrite the text, reassemble ONLY the
// changed classes, and merge them back into the untouched original
// dex. A class that fails to reassemble is kept as-is (with a warning)
// instead of breaking the whole build, and the APK is only ever
// written after every dex has been rebuilt in a temp file.
object DexPatcher {

    data class DexPatchResult(
        val dexEntries: Int,
        val classesTotal: Int,
        val classesChanged: Int,
        val classesSkipped: Int,
        val extraClassesAdded: Int,
    )

    // Rebuilds [input] into [output] (a different file). [transform]
    // gets (dex entry, class type, smali text) and returns the new text
    // or null to leave the class alone. [extras] are extra classes
    // (type -> smali) added to the first dex only; a type that already
    // exists is skipped with a warning.
    fun rebuildApk(
        input: File,
        output: File,
        transform: (entryName: String, type: String, smali: String) -> String?,
        extras: Map<String, String> = emptyMap(),
        log: BuildListener = BuildListener.NONE,
    ): DexPatchResult {
        require(input.isFile) { tr(R.string.apk_error_not_a_file, input.name) }
        if (input.canonicalFile != output.canonicalFile) {
            output.parentFile?.mkdirs()
            input.copyTo(output, overwrite = true)
        }
        val container = DexFileFactory.loadDexContainer(output, null)
        val entries = container.dexEntryNames.filter { it.endsWith(".dex", ignoreCase = true) }
        if (entries.isEmpty()) throw IOException(tr(R.string.b2_obfus_no_dex, output.name))
        var total = 0
        var changed = 0
        var skipped = 0
        var extrasAdded = 0
        val workDir = File(output.parentFile, "dexpatch-${System.nanoTime()}").apply { mkdirs() }
        try {
            for ((dexIndex, entry) in entries.withIndex()) {
                val dex = container.getEntry(entry)?.dexFile ?: continue
                val api = DexIndex.apiOf(dex)
                log.step(tr(R.string.b2_obfus_step_dex, entry))
                val replacements = HashMap<String, ClassDef>()
                for (def in dex.classes) {
                    total++
                    val smali = DexIndex.disassemble(def)
                    val edited = try {
                        transform(entry, def.type, smali)
                    } catch (e: Exception) {
                        log.warn(tr(R.string.b2_obfus_skip_class, DexClass(def.type).fqcn, e.message ?: e.javaClass.simpleName))
                        skipped++
                        null
                    } ?: continue
                    if (edited == smali) continue
                    val replacement = runCatching { assembleClasses(edited, api, def.type) }
                        .getOrNull()?.firstOrNull { it.type == def.type }
                    if (replacement == null) {
                        log.warn(tr(R.string.b2_obfus_skip_class, DexClass(def.type).fqcn, tr(R.string.b2_obfus_reassemble_failed)))
                        skipped++
                        continue
                    }
                    replacements[def.type] = replacement
                    changed++
                }
                val extraClasses = ArrayList<ClassDef>()
                if (dexIndex == 0 && extras.isNotEmpty()) {
                    val existing = dex.classes.mapTo(HashSet()) { it.type }
                    for ((type, text) in extras) {
                        if (type in existing) {
                            log.warn(tr(R.string.b2_obfus_extra_exists, DexClass(type).fqcn))
                            continue
                        }
                        val extra = runCatching { assembleClasses(text, api, type) }
                            .getOrNull()?.firstOrNull { it.type == type }
                        if (extra == null) {
                            log.warn(tr(R.string.b2_obfus_skip_class, DexClass(type).fqcn, tr(R.string.b2_obfus_reassemble_failed)))
                            continue
                        }
                        extraClasses += extra
                        extrasAdded++
                    }
                }
                if (replacements.isEmpty() && extraClasses.isEmpty()) continue
                val merged = LinkedHashSet<ClassDef>()
                for (c in dex.classes) merged += replacements[c.type] ?: c
                merged += extraClasses
                val tmpDex = File(workDir, "classes-$dexIndex.dex")
                DexFileFactory.writeDexFile(tmpDex.absolutePath, ImmutableDexFile(Opcodes.forApi(api), merged))
                ZipEditor.put(output, entry, tmpDex)
                log.info(entry + " · " + BuildRun.count(merged.size, "class", "classes"))
            }
        } finally {
            FsUtil.deleteRecursively(workDir)
        }
        return DexPatchResult(entries.size, total, changed, skipped, extrasAdded)
    }

    private fun assembleClasses(smali: String, api: Int, source: String): List<ClassDef> {
        val asm = SmaliAssembler(api)
        if (!asm.add(source, smali)) throw SmaliSyntaxException(asm.errorList.toList())
        return DexBackedDexFile(Opcodes.forApi(api), asm.build()).classes.toList()
    }
}
