package ir.solina.files.core.nativebridge

import ir.solina.files.BuildConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Shared read-only specialist-tool boundary. Null means use the existing path.
 * Never use for an operation which already wrote data. Input/output are bounded
 * in Rust as well as here; UTF-16 code units preserve even lone surrogates.
 */
internal object NativeTooling {
    const val UTF8 = 1
    const val HEX_FORMAT = 2
    const val HEX_PARSE = 3
    const val PRINTABLE = 4
    const val ELF = 5
    const val PNG = 6
    const val PDF_HEX = 7
    const val PDF_ASCII85 = 8
    const val PDF_TIFF = 9
    const val PDF_PNG = 10
    const val FONT = 11
    const val PAGE_CHUNK = 12
    const val AXML_POOL = 13
    const val BOOT_HEADER = 14
    const val PDF_INFLATE = 15
    const val ARM64 = 16
    const val PDF_LEXER = 17
    const val IL2CPP_ROWS = 18
    const val BOOT_LEGACY = 19
    const val PAYLOAD = 20
    const val PDF_OBJECT = 21
    const val PDF_RENDER = 22
    const val PDF_XREF = 23
    const val PDF_REPAIR = 24
    const val PDF_XREF_WRITE = 25
    const val OFFICE_XML = 26
    const val SVG_PATH = 27
    const val TEXT_DECODE = 28
    const val TEXT_ENCODE = 29
    const val TEXT_LITERAL = 30
    const val PDF_BIDI_ORDER = 31
    const val JSON_TOOL = 32
    const val BOOT_LAYOUT = 33
    const val AXML_EVENTS = 34
    const val TEXT_DIFF = 35
    const val SMALI_FLOW = 36
    const val PDF_LAYOUT = 37
    const val PDF_PAGES = 38
    const val PDF_REFERENCES = 39
    const val PDF_REMAP = 40
    const val HEX_MATCHES = 41
    const val HEX_RUNS = 42
    const val HEX_DELTA = 43
    const val MARKDOWN_LINK = 44
    const val PDF_RUN_LENGTH = 69
    const val PDF_LZW = 70
    const val PDF_PACKED_TIFF = 71
    const val PDF_TABLE_ROWS = 72
    const val PDF_OBJECT_PAIRS = 73
    const val PDF_START_OFFSET = 74
    const val PDF_PIPELINE = 75
    val enabled: Boolean get() = BuildConfig.NATIVE_TOOLING && NativeBridge.available
    const val SMALI_READABLE = 76
    const val PDF_DOCUMENT_LAYOUT = 77
    const val PDF_PREPARE_TEXT = 78
    const val BOOKMARKS = 96
    const val MOUNTS = 97
    const val RENAME_EXPAND = 98
    const val ACTION_LAYOUT = 99
    const val HEX_FORMATS = 100
    const val SMALI_PATCH = 101
    const val EXPLORER_LOGIC = 102
    const val SYNC_ARCHIVE_LOGIC = 103
    const val PDF_DOC_LOGIC = 104
    const val EDITOR_LOGIC = 105
    const val DEX_LOGIC = 106
    const val VAULT_LOGIC = 107
    const val SETTINGS_REMOTE_LOGIC = 108
    const val XML_ESCAPE = 3
    const val XML_UNESCAPE = 4
    const val SMALI_UNESCAPE = 5
    const val LINE_ENDING = 1
    const val CONVERT_ENDINGS = 2

    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_CHARS = 8_000_000

    fun bytes(op: Int, data: ByteArray, a: Int = 0, b: Int = 0): ByteArray? {
        if (!BuildConfig.NATIVE_TOOLING || data.size > MAX_BYTES) return null
        return NativeBridge.tryToolBytes(op, data, a, b)
    }

    fun text(op: Int, data: String, arg: Int = 0): CharArray? {
        if (!BuildConfig.NATIVE_TOOLING || data.length > MAX_CHARS || data.length < 1024) return null
        return NativeBridge.tryToolText(op, data.toCharArray(), arg)
    }

    fun packet(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    fun sourceText(source: ByteArray, packet: ByteBuffer, charset: java.nio.charset.Charset = Charsets.UTF_8): String {
        val at = packet.int
        val len = packet.int
        require(at >= 0 && len >= 0 && at <= source.size && len <= source.size - at)
        return String(source, at, len, charset)
    }
}
