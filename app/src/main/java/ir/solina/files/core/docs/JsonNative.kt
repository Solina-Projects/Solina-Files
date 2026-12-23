package ir.solina.files.core.docs

import ir.solina.files.core.nativebridge.NativeTooling

internal object JsonNative {
    const val MAX_INPUT = 2 * 1024 * 1024
    const val MAX_NODES = 100_000
    const val MAX_DEPTH = 128
    private const val MAX_PACKET = 16 * 1024 * 1024

    fun process(text: String, op: Int): ByteArray? {
        if (!NativeTooling.enabled || text.length > MAX_INPUT || !Charsets.UTF_8.newEncoder().canEncode(text)) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_INPUT) return null
        return NativeTooling.bytes(NativeTooling.JSON_TOOL, bytes, op)?.takeIf { it.size <= MAX_PACKET }
    }

    fun parse(text: String): JsonNode? {
        val raw = process(text, 0) ?: return null
        val packet = NativeTooling.packet(raw)
        val budget = JsonBudget()
        fun string(): String {
            val size = packet.int
            require(size in 0..packet.remaining())
            return ByteArray(size).also { packet.get(it) }.toString(Charsets.UTF_8)
        }
        fun node(key: String, path: String, depth: Int): JsonNode {
            budget.take(path, depth)
            return when (packet.get().toInt()) {
                0 -> {
                    val count = packet.int
                    require(count in 0..MAX_NODES && count <= packet.remaining() / 5)
                    JsonObjectNode(key, path, List(count) {
                        val k = string()
                        node(k, jsonChildPath(path, k), depth + 1)
                    })
                }
                1 -> {
                    val count = packet.int
                    require(count in 0..MAX_NODES && count <= packet.remaining())
                    JsonArrayNode(key, path, List(count) { i -> node("[$i]", "$path[$i]", depth + 1) })
                }
                2 -> JsonValueNode(key, path, string(), JsonValueKind.STRING)
                3 -> JsonValueNode(key, path, string(), JsonValueKind.NUMBER)
                4 -> JsonValueNode(key, path, "true", JsonValueKind.BOOLEAN)
                5 -> JsonValueNode(key, path, "false", JsonValueKind.BOOLEAN)
                6 -> JsonValueNode(key, path, "null", JsonValueKind.NULL)
                else -> error("Invalid JSON tree packet")
            }
        }
        val root = node("root", "root", 0)
        require(!packet.hasRemaining())
        return root
    }
}

/** Unique expandable-row keys, even when object keys contain dots or brackets. */
internal fun jsonChildPath(path: String, key: String): String =
    if (key.isNotEmpty() && key.none { it in ".[]\\\"" || it.code < 32 }) "$path.$key"
    else path + "[" + key.length + ":" + key + "]"

internal class JsonBudget {
    private var nodes = 0
    private var pathChars = 0L
    fun take(path: String, depth: Int) {
        pathChars += path.length
        require(++nodes <= JsonNative.MAX_NODES && depth <= JsonNative.MAX_DEPTH && pathChars <= 8_000_000) {
            "JSON structure exceeds preview limit"
        }
    }
}
