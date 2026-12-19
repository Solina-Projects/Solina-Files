package ir.solina.files.core.search

import ir.solina.files.core.model.FileItem

enum class NameMatchMode { GLOB, REGEX, PLAIN }

data class SizeFilter(val min: Long? = null, val max: Long? = null)
data class DateFilter(val after: Long? = null, val before: Long? = null)

data class SearchQuery(
    val root: String,
    val namePattern: String = "",
    val nameMode: NameMatchMode = NameMatchMode.GLOB,
    val caseSensitive: Boolean = false,
    val includeSubdirs: Boolean = true,
    val maxDepth: Int = Int.MAX_VALUE,
    val includeHidden: Boolean = false,
    val onlyFiles: Boolean = false,
    val onlyDirs: Boolean = false,
    val size: SizeFilter = SizeFilter(),
    val date: DateFilter = DateFilter(),
    val content: String = "",
    val contentRegex: Boolean = false,
    val excludePaths: List<String> = emptyList(),
    val maxResults: Int = 2000,
    val maxHitsPerFile: Int = 50,
    /** Batch A1: also look inside archives (ZIP/7z/TAR/…) for matching entries. */
    val searchArchives: Boolean = false,
    val persianNames: Boolean = false,
    val ignoreZwnj: Boolean = false,
    val fuzzyNames: Boolean = false,
) {
    internal val pattern = normalizeName(namePattern).ifEmpty { namePattern }
    internal val fuzzyPattern = if (fuzzyNames && nameMode == NameMatchMode.PLAIN &&
        pattern.codePointCount(0, pattern.length) in 4..64
    ) pattern.codePoints().toArray() else null

    internal fun normalizeName(raw: String): String {
        if (nameMode == NameMatchMode.REGEX || (!persianNames && !ignoreZwnj)) return raw
        return buildString(raw.length) {
            for (ch in raw) {
                if (ignoreZwnj && ch == '\u200c') continue
                append(if (!persianNames) ch else when (ch) {
                    'ي' -> 'ی'
                    'ك' -> 'ک'
                    in '۰'..'۹' -> '0' + (ch - '۰')
                    in '٠'..'٩' -> '0' + (ch - '٠')
                    else -> ch
                })
            }
        }
    }
}

data class ContentHit(val line: Int, val column: Int, val preview: String)

/**
 * Batch A1: one match inside an archive. [line] is 0 when the entry *name*
 * matched, otherwise the 1-based line number inside the entry's text.
 */
data class ArchiveHit(val entryPath: String, val line: Int, val column: Int, val preview: String)

data class SearchResult(
    val item: FileItem,
    val contentHits: List<ContentHit> = emptyList(),
    val archiveHits: List<ArchiveHit> = emptyList(),
)

sealed interface SearchEvent {
    data class Progress(val scanned: Int, val currentPath: String) : SearchEvent
    data class Found(val result: SearchResult) : SearchEvent
    data class Finished(val total: Int, val stoppedEarly: Boolean) : SearchEvent
}
