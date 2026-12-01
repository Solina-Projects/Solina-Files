package ir.solina.files.core.apk

import com.android.tools.smali.dexlib2.DexFileFactory
import ir.solina.files.R
import ir.solina.files.core.build.BuildListener
import ir.solina.files.core.dex.DexPatcher
import ir.solina.files.core.dex.SmaliPatch
import ir.solina.files.core.i18n.tr
import java.io.File
import java.io.IOException

// Batch B2, gap 22 — one-click APK mods.
//
// Each mod is a small, well-understood smali or manifest patch applied
// to a copy of the APK, which is then re-signed by the caller. The
// screen lets the user tick several mods and apply them in one run.
//
//   removeXposed   — boolean- and void-returning methods whose name or
//     body mentions Xposed get their body replaced by a stub that
//     returns false / nothing. Heuristic: only methods that actually
//     mention Xposed are touched, and only those two return types.
//   removePopup    — Dialog / AlertDialog / PopupWindow / DialogFragment
//     show calls become nops; a following move-result gets a null
//     instead. Builder.show() callers that use the returned dialog
//     will get null — that is the known limit of this mod.
//   stripLog       — android.util.Log v/d/i/w/e/wtf/println, Timber
//     v/d/i/w/e/wtf and PrintStream.println calls become nops; a
//     following move-result gets 0 instead. isLoggable is left alone.
//   noScreenshot   — FLAG_SECURE (0x2000) is added to the window of
//     every Activity subclass, right after super.onCreate().
//   crashLog       — an injected CrashLog class is installed as the
//     default uncaught exception handler from every Activity and
//     Application onCreate; it appends the stack trace to
//     getExternalFilesDir()/crash.log and forwards to the previous
//     handler.
//   renamePackage  — reuses ApkCloner (same code as Clone), then the
//     other ticked mods run on the renamed APK.
object ApkMods {

    data class ModsOptions(
        val removeXposed: Boolean = false,
        val removePopup: Boolean = false,
        val stripLog: Boolean = false,
        val noScreenshot: Boolean = false,
        val crashLog: Boolean = false,
        val newPackage: String? = null,
    ) {
        val anyPatch: Boolean get() = removeXposed || removePopup || stripLog || noScreenshot || crashLog
    }

    data class ModsResult(
        val classes: Int,
        val dexes: Int,
        val xposedStubbed: Int,
        val popupsRemoved: Int,
        val logCallsRemoved: Int,
        val activitiesSecured: Int,
        val crashLogInstalled: Int,
        val renamed: Boolean,
        val classesSkipped: Int,
    )

    private val XPOSED_REF = Regex("""(?i)(?<![a-z])xposed""")
    private val POPUP_INVOKE = Regex("""^(\s*)invoke-\w+\s+\{[^}]*\},\s*(L(?:android/app/(?:Dialog|AlertDialog(?:[$]Builder)?|DialogFragment)|androidx/appcompat/app/AlertDialog(?:[$]Builder)?|androidx/fragment/app/DialogFragment|android/widget/PopupWindow);)->(show|showAtLocation|showAsDropDown)\(""")
    private val LOG_INVOKE = Regex("""^(\s*)invoke-static\s+\{[^}]*\},\s*Landroid/util/Log;->(v|d|i|w|e|wtf|println)\(""")
    private val TIMBER_INVOKE = Regex("""^(\s*)invoke-static\s+\{[^}]*\},\s*Ltimber/log/Timber;->(v|d|i|w|e|wtf)\(""")
    private val PRINTLN_INVOKE = Regex("""^(\s*)invoke-\w+\s+\{[^}]*\},\s*Ljava/io/PrintStream;->println\(""")
    private val MOVE_RESULT = Regex("""^(\s*)move-result(?:-object|-wide)?\s+([vp]\d+)\s*$""")

    fun apply(
        input: File,
        output: File,
        options: ModsOptions,
        log: BuildListener = BuildListener.NONE,
    ): ModsResult {
        options.newPackage?.let { pkg ->
            ApkCloner.validatePackage(pkg)?.let { throw IllegalArgumentException(it) }
        }
        require(input.isFile) { tr(R.string.apk_error_not_a_file, input.name) }
        output.parentFile?.mkdirs()
        val work = File(output.parentFile, "mods-work-${System.nanoTime()}.apk")
        try {
            var renamed = false
            if (options.newPackage != null) {
                ApkCloner.clone(input, work, options.newPackage, null, null, log)
                renamed = true
            } else {
                input.copyTo(work, overwrite = true)
            }
            log.step(tr(R.string.dex_step_find))
            val container = DexFileFactory.loadDexContainer(work, null)
            val entries = container.dexEntryNames.filter { it.endsWith(".dex", ignoreCase = true) }
            if (entries.isEmpty()) throw IOException(tr(R.string.b2_obfus_no_dex, work.name))
            val superOf = HashMap<String, String>()
            val allTypes = HashSet<String>()
            for (entry in entries) {
                val dex = container.getEntry(entry)?.dexFile ?: continue
                for (c in dex.classes) {
                    allTypes += c.type
                    c.superclass?.let { superOf[c.type] = it }
                }
            }
            fun isSubclassOf(type: String, base: String): Boolean {
                var t: String? = type
                val seen = HashSet<String>()
                while (t != null && seen.add(t)) {
                    if (t == base) return true
                    t = superOf[t]
                }
                return false
            }
            val activityTypes = allTypes.filter { isSubclassOf(it, "Landroid/app/Activity;") }.toSet()
            val appTypes = allTypes.filter { isSubclassOf(it, "Landroid/app/Application;") }.toSet()
            val crashType = if (options.crashLog) freeType("Lsolina/obfus/CrashLog;", allTypes) else ""
            val handlerType = crashType.removeSuffix(";") + "\$Handler;"
            val extras = if (options.crashLog) InjectedSmali.crashLogSmali(crashType, handlerType) else emptyMap()

            var xposedStubbed = 0
            var popupsRemoved = 0
            var logCallsRemoved = 0
            var activitiesSecured = 0
            var crashLogInstalled = 0

            val result = DexPatcher.rebuildApk(work, output, transform = { _, type, smali ->
                var text = smali
                if (options.removeXposed) {
                    var stubbedInClass = 0
                    val lines = SmaliPatch.rewriteMethods(text.lines()) { m, b ->
                        stubXposedMethod(m, b)?.also { stubbedInClass++ }
                    }
                    val rewritten = lines.joinToString("\n")
                    if (rewritten != text) {
                        xposedStubbed += stubbedInClass
                        text = rewritten
                    }
                }
                if (options.removePopup || options.stripLog) {
                    val stripped = stripCalls(text, options.removePopup, options.stripLog)
                    popupsRemoved += stripped.second
                    logCallsRemoved += stripped.third
                    text = stripped.first
                }
                val isActivity = type in activityTypes
                val isApp = type in appTypes
                if ((options.noScreenshot && isActivity) || (options.crashLog && (isActivity || isApp))) {
                    val secure = options.noScreenshot && isActivity
                    val crash = if (options.crashLog) crashType else null
                    val lines = SmaliPatch.rewriteMethods(text.lines()) { m, b -> injectOnCreate(m, b, secure, crash) }
                    val rewritten = lines.joinToString("\n")
                    if (rewritten != text) {
                        if (secure) activitiesSecured++
                        if (crash != null) crashLogInstalled++
                        text = rewritten
                    }
                }
                if (text == smali) null else text
            }, extras = extras, log = log)
            return ModsResult(
                classes = result.classesTotal,
                dexes = result.dexEntries,
                xposedStubbed = xposedStubbed,
                popupsRemoved = popupsRemoved,
                logCallsRemoved = logCallsRemoved,
                activitiesSecured = activitiesSecured,
                crashLogInstalled = crashLogInstalled,
                renamed = renamed,
                classesSkipped = result.classesSkipped,
            )
        } finally {
            work.delete()
        }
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

    internal fun stubXposedMethod(method: SmaliPatch.SmaliMethod, body: MutableList<String>): List<String>? {
        if (method.returnType != "Z" && method.returnType != "V") return null
        if (!XPOSED_REF.containsMatchIn(method.name) && !XPOSED_REF.containsMatchIn(body.joinToString("\n"))) return null
        val kept = ArrayList<String>()
        var hasLocals = false
        var i = 0
        while (i < body.size) {
            val line = body[i]
            val t = line.trim()
            when {
                t.startsWith(".annotation") -> {
                    kept += line
                    i++
                    while (i < body.size) {
                        kept += body[i]
                        if (body[i].trim() == ".end annotation") break
                        i++
                    }
                }
                t.startsWith(".param") || t == ".end param" -> kept += line
                t.startsWith(".locals") || t.startsWith(".registers") -> {
                    kept += "    .locals 1"
                    hasLocals = true
                }
                t.startsWith(".prologue") -> kept += line
                else -> Unit
            }
            i++
        }
        if (!hasLocals) kept.add(0, "    .locals 1")
        if (method.returnType == "Z") {
            kept += "    const/4 v0, 0x0"
            kept += "    return v0"
        } else {
            kept += "    return-void"
        }
        return kept
    }

    // Returns (new text, popups removed, log calls removed).
    internal fun stripCalls(smali: String, popup: Boolean, stripLog: Boolean): Triple<String, Int, Int> {
        val lines = smali.lines()
        val out = ArrayList<String>(lines.size)
        var popups = 0
        var logs = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val popupMatch = if (popup) POPUP_INVOKE.find(line) else null
            val logMatch = if (stripLog) (LOG_INVOKE.find(line) ?: TIMBER_INVOKE.find(line) ?: PRINTLN_INVOKE.find(line)) else null
            if (popupMatch == null && logMatch == null) {
                out += line
                i++
                continue
            }
            val indent = (popupMatch ?: logMatch)!!.groupValues[1]
            out += indent + "nop"
            if (popupMatch != null) popups++ else logs++
            i++
            var j = i
            while (j < lines.size && lines[j].trim().startsWith(".line")) {
                out += lines[j]
                j++
            }
            if (j < lines.size) {
                val m = MOVE_RESULT.find(lines[j])
                if (m != null) {
                    out += m.groupValues[1] + "const/4 " + m.groupValues[2] + ", 0x0"
                    j++
                }
            }
            i = j
        }
        return Triple(out.joinToString("\n"), popups, logs)
    }

    internal fun injectOnCreate(
        method: SmaliPatch.SmaliMethod,
        body: MutableList<String>,
        secure: Boolean,
        crashType: String?,
    ): List<String>? {
        if (method.name != "onCreate" || method.returnType != "V") return null
        val superIdx = body.indexOfFirst { it.contains("invoke-super") && it.contains("->onCreate(") }
        if (superIdx < 0) return null
        if (secure) {
            val base = SmaliPatch.bumpLocals(body, method, 2)
            if (base < 0) return null
            val w = "v$base"
            val f = "v${base + 1}"
            body.addAll(
                superIdx + 1,
                listOf(
                    "    invoke-virtual {p0}, Landroid/app/Activity;->getWindow()Landroid/view/Window;",
                    "    move-result-object $w",
                    "    const/16 $f, 0x2000",
                    "    invoke-virtual {$w, $f}, Landroid/view/Window;->addFlags(I)V",
                ),
            )
        }
        if (crashType != null) {
            val at = body.indexOfFirst { it.contains("invoke-super") && it.contains("->onCreate(") }
            body.add(at + 1, "    invoke-static {p0}, $crashType;->init(Landroid/content/Context;)V")
        }
        return body
    }
}
