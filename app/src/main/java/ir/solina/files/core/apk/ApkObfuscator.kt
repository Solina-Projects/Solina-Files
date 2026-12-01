package ir.solina.files.core.apk

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.DexFileFactory
import ir.solina.files.R
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.build.BuildRun
import ir.solina.files.core.dex.DexIndex
import ir.solina.files.core.dex.DexPatcher
import ir.solina.files.core.dex.SmaliPatch
import ir.solina.files.core.i18n.tr
import java.io.File
import kotlin.random.Random

// Batch B2, gap 21 — APK obfuscation suite (honest subset).
//
// What is really done here, all on-device in Kotlin:
//
//   1. String encryption — every const-string of 4+ chars is replaced
//      by its XOR+hex ciphertext plus a call into an injected
//      Decryptor class, which restores the original value at runtime.
//      The key byte is random per APK. Static field initializers and
//      annotation values are NOT code, so they stay in plain text.
//   2. Control-flow obfuscation — an opaque-predicate junk block
//      (a branch that always jumps over dead code) is inserted before
//      up to two returns per method, using one extra local register.
//   3. Rename — private methods and fields of top-level classes get
//      short names (a, b, ...). Constructors, native methods,
//      @Keep members, synthetic ($, lambda) members and anything
//      referenced by invoke-custom / const-method-handle are kept.
//
// What is deliberately NOT claimed: Dex2C and VM-protect need native
// code generation and are not implemented; class rename is not done
// (it breaks the manifest, resources and reflection); full branch
// flattening is not done (the junk-block predicate above is the
// control-flow transform that is safe to do by text rewriting).
object ApkObfuscator {

    data class ObfuscateOptions(
        val stringEncryption: Boolean = true,
        val controlFlow: Boolean = true,
        val renameMembers: Boolean = true,
    )

    data class ObfuscateResult(
        val classes: Int,
        val dexes: Int,
        val stringsEncrypted: Int,
        val methodsHardened: Int,
        val membersRenamed: Int,
        val classesSkipped: Int,
    )

    private data class Rename(val owner: String, val oldName: String, val newName: String, val isField: Boolean)

    private val CONST_STRING = Regex("""^(\s*)const-string(?:/jumbo)?\s+([vp]\d+),\s+"((?:[^"\\]|\\.)*)"\s*$""")
    private val OWNER_REF = Regex("""(L[\w/$]+;)->""")
    private val INVOKE_CUSTOM_REF = Regex("""->([A-Za-z0-9_$<>]+)\(""")

    fun obfuscate(
        input: File,
        output: File,
        options: ObfuscateOptions = ObfuscateOptions(),
        log: BuildListener = BuildListener.NONE,
    ): ObfuscateResult {
        require(input.isFile) { tr(R.string.apk_error_not_a_file, input.name) }
        log.step(tr(R.string.dex_step_find))
        val container = DexFileFactory.loadDexContainer(input, null)
        val entries = container.dexEntryNames.filter { it.endsWith(".dex", ignoreCase = true) }
        if (entries.isEmpty()) throw java.io.IOException(tr(R.string.b2_obfus_no_dex, input.name))
        val allTypes = HashSet<String>()
        for (entry in entries) {
            val dex = container.getEntry(entry)?.dexFile ?: continue
            for (c in dex.classes) allTypes += c.type
        }
        log.info(tr(R.string.b2_obfus_found, BuildRun.number(allTypes.size), BuildRun.number(entries.size)))

        // Free type name for the injected decryptor.
        val decryptorType = if (options.stringEncryption) freeType("Lsolina/obfus/Decryptor;", allTypes) else ""
        val keyByte = Random.nextInt(1, 128)

        // Pass 1: build the rename map from class metadata, and collect
        // method names referenced by invoke-custom / const-method-handle
        // (lambdas, method references) so they are never renamed.
        val renames = ArrayList<Rename>()
        if (options.renameMembers) {
            val handleNames = HashSet<String>()
            for (entry in entries) {
                val dex = container.getEntry(entry)?.dexFile ?: continue
                for (def in dex.classes) {
                    val smali = DexIndex.disassemble(def)
                    for (line in smali.lines()) {
                        if (line.contains("invoke-custom") || line.contains("const-method-handle")) {
                            INVOKE_CUSTOM_REF.findAll(line).forEach { handleNames += it.groupValues[1] }
                        }
                    }
                }
            }
            for (entry in entries) {
                val dex = container.getEntry(entry)?.dexFile ?: continue
                for (def in dex.classes) {
                    if ('$' in def.type) continue
                    val takenMethods = def.methods.mapTo(HashSet()) { it.name }
                    val takenFields = def.fields.mapTo(HashSet()) { it.name }
                    for (m in def.methods) {
                        if (!AccessFlags.PRIVATE.isSet(m.accessFlags)) continue
                        if (AccessFlags.NATIVE.isSet(m.accessFlags)) continue
                        if (m.name == "<init>" || m.name == "<clinit>") continue
                        if ('$' in m.name) continue
                        if (m.name in handleNames) continue
                        if (m.annotations.any { it.type.contains("Keep") }) continue
                        renames += Rename(def.type, m.name, nextName(takenMethods), false)
                    }
                    for (f in def.fields) {
                        if (!AccessFlags.PRIVATE.isSet(f.accessFlags)) continue
                        if ('$' in f.name) continue
                        if (f.name == "serialVersionUID") continue
                        if (f.annotations.any { it.type.contains("Keep") }) continue
                        renames += Rename(def.type, f.name, nextName(takenFields), true)
                    }
                }
            }
            log.info(tr(R.string.b2_obfus_rename_plan, BuildRun.number(renames.size)))
        }
        val renamesByOwner = renames.groupBy { it.owner }

        var stringsEncrypted = 0
        var methodsHardened = 0

        val extras = if (options.stringEncryption) {
            mapOf(decryptorType to InjectedSmali.decryptorSmali(decryptorType, keyByte))
        } else {
            emptyMap()
        }
        val result = DexPatcher.rebuildApk(input, output, transform = { _, type, smali ->
            var text = smali
            if (options.renameMembers) text = applyRenames(type, text, renamesByOwner)
            if (options.stringEncryption && type != decryptorType) {
                text = encryptStrings(text, decryptorType, keyByte).also { stringsEncrypted += it.second }.first
            }
            if (options.controlFlow) {
                text = hardenControlFlow(text).also { methodsHardened += it.second }.first
            }
            if (text == smali) null else text
        }, extras = extras, log = log)
        return ObfuscateResult(
            classes = result.classesTotal,
            dexes = result.dexEntries,
            stringsEncrypted = stringsEncrypted,
            methodsHardened = methodsHardened,
            membersRenamed = renames.size,
            classesSkipped = result.classesSkipped,
        )
    }

    private fun freeType(base: String, taken: Set<String>): String {
        if (base !in taken) return base
        var n = 2
        while (true) {
            val candidate = base.removeSuffix(";") + n + ";"
            if (candidate !in taken) return candidate
            n++
        }
    }

    private fun nextName(taken: MutableSet<String>): String {
        var n = 0
        while (true) {
            val name = shortName(n++)
            if (name !in taken) {
                taken += name
                return name
            }
        }
    }

    private fun shortName(n: Int): String {
        var x = n
        val sb = StringBuilder()
        do {
            sb.append(('a'.code + (x % 26)).toChar())
            x /= 26
        } while (x > 0)
        return sb.toString()
    }

    internal fun applyRenames(type: String, smali: String, renamesByOwner: Map<String, List<Rename>>): String {
        if (renamesByOwner.isEmpty()) return smali
        var text = smali
        // References: only owners actually mentioned in this text.
        val owners = OWNER_REF.findAll(text).map { it.groupValues[1] }.toSet()
        for (owner in owners) {
            val list = renamesByOwner[owner] ?: continue
            for (r in list) {
                text = if (r.isField) {
                    text.replace("$owner->${r.oldName}:", "$owner->${r.newName}:")
                } else {
                    text.replace("$owner->${r.oldName}(", "$owner->${r.newName}(")
                }
            }
        }
        // Definitions of this class's own renamed members.
        val own = renamesByOwner[type] ?: return text
        for (r in own) {
            text = if (r.isField) {
                text.replace(Regex("""^(\.field[^\n]*\s)${Regex.escape(r.oldName)}:""", RegexOption.MULTILINE)) { m ->
                    m.groupValues[1] + r.newName + ":"
                }
            } else {
                text.replace(Regex("""^(\.method[^\n]*\s)${Regex.escape(r.oldName)}\(""", RegexOption.MULTILINE)) { m ->
                    m.groupValues[1] + r.newName + "("
                }
            }
        }
        return text
    }

    // Returns (new text, number of strings encrypted).
    internal fun encryptStrings(smali: String, decryptorType: String, keyByte: Int): Pair<String, Int> {
        var count = 0
        val out = StringBuilder(smali.length + 1024)
        for (line in smali.lines()) {
            val m = CONST_STRING.find(line)
            if (m == null) {
                out.append(line).append('\n')
                continue
            }
            val decoded = SmaliPatch.decodeSmaliString(m.groupValues[3])
            if (decoded.length < 4) {
                out.append(line).append('\n')
                continue
            }
            val bytes = decoded.toByteArray(Charsets.UTF_8)
            for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor keyByte).toByte()
            val hex = SmaliPatch.hexEncode(bytes)
            val indent = m.groupValues[1]
            val reg = m.groupValues[2]
            out.append(indent).append("const-string ").append(reg).append(", \"").append(hex).append("\"\n")
            out.append(indent).append("invoke-static {").append(reg).append("}, ").append(decryptorType).append("->d(Ljava/lang/String;)Ljava/lang/String;\n")
            out.append(indent).append("move-result-object ").append(reg).append('\n')
            count++
        }
        return out.toString().removeSuffix("\n") to count
    }

    // Returns (new text, number of methods hardened).
    internal fun hardenControlFlow(smali: String): Pair<String, Int> {
        var hardened = 0
        val lines = smali.lines()
        val out = SmaliPatch.rewriteMethods(lines) { method, body ->
            val returns = body.indices.filter { isReturn(body[it]) }
            if (returns.isEmpty() || method.localsIndex < 0) return@rewriteMethods null
            val targets = listOfNotNull(returns.firstOrNull(), returns.lastOrNull()).distinct()
            if (targets.isEmpty()) return@rewriteMethods null
            val base = SmaliPatch.bumpLocals(body, method, 1)
            if (base < 0) return@rewriteMethods null
            val reg = "v$base"
            // Insert from the last return backwards so indices stay valid.
            for ((k, at) in targets.sortedDescending().withIndex()) {
                val label = ":b2_cf_${targets.size - 1 - k}"
                val junk = listOf(
                    "    const/4 $reg, 0x0",
                    "    if-nez $reg, $label",
                    "    nop",
                    "    const/4 $reg, 0x1",
                    "    add-int/lit8 $reg, $reg, 0x1",
                    "    $label",
                )
                body.addAll(at, junk)
            }
            hardened++
            body
        }
        return out.joinToString("\n") to hardened
    }

    private fun isReturn(line: String): Boolean {
        val t = line.trim()
        return t == "return-void" ||
            t.startsWith("return-object ") ||
            t.startsWith("return-wide ") ||
            Regex("""^return\s+[vp]\d+$""").matches(t)
    }
}
