package ir.solina.files.core.download

import java.io.IOException

internal object ResumePolicy {
    private val range = Regex("""bytes (\d+)-(\d+)/(\d+)""")

    fun validator(value: String?): String? =
        value?.takeIf { it.length >= 2 && it.startsWith('"') && it.endsWith('"') }

    fun total(offset: Long, length: Long, contentRange: String?, expected: String?, actual: String?): Long {
        val fields = range.matchEntire(contentRange.orEmpty())?.groupValues
        val start = fields?.get(1)?.toLongOrNull()
        val end = fields?.get(2)?.toLongOrNull()
        val size = fields?.get(3)?.toLongOrNull()
        if (offset <= 0 || start != offset || size == null || size <= offset || end != size - 1 ||
            (length >= 0 && length != size - offset) || validator(expected) == null || expected != actual
        ) throw IOException("Invalid download range or validator")
        return size
    }
}
