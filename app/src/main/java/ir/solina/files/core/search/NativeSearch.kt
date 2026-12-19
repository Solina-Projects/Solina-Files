package ir.solina.files.core.search

import ir.solina.files.core.model.FileItem
import ir.solina.files.core.nativebridge.NativeBridge
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object NativeSearch {
    suspend fun walk(
        query: SearchQuery,
        root: String,
        exclude: List<String>,
        visit: suspend (Int, FileItem?) -> Boolean,
    ): Boolean {
        val options = longArrayOf(
            if (query.includeSubdirs) query.maxDepth.toLong() else 0L,
            if (query.includeHidden) 1L else 0L,
            if (query.onlyFiles) 1L else 0L,
            if (query.onlyDirs) 1L else 0L,
            query.size.min ?: Long.MIN_VALUE, query.size.max ?: Long.MAX_VALUE,
            query.date.after ?: Long.MIN_VALUE, query.date.before ?: Long.MAX_VALUE,
        )
        return NativeBridge.searchPages(root, exclude.toTypedArray(), options) { page ->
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
                if (!visit(ordinal, item)) return@searchPages false
            }
            visit(scanned, null)
        }
    }
}
