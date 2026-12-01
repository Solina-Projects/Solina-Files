package ir.solina.files.core.apk

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.VersionMap
import com.android.tools.smali.dexlib2.dexbacked.DexBackedClassDef
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.reandroid.apk.ApkModule
import com.reandroid.arsc.chunk.xml.ResXmlElement
import ir.solina.files.R
import ir.solina.files.core.archive.ZipEditor
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.util.Formatters
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Offline Jiagu unpacker (MP Manager gap 12, unpack half), following the
 * MP Manager method from `docs/jiagu-unpacker.md`:
 *
 *  1. validate + de-duplicate the dumped dexes (dexlib2 parse), drop
 *     stub-only / tiny helper dexes;
 *  2. locate the real Application class by walking superclass chains;
 *  3. NOP-patch every injected `Lcom/stub/StubApp;->…` hook invocation in the
 *     binary dex model — each removed invoke becomes the same number of
 *     1-unit NOPs, so try/catch and debug addresses stay valid; the
 *     `move-result` consuming `getOrigApplicationContext()` is NOPed too
 *     (without the packer the context is already the real one);
 *  4. point the manifest `application android:name` at the real class with
 *     the app's own reandroid AXML stack, and drop injected providers whose
 *     class name is pure obfuscation noise (`o`/`O`/`0`/`_` only);
 *  5. rebuild the zip: drop old dexes, `assets/libjiagu*` and signature
 *     files, add the rewritten dexes.
 *
 * The output APK is NOT signed: sign it with the app's normal APK signer
 * before installing. `.so` files are kept (harmless once the stub is gone).
 */
object JiaguUnpacker {

    private val OLD_DEX = Regex("(?i)^classes[0-9]*\\.dex$")
    private val JIAGU_ASSET = Regex("(?i)^assets/libjiagu.*")
    private val SIGNATURE = Regex("(?i)^META-INF/(MANIFEST\\.MF|.*\\.(SF|RSA|DSA|EC))$")
    private val JUNK_PROVIDER_NAME = Regex("^[oO0_.]{8,}$")

    data class Result(
        val apk: File,
        val applicationClass: String,
        val dexCount: Int,
        val nopPatched: Int,
        val removedProviders: Int,
        val log: List<String>,
    )

    private class LoadedDex(
        val name: String,
        val bytes: ByteArray,
        val sha1: String,
        val dex: DexBackedDexFile,
        val classes: List<DexBackedClassDef>,
        val stub: Boolean,
    )

    fun unpack(apk: File, dumpDexes: List<File>, outDir: File, log: BuildListener = BuildListener.NONE): Result {
        val lines = ArrayList<String>()
        val emit: (String) -> Unit = { line -> lines += line; log.info(line) }
        log.step(tr(R.string.b1_jiagu_unpacking))

        val stubName = JiaguDetector.manifestApplication(apk)
            ?.takeIf { it == JiaguDetector.STUB_APP_JAVA || it == JiaguDetector.STUB_APP_ALT_JAVA }
            ?: throw IOException(tr(R.string.b1_jiagu_not_jiagu))
        emit(tr(R.string.b1_jiagu_orig_app, stubName))

        val dexes = loadAndClassify(dumpDexes, emit)
        if (dexes.isEmpty()) throw IOException(tr(R.string.b1_jiagu_no_dump_dexes))
        val appClasses = findRealApplications(dexes, emit)
        if (appClasses.isEmpty()) throw IOException(tr(R.string.b1_jiagu_no_app_class))
        val appClass = appClasses[0]
        val appJavaName = descriptorToJava(appClass)
        emit(tr(R.string.b1_jiagu_app_class, appJavaName))

        val patched = intArrayOf(0)
        val rewritten = ArrayList<ByteArray>()
        for (ld in dexes) {
            try {
                rewritten += rewriteDex(ld, patched, emit)
            } catch (e: Exception) {
                emit(tr(R.string.b1_jiagu_rewrite_failed, ld.name, e.message ?: e.javaClass.simpleName))
            }
        }
        if (rewritten.isEmpty()) throw IOException(tr(R.string.b1_jiagu_all_rewrite_failed))
        emit(tr(R.string.b1_jiagu_nop_patched, patched[0]))

        // Manifest: point the application at the real class.
        outDir.mkdirs()
        val tmpDir = File(outDir, "unjiagu-tmp-${System.nanoTime()}").apply { mkdirs() }
        val manifestTmp = File(tmpDir, "AndroidManifest.xml")
        val removedProviders = ApkModule.loadApkFile(apk).use { module ->
            val manifest = module.androidManifest
                ?: throw IOException(tr(R.string.b1_jiagu_no_manifest))
            manifest.setApplicationClassName(appJavaName)
            val appEl = manifest.applicationElement
                ?: throw IOException(tr(R.string.b1_jiagu_no_manifest))
            @Suppress("DEPRECATION")
            val junk = appEl.listElements("provider")
                .filterIsInstance<ResXmlElement>()
                .filter { isJunkProvider(it) }
            var removed = 0
            if (junk.isNotEmpty()) {
                appEl.removeElementsIf { el ->
                    el is ResXmlElement && el.name == "provider" && isJunkProvider(el)
                }
                removed = junk.size
                emit(tr(R.string.b1_jiagu_removed_providers, removed))
            }
            manifest.refreshFull()
            manifest.writeBytes(manifestTmp)
            removed
        }
        emit(tr(R.string.b1_jiagu_manifest_app, appJavaName))

        // Rebuild the zip.
        val outFile = FsUtil.uniqueSibling(File(outDir, apk.nameWithoutExtension + "_unjiagu.apk"), false)
        apk.copyTo(outFile, overwrite = false)
        try {
            val toDelete = ZipFile(apk).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { name ->
                    OLD_DEX.matches(name) || JIAGU_ASSET.matches(name) || SIGNATURE.matches(name) ||
                        name == "stamp-cert-sha256" || name == "AndroidManifest.xml"
                }.toList()
            }
            if (toDelete.isNotEmpty()) {
                ZipEditor.delete(outFile, toDelete)
                toDelete.forEach { emit(tr(R.string.b1_jiagu_removed_entry, it)) }
            }
            ZipEditor.put(outFile, "AndroidManifest.xml", manifestTmp)
            val dexMap = LinkedHashMap<String, File>()
            rewritten.forEachIndexed { i, bytes ->
                val dexName = if (i == 0) "classes.dex" else "classes${i + 1}.dex"
                val dexTmp = File(tmpDir, dexName).apply { writeBytes(bytes) }
                dexMap[dexName] = dexTmp
                emit(tr(R.string.b1_jiagu_added_dex, dexName, Formatters.size(bytes.size.toLong())))
            }
            ZipEditor.putAll(outFile, dexMap)
        } finally {
            FsUtil.deleteRecursively(tmpDir)
        }
        emit(tr(R.string.b1_jiagu_output_apk, outFile.name) + " · " + Formatters.size(outFile.length()))
        emit(tr(R.string.b1_jiagu_unsigned))
        return Result(outFile, appJavaName, rewritten.size, patched[0], removedProviders, lines)
    }

    private fun loadAndClassify(files: List<File>, emit: (String) -> Unit): List<LoadedDex> {
        val seen = HashSet<String>()
        val bySha = LinkedHashMap<String, LoadedDex>()
        var index = 0
        for (f in files) {
            if (!f.isFile || f.length() < 112 || f.length() > 200L * 1024 * 1024) continue
            val bytes = try {
                f.readBytes()
            } catch (e: Exception) {
                emit(tr(R.string.b1_jiagu_skip_unreadable, f.name, e.message ?: e.javaClass.simpleName))
                continue
            }
            if (!JiaguDumper.isDexHeader(bytes)) continue
            val sha = try {
                MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            } catch (e: Exception) {
                f.name + "-" + bytes.size
            }
            if (!seen.add(sha)) {
                emit(tr(R.string.b1_jiagu_skip_duplicate, f.name))
                continue
            }
            val dex: DexBackedDexFile
            val classes: List<DexBackedClassDef>
            try {
                dex = DexBackedDexFile(Opcodes.forApi(dexApi(bytes)), bytes)
                classes = dex.classes.toList()
                // dexlib2 resolves strings lazily — force a full parse now so
                // a corrupted dump dex is rejected here, not mid-unpack.
                for (cd in classes) {
                    cd.type
                    cd.superclass
                }
            } catch (e: Exception) {
                emit(tr(R.string.b1_jiagu_skip_invalid, f.name, e.message ?: e.javaClass.simpleName))
                continue
            }
            val allStub = classes.isNotEmpty() && classes.all { c ->
                c.type.startsWith("Lcom/stub/") || c.type.startsWith("Lcom/qihoo/jiagu/")
            }
            bySha[sha] = LoadedDex("dump#${++index} (${f.name})", bytes, sha, dex, classes, allStub)
        }
        val kept = ArrayList<LoadedDex>()
        for (ld in bySha.values) {
            if (ld.classes.size < 3 && ld.classes.none { it.superclass == "Landroid/app/Application;" }) {
                emit(tr(R.string.b1_jiagu_drop_tiny, ld.name, ld.classes.size.toString()))
                continue
            }
            if (ld.stub) {
                emit(tr(R.string.b1_jiagu_drop_stub, ld.name, ld.classes.size.toString()))
                continue
            }
            kept += ld
            emit(tr(R.string.b1_jiagu_kept_dex, ld.name, ld.classes.size.toString(), Formatters.size(ld.bytes.size.toLong())))
        }
        // Largest first: biggest dex becomes classes.dex (stable multidex order).
        kept.sortByDescending { it.bytes.size }
        return kept
    }

    private fun findRealApplications(dexes: List<LoadedDex>, emit: (String) -> Unit): List<String> {
        val superMap = LinkedHashMap<String, String>()
        val accessMap = HashMap<String, Int>()
        for (ld in dexes) {
            for (c in ld.classes) {
                try {
                    if (c.superclass != null && !superMap.containsKey(c.type)) {
                        superMap[c.type] = c.superclass!!
                        accessMap[c.type] = c.accessFlags
                    }
                } catch (e: Exception) {
                    emit(tr(R.string.b1_jiagu_skip_class, ld.name, e.message ?: e.javaClass.simpleName))
                }
            }
        }
        val candidates = ArrayList<String>()
        for (type in superMap.keys) {
            var t: String? = type
            var hops = 0
            while (t != null && hops++ < 32) {
                if (t == "Landroid/app/Application;") {
                    candidates += type
                    break
                }
                t = superMap[t]
            }
        }
        val concrete = ArrayList<String>()
        for (c in candidates) {
            val lower = c.lowercase()
            if (lower.contains("stub") || lower.contains("qihoo") || lower.contains("jiagu")) continue
            val flags = accessMap.getOrDefault(c, 0)
            val isAbstract = flags and 0x0400 != 0 || flags and 0x0200 != 0
            if (!isAbstract) concrete += c
        }
        // Prefer the topmost concrete class: one no other candidate extends.
        for (c in concrete) {
            var extended = false
            for (other in concrete) {
                if (other == c) continue
                var t: String? = other
                var hops = 0
                while (t != null && hops++ < 32) {
                    t = superMap[t]
                    if (c == t) {
                        extended = true
                        break
                    }
                }
                if (extended) break
            }
            if (!extended) return listOf(c)
        }
        return concrete
    }

    /**
     * NOP-patch injected StubApp hook calls. Every removed invoke is replaced
     * with the same number of 1-unit NOPs so following code addresses
     * (try blocks, debug items) stay valid.
     */
    private fun rewriteDex(ld: LoadedDex, patched: IntArray, emit: (String) -> Unit): ByteArray {
        val pool = DexPool(Opcodes.forApi(dexApi(ld.bytes)))
        var dexModified = false
        for (classDef in ld.classes) {
            var changed = false
            val direct = classDef.directMethods.map { m ->
                rewriteMethod(m, patched).also { if (it !== m) changed = true }
            }
            val virtual = classDef.virtualMethods.map { m ->
                rewriteMethod(m, patched).also { if (it !== m) changed = true }
            }
            if (changed) {
                dexModified = true
                pool.internClass(
                    ImmutableClassDef(
                        classDef.type, classDef.accessFlags, classDef.superclass,
                        classDef.interfaces, classDef.sourceFile, classDef.annotations,
                        classDef.staticFields, classDef.instanceFields, direct, virtual,
                    ),
                )
            } else {
                pool.internClass(classDef)
            }
        }
        if (dexModified) emit(tr(R.string.b1_jiagu_patched_dex, ld.name))
        val store = MemoryDataStore()
        pool.writeTo(store)
        return store.data.copyOf(store.size)
    }

    private fun rewriteMethod(m: Method, patched: IntArray): Method {
        val impl: MethodImplementation = m.implementation ?: return m
        val outIns = ArrayList<Instruction>()
        var modified = false
        var skipMoveResult = false
        for (ins in impl.instructions) {
            if (skipMoveResult) {
                if (isMoveResult(ins)) {
                    addNops(outIns, ins.codeUnits)
                    skipMoveResult = false
                    modified = true
                    patched[0]++
                    continue
                }
            }
            if (ins is ReferenceInstruction) {
                val ref = ins.reference
                if (ref is MethodReference && ref.definingClass == JiaguDetector.STUB_APP_DESCRIPTOR) {
                    addNops(outIns, ins.codeUnits)
                    modified = true
                    patched[0]++
                    if (ref.returnType != "V") skipMoveResult = true
                    continue
                }
                if (ref is FieldReference && ref.definingClass == JiaguDetector.STUB_APP_DESCRIPTOR) {
                    addNops(outIns, ins.codeUnits)
                    modified = true
                    patched[0]++
                    continue
                }
            }
            outIns += ins
        }
        if (!modified) return m
        val newImpl = ImmutableMethodImplementation(impl.registerCount, outIns, impl.tryBlocks, impl.debugItems)
        return ImmutableMethod(
            m.definingClass, m.name, m.parameters, m.returnType, m.accessFlags,
            m.annotations, m.hiddenApiRestrictions, newImpl,
        )
    }

    private fun isMoveResult(ins: Instruction): Boolean =
        ins.opcode == Opcode.MOVE_RESULT ||
            ins.opcode == Opcode.MOVE_RESULT_WIDE ||
            ins.opcode == Opcode.MOVE_RESULT_OBJECT

    private fun addNops(out: MutableList<Instruction>, codeUnits: Int) {
        repeat(maxOf(1, codeUnits)) { out += ImmutableInstruction10x(Opcode.NOP) }
    }

    private fun isJunkProvider(el: ResXmlElement): Boolean {
        val name = el.searchAttributeByName("android:name")?.valueString
            ?: el.searchAttributeByName("name")?.valueString
            ?: return false
        return JUNK_PROVIDER_NAME.matches(name)
    }

    fun descriptorToJava(descriptor: String): String {
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            return descriptor.substring(1, descriptor.length - 1).replace('/', '.')
        }
        return descriptor
    }

    /** Dex version from the `dex\n0XY` magic, mapped to an API level. */
    private fun dexApi(bytes: ByteArray): Int {
        val version = (bytes[4].toInt() - '0'.code) * 100 +
            (bytes[5].toInt() - '0'.code) * 10 +
            (bytes[6].toInt() - '0'.code)
        return VersionMap.mapDexVersionToApi(version)
    }
}
