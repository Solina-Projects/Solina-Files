package ir.solina.files.core.rename

import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.fs.FileAccess
import ir.solina.files.core.fs.FileOperations
import ir.solina.files.core.fs.FsUtil
import ir.solina.files.core.fs.LocalFileAccess
import ir.solina.files.core.fs.OpProgress
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.model.SortBy
import ir.solina.files.core.model.SortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.Serializable
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.regex.PatternSyntaxException

@Serializable
data class RenameRule(
    val find: String = "",
    val replace: String = "",
    val regex: Boolean = false,
    val datePattern: String = DEFAULT_DATE_PATTERN,
) {
    companion object {
        const val DEFAULT_DATE_PATTERN = "yyyyMMdd_HHmmss"
    }
}

interface RenameInfo {
    fun exifTime(item: FileItem): Long? = null
    fun apk(item: FileItem): ApkInfo? = null

    companion object {
        val NONE = object : RenameInfo {}
    }
}

data class ApkInfo(val label: String, val packageName: String, val versionName: String, val versionCode: Long)

enum class RenameStatus {
    OK,

    UNCHANGED,

    INVALID,

    DUPLICATE,

    EXISTS,
}

data class RenamePreview(
    val item: FileItem,
    val newName: String,
    val status: RenameStatus,
    val message: String? = null,
)

data class RenamePlan(val entries: List<RenamePreview>, val error: String? = null) {
    val changes: List<RenamePreview> get() = entries.filter { it.status == RenameStatus.OK }
    val conflicts: Int get() = entries.count { it.status in BLOCKING }

    val canApply: Boolean get() = error == null && conflicts == 0 && changes.isNotEmpty()

    private companion object {
        val BLOCKING = setOf(RenameStatus.INVALID, RenameStatus.DUPLICATE, RenameStatus.EXISTS)
    }
}

enum class RenameOrder { CURRENT, NAME, DATE, SIZE }

object BatchRename {

    private val token = Regex("""\{(P|S|T|E|AN|AP|AV|AC|(z?)(\d{1,18}))\}""", RegexOption.IGNORE_CASE)
    private val dateToken = Regex("""\{[TE]\}""", RegexOption.IGNORE_CASE)

    fun ordered(items: List<FileItem>, order: RenameOrder, descending: Boolean): List<FileItem> {
        // CURRENT is a plain reversal; the keyed orders go native at the
        // same batch size as the preview analysis, with JVM fallback.
        if (order != RenameOrder.CURRENT && BuildConfig.NATIVE_TOOLING && items.size >= 128) {
            nativeOrdered(items, order, descending)?.let { return it }
        }
        val by = when (order) {
            RenameOrder.CURRENT -> return if (descending) items.reversed() else items
            RenameOrder.NAME -> SortBy.NAME
            RenameOrder.DATE -> SortBy.DATE
            RenameOrder.SIZE -> SortBy.SIZE
        }
        return items.sortedWith(SortOrder(by, descending, dirsFirst = false).comparator())
    }

    fun plan(
        items: List<FileItem>,
        rule: RenameRule,
        existing: Collection<String>,
        info: RenameInfo = RenameInfo.NONE,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): RenamePlan {
        val pattern = if (dateToken.containsMatchIn(rule.replace)) rule.datePattern.ifBlank { RenameRule.DEFAULT_DATE_PATTERN } else RenameRule.DEFAULT_DATE_PATTERN
        val dates = try {
            SimpleDateFormat(pattern, Locale.US).apply { this.timeZone = timeZone }
        } catch (e: IllegalArgumentException) {
            return RenamePlan(items.map { RenamePreview(it, it.name, RenameStatus.UNCHANGED) }, tr(R.string.files_rename_bad_date, e.message))
        }
        val regex = if (rule.regex && rule.find.isNotEmpty()) {
            try {
                Regex(rule.find)
            } catch (e: PatternSyntaxException) {
                return RenamePlan(items.map { RenamePreview(it, it.name, RenameStatus.UNCHANGED) }, tr(R.string.files_rename_bad_regex, e.description))
            }
        } else {
            null
        }

        val names = try {
            nativeNames(items, rule, regex, info, dates)
                ?: items.mapIndexed { i, item -> newName(rule, regex, item, i, items.size, info, dates) }
        } catch (e: RuntimeException) {
            return RenamePlan(items.map { RenamePreview(it, it.name, RenameStatus.UNCHANGED) }, tr(R.string.files_rename_bad_replacement, e.message))
        }

        val first = items.mapIndexed { i, item ->
            val name = names[i]
            val invalid = FileOperations.validateName(name)
            when {
                invalid != null -> RenamePreview(item, name, RenameStatus.INVALID, invalid)
                name == item.name -> RenamePreview(item, name, RenameStatus.UNCHANGED)
                else -> RenamePreview(item, name, RenameStatus.OK)
            }
        }
        if (BuildConfig.NATIVE_TOOLING && first.size >= 128) {
            nativePreview(first, existing)?.let { return it }
        }
        return jvmPreview(first, existing)
    }

    /**
     * Whole-batch name generation in Rust (tool op 98, subcommand 0), gated
     * like [nativePreview]. Kotlin precomputes only what needs Android/JVM:
     * formatted {T}/{E} dates and apk strings, and only when the template
     * contains those tokens, preserving the lazy exif/apk reads. Rust does
     * template expansion, numbering, slash/NUL sanitising and the plain
     * find/replace; for a regex rule it returns the expanded, quote-escaped
     * replacement and the Java regex still runs here. Null means JVM path.
     *
     * Exceptions from [info]/[dates] deliberately propagate into plan's
     * existing catch, as on the JVM path; they are sampled once per item
     * here instead of once per token occurrence.
     */
    internal fun nativeNames(
        items: List<FileItem>,
        rule: RenameRule,
        regex: Regex?,
        info: RenameInfo,
        dates: SimpleDateFormat,
    ): List<String>? {
        if (!BuildConfig.NATIVE_TOOLING || items.size < 128 || items.size > 250_000) return null
        if (rule.replace.length > 65535 || rule.find.length > 65535) return null
        if (items.any { it.name.length > 65535 }) return null
        var flags = 0
        for (match in token.findAll(rule.replace)) {
            when (match.groupValues[1].uppercase()) {
                "T" -> flags = flags or 1
                "E" -> flags = flags or 2
                "AN", "AP", "AV", "AC" -> flags = flags or 4
            }
        }
        val mode = when {
            rule.find.isEmpty() -> 0
            regex != null -> 2
            else -> 1
        }
        val buffer = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(buffer)
        fun text(value: String): Boolean {
            if (value.length > 65535 || buffer.size() + 4 + value.length * 2 > 32 * 1024 * 1024) return false
            out.writeInt(value.length)
            out.writeChars(value)
            return true
        }
        out.writeByte(0)
        out.writeByte(mode)
        out.writeByte(flags)
        out.writeInt(items.size)
        if (!text(rule.replace)) return null
        if (mode == 1 && !text(rule.find)) return null
        for (item in items) {
            if (!text(item.name)) return null
            out.writeByte(if (item.isDirectory) 1 else 0)
            if (flags and 1 != 0 && !text(dates.format(item.lastModified))) return null
            if (flags and 2 != 0 && !text(dates.format(info.exifTime(item) ?: item.lastModified))) return null
            if (flags and 4 != 0) {
                val apk = info.apk(item)
                if (!text(apk?.label.orEmpty()) || !text(apk?.packageName.orEmpty()) ||
                    !text(apk?.versionName.orEmpty()) || !text(apk?.versionCode?.toString().orEmpty())
                ) return null
            }
        }
        val bytes = NativeBridge.tryToolBytes(98, buffer.toByteArray()) ?: return null
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        val expanded = try {
            if (input.readInt() != items.size) return null
            val names = ArrayList<String>(items.size)
            repeat(items.size) {
                val length = input.readInt()
                if (length < 0 || length > 8_000_000 || length > input.available() / 2) return null
                val chars = CharArray(length)
                for (i in chars.indices) chars[i] = input.readChar()
                names.add(String(chars))
            }
            if (input.available() != 0) return null
            names
        } catch (e: java.io.IOException) {
            return null
        }
        // Regex replacement stays Java: $1-style references in the template
        // literal keep their meaning, token values arrived quote-escaped.
        return if (regex == null) expanded
        else items.mapIndexed { i, item -> regex.replace(item.name, expanded[i]) }
    }

    /**
     * [ordered] permutation from Rust (tool op 98, subcommand 1). The name
     * key is Kotlin's lowercase so its Unicode tables stay authoritative;
     * sorting is stable and descending flips only the comparison, matching
     * the reversed comparator. Null means JVM path.
     */
    internal fun nativeOrdered(items: List<FileItem>, order: RenameOrder, descending: Boolean): List<FileItem>? {
        if (items.size > 250_000) return null
        val buffer = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(buffer)
        out.writeByte(1)
        out.writeByte(
            when (order) {
                RenameOrder.CURRENT -> 0
                RenameOrder.NAME -> 1
                RenameOrder.DATE -> 2
                RenameOrder.SIZE -> 3
            }
        )
        out.writeByte(if (descending) 1 else 0)
        out.writeInt(items.size)
        for (item in items) {
            when (order) {
                RenameOrder.NAME -> {
                    val key = item.name.lowercase()
                    if (key.length > 65535 || buffer.size() + 4 + key.length * 2 > 32 * 1024 * 1024) return null
                    out.writeInt(key.length)
                    out.writeChars(key)
                }
                RenameOrder.DATE -> out.writeLong(item.lastModified)
                RenameOrder.SIZE -> out.writeLong(item.size)
                RenameOrder.CURRENT -> Unit
            }
        }
        val bytes = NativeBridge.tryToolBytes(98, buffer.toByteArray()) ?: return null
        if (bytes.size != items.size * 4) return null
        val input = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
        val seen = BooleanArray(items.size)
        val result = ArrayList<FileItem>(items.size)
        repeat(items.size) {
            val index = try {
                input.readInt()
            } catch (e: java.io.IOException) {
                return null
            }
            if (index !in items.indices || seen[index]) return null
            seen[index] = true
            result.add(items[index])
        }
        return result
    }

    internal fun nativePreview(first: List<RenamePreview>, existing: Collection<String>): RenamePlan? {
        if (first.size > 250_000 || existing.size > 250_000) return null
        // JVM cycle messages are keyed by path. Keep that behavior for repeated inputs.
        if (first.mapTo(HashSet()) { it.item.path }.size != first.size) return null
        val buffer = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(buffer)
        fun name(value: String): Boolean {
            if (value.length > 65535 || buffer.size() + 4 + value.length * 2 > 32 * 1024 * 1024) return false
            out.writeInt(value.length)
            out.writeChars(value)
            return true
        }
        out.writeInt(first.size)
        out.writeInt(existing.size)
        for (row in first) {
            val source = row.item.name
            if (!name(source) || !name(source.lowercase())) return null
            val change = row.status == RenameStatus.OK
            out.writeBoolean(change)
            if (change && !name(row.newName.lowercase())) return null
        }
        for (entry in existing) if (!name(entry) || !name(entry.lowercase())) return null
        val flags = NativeBridge.tryToolBytes(89, buffer.toByteArray()) ?: return null
        if (flags.size != first.size) return null
        return RenamePlan(first.mapIndexed { i, row ->
            val flag = flags[i].toInt()
            if (row.status != RenameStatus.OK && flag != 0) return null
            when (flag) {
                0 -> row
                1 -> row.copy(status = RenameStatus.DUPLICATE, message = tr(R.string.files_rename_duplicate))
                2 -> row.copy(status = RenameStatus.EXISTS, message = tr(R.string.files_name_exists))
                3 -> row.copy(message = tr(R.string.rename_cycle))
                else -> return null
            }
        })
    }

    internal fun jvmPreview(first: List<RenamePreview>, existing: Collection<String>): RenamePlan {
        val changing = first.filter { it.status == RenameStatus.OK }
        val counts = changing.groupingBy { it.newName.lowercase() }.eachCount()
        val vacated = changing.mapTo(HashSet()) { it.item.name }
        // Removing folded names would hide an unselected case variant on Linux.
        val occupied = existing.filterNot { it in vacated }.mapTo(HashSet()) { it.lowercase() }
        first.filter { it.status != RenameStatus.OK }.forEach { occupied += it.item.name.lowercase() }

        val entries = first.map { p ->
            if (p.status != RenameStatus.OK) return@map p
            val key = p.newName.lowercase()
            when {
                (counts[key] ?: 0) > 1 -> p.copy(status = RenameStatus.DUPLICATE, message = tr(R.string.files_rename_duplicate))
                key in occupied -> p.copy(status = RenameStatus.EXISTS, message = tr(R.string.files_name_exists))
                else -> p
            }
        }
        val cycles = groups(entries.filter { it.status == RenameStatus.OK })
            .filter { group -> group.size > 1 && group.map { it.item.name.lowercase() }.toSet() ==
                group.map { it.newName.lowercase() }.toSet() }
            .flatten().mapTo(HashSet()) { it.item.path }
        return RenamePlan(entries.map {
            if (it.item.path in cycles) it.copy(message = tr(R.string.rename_cycle)) else it
        })
    }

    private fun newName(
        rule: RenameRule,
        regex: Regex?,
        item: FileItem,
        index: Int,
        count: Int,
        info: RenameInfo,
        dates: SimpleDateFormat,
    ): String = when {
        rule.find.isEmpty() -> expand(rule.replace, item, index, count, info, dates) { it }
        regex != null -> regex.replace(item.name, expand(rule.replace, item, index, count, info, dates, Regex::escapeReplacement))
        else -> item.name.replace(rule.find, expand(rule.replace, item, index, count, info, dates) { it })
    }

    internal fun expand(
        template: String,
        item: FileItem,
        index: Int,
        count: Int,
        info: RenameInfo,
        dates: SimpleDateFormat,
        quote: (String) -> String,
    ): String {
        val (prefix, suffix) = split(item)
        val apk by lazy(LazyThreadSafetyMode.NONE) { info.apk(item) }
        return token.replace(template) { m ->
            val value = when (m.groupValues[1].uppercase()) {
                "P" -> prefix
                "S" -> suffix
                "T" -> dates.format(item.lastModified)
                "E" -> dates.format(info.exifTime(item) ?: item.lastModified)
                "AN" -> apk?.label.orEmpty()
                "AP" -> apk?.packageName.orEmpty()
                "AV" -> apk?.versionName.orEmpty()
                "AC" -> apk?.versionCode?.toString().orEmpty()
                else -> number(m.groupValues[3], padded = m.groupValues[2].isNotEmpty(), index, count) ?: return@replace m.value
            }
            quote(value.replace('/', '_').replace('\u0000', '_'))
        }
    }

    private fun number(digits: String, padded: Boolean, index: Int, count: Int): String? {
        val start = digits.toLongOrNull() ?: return null
        val value = start + index
        if (!padded) return value.toString()
        val largest = start + (count - 1).coerceAtLeast(0)
        val width = maxOf(digits.length, largest.toString().length)
        return value.toString().padStart(width, '0')
    }

    private fun split(item: FileItem): Pair<String, String> {
        val dot = item.name.lastIndexOf('.')
        return if (!item.isDirectory && dot > 0) item.name.substring(0, dot) to item.name.substring(dot) else item.name to ""
    }

    // Changes touching the same name must commit or roll back together.
    private fun groups(changes: List<RenamePreview>): List<List<RenamePreview>> {
        val owners = HashMap<String, MutableList<Int>>()
        changes.forEachIndexed { index, c ->
            owners.getOrPut(c.item.name.lowercase()) { mutableListOf() }.add(index)
            owners.getOrPut(c.newName.lowercase()) { mutableListOf() }.add(index)
        }
        val seen = BooleanArray(changes.size)
        val pending = ArrayDeque<Int>()
        return buildList {
            for (start in changes.indices) {
                if (seen[start]) continue
                val group = mutableListOf<RenamePreview>()
                pending.add(start)
                while (pending.isNotEmpty()) {
                    val i = pending.removeFirst()
                    if (seen[i]) continue
                    seen[i] = true
                    val c = changes[i]
                    group.add(c)
                    owners.remove(c.item.name.lowercase())?.let { pending.addAll(it) }
                    owners.remove(c.newName.lowercase())?.let { pending.addAll(it) }
                }
                add(group)
            }
        }
    }

    fun apply(
        plan: RenamePlan, access: FileAccess = LocalFileAccess, native: Boolean = BuildConfig.NATIVE_RENAME,
    ): Flow<OpProgress> = flow {
        require(plan.canApply) { "The rename plan has conflicts" }
        val changes = plan.changes
        val total = changes.size
        require(changes.map { it.item.parentPath }.distinct().size == 1)
        require(changes.map { it.item.path }.distinct().size == total)
        require(changes.map { it.newName.lowercase() }.distinct().size == total)
        require(changes.all { FileOperations.validateName(it.newName) == null && File(it.item.path).name == it.item.name })
        val failed = mutableListOf<String>()
        val created = mutableListOf<String>()
        val completed = mutableSetOf<String>()
        for (group in groups(changes)) {
            val processed = created.size + failed.size
            emit(OpProgress.Running(group.first().item.name, processed.toLong(), total.toLong(), processed, total))
            val paths = group.map { c ->
                val source = access.file(c.item.path)
                val parent = requireNotNull(source.parentFile)
                listOf(source, access.child(parent, c.newName), access.child(parent, ".solina-rename-${UUID.randomUUID()}"))
            }
            val fresh = group.indices.all { i ->
                val item = group[i].item
                val file = paths[i][0]
                FsUtil.exists(file, access) && access.isSymlink(file) == item.isSymlink &&
                    (item.isSymlink || (file.isDirectory == item.isDirectory &&
                        file.lastModified() == item.lastModified && (item.isDirectory || file.length() == item.size)))
            }
            val direct = group.size == 1 && !group.first().item.name.equals(group.first().newName, true)
            // Do not suspend while any entry is parked.
            val states = if (!fresh) IntArray(group.size) else {
                val result = if (native && access === LocalFileAccess) {
                    NativeBridge.tryRenameGroup(paths.flatMap { row -> row.map { it.absolutePath } }.toTypedArray(), direct)
                } else null
                result ?: renameWithAccess(paths, access, direct)
            }
            group.forEachIndexed { i, c ->
                when (states[i]) {
                    1 -> {
                        created += paths[i][1].absolutePath
                        completed += c.item.path
                    }
                    2 -> failed += tr(R.string.files_rename_left_as, c.item.name, paths[i][2].name)
                    else -> failed += c.item.name
                }
            }
        }
        emit(OpProgress.Finished(created.size, failed, created = created, completedSources = completed,
            renameFailures = failed))
    }.flowOn(Dispatchers.IO)

    private fun renameWithAccess(paths: List<List<File>>, access: FileAccess, direct: Boolean): IntArray {
        val states = IntArray(paths.size)
        val journal = mutableListOf<Triple<Int, Int, Int>>()
        fun move(i: Int, from: Int, to: Int): Boolean {
            val row = paths[i]
            return try {
                if (states[i] != from || FsUtil.exists(row[to], access) || !row[from].renameTo(row[to])) false
                else { states[i] = to; true }
            } catch (_: java.io.IOException) { false }
            catch (_: SecurityException) { false }
        }
        val phases = if (direct) listOf(0 to 1) else listOf(0 to 2, 2 to 1)
        for ((from, to) in phases) for (i in paths.indices) {
            if (!move(i, from, to)) {
                for ((j, a, b) in journal.asReversed()) move(j, b, a)
                return states
            }
            journal += Triple(i, from, to)
        }
        return states
    }
}
