package ir.solina.files.core.search

import ir.solina.files.BuildConfig
import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException

object SearchEngine {

    private const val MAX_CONTENT_BYTES = 25L * 1024 * 1024
    private const val BINARY_SNIFF_BYTES = 8000
    private const val PREVIEW_MAX = 200

    // Audit item 17: progress used to emit a full state update every 64
    // files. Throttle to at most every 500 files or every 200 ms.
    private const val PROGRESS_MIN_FILES = 500
    private const val PROGRESS_MIN_NANOS = 200_000_000L

    fun search(query: SearchQuery): Flow<SearchEvent> = search(query, BuildConfig.NATIVE_SEARCH, BuildConfig.NATIVE_CONTENT, BuildConfig.NATIVE_ARCHIVE)

    internal fun search(query: SearchQuery, useNative: Boolean, nativeContent: Boolean = useNative, nativeArchive: Boolean = useNative): Flow<SearchEvent> = flow {
        var scanned = 0
        var found = 0
        var stoppedEarly = false
        var lastProgressScanned = 0
        var lastProgressAtNanos = System.nanoTime()
        val root = File(query.root)
        val exclude = query.excludePaths.map { File(it).absolutePath }
        // Compile the name pattern once per query instead of once per file.
        val nameRegex = compileNameRegex(query)

        suspend fun visit(ordinal: Int, item: FileItem?, nameMatched: Boolean): Boolean {
            currentCoroutineContext().ensureActive()
            scanned = ordinal
            val now = System.nanoTime()
            if (scanned - lastProgressScanned >= PROGRESS_MIN_FILES ||
                (scanned != lastProgressScanned && now - lastProgressAtNanos >= PROGRESS_MIN_NANOS)
            ) {
                emit(SearchEvent.Progress(scanned, item?.path ?: root.absolutePath))
                lastProgressScanned = scanned
                lastProgressAtNanos = now
            }
            if (item == null) return true
            val result = when {
                query.searchArchives && !item.isDirectory && ArchiveReader.supports(item.name) -> {
                    val hits = ArchiveSearch.searchArchive(File(item.path), query, nameRegex, nativeArchive)
                    if (hits.isEmpty()) return true
                    SearchResult(item, archiveHits = hits)
                }
                !nameMatched && !matchesName(item.name, query, nameRegex) -> return true
                query.content.isBlank() -> SearchResult(item)
                item.isDirectory -> return true
                else -> {
                    val hits = try {
                        searchContent(File(item.path), query, nativeContent)
                    } catch (_: IOException) {
                        return true // A file can disappear after enumeration.
                    } catch (_: SecurityException) {
                        return true
                    }
                    if (hits.isEmpty()) return true
                    SearchResult(item, hits)
                }
            }
            emit(SearchEvent.Found(result))
            found++
            stoppedEarly = found >= query.maxResults
            return !stoppedEarly
        }

        if (!useNative || !NativeSearch.walk(query, root.absolutePath, exclude, nameRegex, ::visit)) {
            val stack = ArrayDeque<Pair<File, Int>>()
            stack.addLast(root to 0)
            outer@ while (stack.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (dir, depth) = stack.removeLast()
                val children = dir.listFiles() ?: if (depth == 0) throw IOException("Search root unavailable") else continue
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    if (exclude.any { child.absolutePath == it || child.absolutePath.startsWith(it.trimEnd('/') + "/") }) continue
                    if (!query.includeHidden && child.name.startsWith('.')) continue
                    val item = FileItem.of(child, false)
                    val typeOk = if (item.isDirectory) !query.onlyFiles else !query.onlyDirs
                    val candidate = item.takeIf { typeOk && passesFilters(it, query) }
                    if (!visit(scanned + 1, candidate, false)) break@outer
                    if (item.isDirectory && !item.isSymlink && query.includeSubdirs && depth < query.maxDepth) {
                        stack.addLast(child to depth + 1)
                    }
                }
            }
        }
        // One final progress update so the UI ends on the true scanned
        // count instead of the last throttled value.
        if (scanned != lastProgressScanned) emit(SearchEvent.Progress(scanned, root.absolutePath))
        emit(SearchEvent.Finished(found, stoppedEarly))
    }.flowOn(Dispatchers.IO)

    fun matchesName(name: String, query: SearchQuery): Boolean =
        matchesName(name, query, compileNameRegex(query))

    fun matchesName(name: String, query: SearchQuery, nameRegex: Regex?): Boolean {
        if (query.namePattern.isBlank()) return true
        val candidate = query.normalizeName(name)
        return when (query.nameMode) {
            NameMatchMode.GLOB -> nameRegex?.matches(candidate) ?: false
            // An invalid REGEX compiles to null and matches nothing, exactly
            // as the old per-file runCatching { Regex(...) } did.
            NameMatchMode.REGEX -> nameRegex?.containsMatchIn(name) ?: false
            NameMatchMode.PLAIN -> candidate.contains(query.pattern, ignoreCase = !query.caseSensitive) ||
                query.fuzzyPattern?.let { oneEdit(candidate, it, query.caseSensitive) } == true
        }
    }

    // Substring Levenshtein distance. A zero first column allows any starting position.
    private fun oneEdit(name: String, pattern: IntArray, sensitive: Boolean): Boolean {
        fun fold(c: Int) = if (sensitive) c else Character.toLowerCase(Character.toUpperCase(c))
        val row = IntArray(pattern.size + 1) { it }
        var offset = 0
        while (offset < name.length) {
            val cp = name.codePointAt(offset)
            offset += Character.charCount(cp)
            val actual = fold(cp)
            var diagonal = 0
            for (i in pattern.indices) {
                val previous = row[i + 1]
                row[i + 1] = minOf(previous + 1, row[i] + 1, diagonal + if (fold(pattern[i]) == actual) 0 else 1)
                diagonal = previous
            }
            if (row.last() <= 1) return true
        }
        return false
    }

    /** Compiles the query's name pattern once, or null when there is no regex to compile (blank pattern, PLAIN mode, or an invalid REGEX). */
    fun compileNameRegex(query: SearchQuery): Regex? {
        if (query.namePattern.isBlank()) return null
        val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return when (query.nameMode) {
            NameMatchMode.GLOB -> globToRegex(query.pattern, query.caseSensitive)
            NameMatchMode.REGEX -> runCatching { Regex(query.namePattern, opts) }.getOrNull()
            NameMatchMode.PLAIN -> null
        }
    }

    fun globToRegex(glob: String, caseSensitive: Boolean): Regex {
        val sb = StringBuilder("^")
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '[', ']', '\\' ->
                    sb.append('\\').append(c)
                else -> sb.append(c)
            }
        }
        sb.append('$')
        val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return Regex(sb.toString(), opts)
    }

    fun passesFilters(item: FileItem, query: SearchQuery): Boolean {
        if (!item.isDirectory) {
            query.size.min?.let { if (item.size < it) return false }
            query.size.max?.let { if (item.size > it) return false }
        }
        query.date.after?.let { if (item.lastModified < it) return false }
        query.date.before?.let { if (item.lastModified > it) return false }
        return true
    }

    internal suspend fun searchContent(file: File, query: SearchQuery, nativeContent: Boolean): List<ContentHit> {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!file.isFile) return emptyList()
        if (query.content.isBlank()) return emptyList()
        if (file.length() > MAX_CONTENT_BYTES) return emptyList()

        val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = if (query.contentRegex) runCatching { Regex(query.content, opts) }.getOrNull() else null
        if (query.contentRegex && regex == null) return emptyList()

        if (nativeContent) NativeSearch.content(file.path, query)?.let { return it }
        context.ensureActive()
        if (isBinary(file)) return emptyList()
        val hits = ArrayList<ContentHit>()
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            var lineNo = 0
            for (line in lines) {
                context.ensureActive()
                lineNo++
                val col = if (regex != null) {
                    regex.find(line)?.range?.first ?: -1
                } else {
                    line.indexOf(query.content, ignoreCase = !query.caseSensitive)
                }
                if (col >= 0) {
                    hits.add(ContentHit(lineNo, col, line.trim().take(PREVIEW_MAX)))
                    if (hits.size >= query.maxHitsPerFile) break
                }
            }
        }
        return hits
    }

    private fun isBinary(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(BINARY_SNIFF_BYTES)
                val n = input.read(buf)
                for (i in 0 until n) {
                    if (buf[i].toInt() == 0) return true
                }
                false
            }
        }.getOrDefault(true)
    }
}
