package ir.solina.files.core.search

import ir.solina.files.core.archive.ArchiveReader
import ir.solina.files.core.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File

object SearchEngine {

    private const val MAX_CONTENT_BYTES = 25L * 1024 * 1024
    private const val BINARY_SNIFF_BYTES = 8000
    private const val PREVIEW_MAX = 200

    // Audit item 17: progress used to emit a full state update every 64
    // files. Throttle to at most every 500 files or every 200 ms.
    private const val PROGRESS_MIN_FILES = 500
    private const val PROGRESS_MIN_NANOS = 200_000_000L

    fun search(query: SearchQuery): Flow<SearchEvent> = flow {
        var scanned = 0
        var found = 0
        var stoppedEarly = false
        var lastProgressScanned = 0
        var lastProgressAtNanos = System.nanoTime()
        val root = File(query.root)
        val exclude = query.excludePaths.map { File(it).absolutePath }
        // Compile the name pattern once per query instead of once per file.
        val nameRegex = compileNameRegex(query)

        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 0)

        outer@ while (stack.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, depth) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                currentCoroutineContext().ensureActive()
                if (exclude.any { child.absolutePath == it || child.absolutePath.startsWith("$it/") }) continue
                val hidden = child.isHidden || child.name.startsWith('.')
                if (hidden && !query.includeHidden) continue

                scanned++
                val nowNanos = System.nanoTime()
                if (scanned - lastProgressScanned >= PROGRESS_MIN_FILES ||
                    nowNanos - lastProgressAtNanos >= PROGRESS_MIN_NANOS
                ) {
                    emit(SearchEvent.Progress(scanned, child.absolutePath))
                    lastProgressScanned = scanned
                    lastProgressAtNanos = nowNanos
                }

                // The child count is never displayed for search results, so
                // skip the extra readdir per directory (audit item 27).
                val item = FileItem.of(child, calculateChildCount = false)
                val typeOk = !(query.onlyFiles && item.isDirectory) && !(query.onlyDirs && !item.isDirectory)
                if (typeOk && passesFilters(item, query)) {
                    // Batch A1: archives are searched inside (entry names and
                    // text entry contents) instead of as plain files.
                    if (query.searchArchives && !item.isDirectory && ArchiveReader.supports(item.name)) {
                        val archiveHits = ArchiveSearch.searchArchive(child, query, nameRegex)
                        if (archiveHits.isNotEmpty()) {
                            emit(SearchEvent.Found(SearchResult(item, archiveHits = archiveHits)))
                            found++
                            if (found >= query.maxResults) {
                                stoppedEarly = true
                                break@outer
                            }
                        }
                    } else if (matchesName(item.name, query, nameRegex)) {
                        if (query.content.isBlank()) {
                            emit(SearchEvent.Found(SearchResult(item)))
                            found++
                        } else if (!item.isDirectory) {
                            val hits = searchContent(child, query)
                            if (hits.isNotEmpty()) {
                                emit(SearchEvent.Found(SearchResult(item, hits)))
                                found++
                            }
                        }
                        if (found >= query.maxResults) {
                            stoppedEarly = true
                            break@outer
                        }
                    }
                }

                if (item.isDirectory && query.includeSubdirs && depth < query.maxDepth) {
                    stack.addLast(child to depth + 1)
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
        return when (query.nameMode) {
            NameMatchMode.GLOB -> nameRegex?.matches(name) ?: false
            // An invalid REGEX compiles to null and matches nothing, exactly
            // as the old per-file runCatching { Regex(...) } did.
            NameMatchMode.REGEX -> nameRegex?.containsMatchIn(name) ?: false
            NameMatchMode.PLAIN -> name.contains(query.namePattern, ignoreCase = !query.caseSensitive)
        }
    }

    /** Compiles the query's name pattern once, or null when there is no regex to compile (blank pattern, PLAIN mode, or an invalid REGEX). */
    fun compileNameRegex(query: SearchQuery): Regex? {
        if (query.namePattern.isBlank()) return null
        val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        return when (query.nameMode) {
            NameMatchMode.GLOB -> globToRegex(query.namePattern, query.caseSensitive)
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

    fun searchContent(file: File, query: SearchQuery): List<ContentHit> {
        if (query.content.isBlank()) return emptyList()
        if (file.length() > MAX_CONTENT_BYTES) return emptyList()
        if (isBinary(file)) return emptyList()

        val opts = if (query.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val regex = if (query.contentRegex) runCatching { Regex(query.content, opts) }.getOrNull() else null
        if (query.contentRegex && regex == null) return emptyList()

        val hits = ArrayList<ContentHit>()
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            var lineNo = 0
            for (line in lines) {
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
