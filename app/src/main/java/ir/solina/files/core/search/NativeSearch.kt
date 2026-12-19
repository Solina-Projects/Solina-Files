package ir.solina.files.core.search

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeSearch {
    /** Null requests a JVM retry. Offsets and preview lengths use UTF-16 units. */
    suspend fun content(path: String, query: SearchQuery, stream: java.io.InputStream? = null): List<ContentHit>? {
        val bytes = NativeBridge.textHits(
            path, query.content, query.caseSensitive, query.contentRegex, query.maxHitsPerFile, stream,
        ) ?: return null
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return buildList {
            while (input.hasRemaining()) {
                val line = input.int
                val column = input.int
                val length = input.short.toInt() and 0xffff
                val preview = CharArray(length) { input.char }.concatToString()
                add(ContentHit(line, column, preview))
            }
        }
    }

    fun nameFlags(query: SearchQuery, compiled: Regex?): Int {
        val mode = when {
            query.namePattern.isBlank() -> 0
            query.nameMode == NameMatchMode.PLAIN -> 1
            compiled == null -> 0
            query.nameMode == NameMatchMode.GLOB -> 2
            else -> 3
        }
        // Low bits select the matcher. Never fold regex syntax or archive paths here.
        var flags = mode
        if (mode == 1 || mode == 2) {
            if (query.persianNames) flags = flags or 8
            if (query.ignoreZwnj) flags = flags or 16
            if (query.fuzzyPattern != null) flags = flags or 32
        }
        return flags
    }

    suspend fun walk(
        query: SearchQuery,
        root: String,
        exclude: List<String>,
        compiled: Regex?,
        visit: suspend (Int, FileItem?, Boolean) -> Boolean,
    ): Boolean {
        val options = longArrayOf(
            if (query.includeSubdirs) query.maxDepth.toLong() else 0L,
            if (query.includeHidden) 1L else 0L,
            if (query.onlyFiles) 1L else 0L,
            if (query.onlyDirs) 1L else 0L,
            query.size.min ?: Long.MIN_VALUE, query.size.max ?: Long.MAX_VALUE,
            query.date.after ?: Long.MIN_VALUE, query.date.before ?: Long.MAX_VALUE,
        )
        // An archive can contain matches even when its own name does not match.
        // Never reinterpret a pattern rejected by the platform regex compiler.
        val flags = if (query.searchArchives) 0 else nameFlags(query, compiled)
        return NativeBridge.searchPages(
            root, exclude.toTypedArray(), options, query.pattern, flags, query.caseSensitive,
        ) { page ->
            // See native/src/search.rs. Ordinals include entries rejected by native filters.
            val input = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
            val scanned = input.int
            while (input.hasRemaining()) {
                val ordinal = input.int
                val flags = input.get().toInt()
                val bytes = input.long
                val modified = input.long
                val length = input.short.toInt() and 0xffff
                val path = String(page, input.position(), length, Charsets.UTF_8)
                input.position(input.position() + length)
                val entry = NativeBridge.DirEntry(path.substringAfterLast('/'), bytes, modified, flags)
                val item = FileItem.fromNative(path.substringBeforeLast('/'), entry)
                if (!visit(ordinal, item, flags and 16 != 0)) return@searchPages false
            }
            visit(scanned, null, false)
        }
    }
}
