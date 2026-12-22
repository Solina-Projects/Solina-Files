package ir.solina.files.core.archive

import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import java.io.IOException

object RarArchive {
    const val FLAG_ENCRYPTED = 0x4
    const val FLAG_DIRECTORY = 0x20
    const val FLAG_LINK = 0x1000

    const val ARCHIVE_ENCRYPTED_HEADERS = 0x80

    const val ERAR_NO_MEMORY = 11
    const val ERAR_BAD_DATA = 12
    const val ERAR_BAD_ARCHIVE = 13
    const val ERAR_UNKNOWN_FORMAT = 14
    const val ERAR_EOPEN = 15
    const val ERAR_MISSING_PASSWORD = 22
    const val ERAR_BAD_PASSWORD = 24
    const val ERAR_LARGE_DICT = 25
    const val CANCELLED = 100
    const val SINK_ERROR = 101

    fun isRar(name: String): Boolean = name.lowercase().endsWith(".rar")

    private val PART = Regex("^(.*)\\.part(\\d+)\\.rar$", RegexOption.IGNORE_CASE)

    fun baseName(name: String): String {
        PART.matchEntire(name)?.let { return it.groupValues[1] }
        return if (isRar(name)) name.dropLast(4) else name
    }

    internal fun failure(code: Int, name: String): Exception = when (code) {
        ERAR_MISSING_PASSWORD -> PasswordRequiredException(name)
        ERAR_BAD_PASSWORD -> WrongPasswordException(name)
        ERAR_BAD_DATA -> IOException(tr(R.string.archive_rar_damaged, name))
        ERAR_EOPEN -> IOException(tr(R.string.archive_rar_cant_open, name))
        ERAR_BAD_ARCHIVE, ERAR_UNKNOWN_FORMAT -> IOException(tr(R.string.archive_rar_not_rar, name))
        ERAR_LARGE_DICT -> IOException(tr(R.string.archive_rar_dictionary, name))
        ERAR_NO_MEMORY -> IOException(tr(R.string.archive_rar_memory, name))
        CANCELLED -> kotlinx.coroutines.CancellationException("Cancelled")
        -1 -> IOException(tr(R.string.archive_rar_unavailable))
        else -> IOException(tr(R.string.archive_rar_error, name, code))
    }
}
