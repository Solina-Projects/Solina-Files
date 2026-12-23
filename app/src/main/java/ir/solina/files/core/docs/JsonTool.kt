// Batch C: JSON visualizer / formatter / validator.
// Native strict JSON engine with bounded Android org.json compatibility.
package ir.solina.files.core.docs

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

sealed interface JsonNode {
    val key: String
    val path: String
}

data class JsonObjectNode(
    override val key: String,
    override val path: String,
    val children: List<JsonNode>,
) : JsonNode

data class JsonArrayNode(
    override val key: String,
    override val path: String,
    val children: List<JsonNode>,
) : JsonNode

data class JsonValueNode(
    override val key: String,
    override val path: String,
    val value: String,
    val kind: JsonValueKind,
) : JsonNode

enum class JsonValueKind { STRING, NUMBER, BOOLEAN, NULL }

data class JsonError(val message: String)

object JsonTool {

    const val MAX_INPUT = JsonNative.MAX_INPUT

    // Bound the old permissive reader too, before it constructs a deep tree.
    // It supports comments and single quotes, so recognize them in this guard.
    private fun checked(text: String): String {
        require(text.length <= MAX_INPUT) { "JSON exceeds preview limit (2 MiB)" }
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Empty document" }
        require('\u0000' !in trimmed) { "Invalid JSON control character" }
        var depth = 0
        var tokens = 0
        var quote = ' '
        var previous = ' '
        var i = 0
        while (i < trimmed.length) {
            val c = trimmed[i++]
            if (quote != ' ') {
                if (c == '\\') i++
                else if (c == quote) { quote = ' '; previous = c }
                continue
            }
            when (c) {
                '"', '\'' -> {
                    require(previous == ' ' || previous in "{[,;:=>") { "Unexpected JSON quote" }
                    quote = c
                }
                '{', '[' -> {
                    depth++
                    require(depth <= JsonNative.MAX_DEPTH + 1) { "JSON nesting limit" }
                    tokens++
                }
                '}', ']' -> depth--
                ',', ';', ':' -> tokens++
                '#' -> {
                    while (i < trimmed.length && trimmed[i] != '\n' && trimmed[i] != '\r') i++
                    continue
                }
                '/' -> when (trimmed.getOrNull(i)) {
                    '/' -> { i++; while (i < trimmed.length && trimmed[i] != '\n' && trimmed[i] != '\r') i++; continue }
                    '*' -> { val end = trimmed.indexOf("*/", i + 1); require(end >= 0) { "Incomplete JSON comment" }; i = end + 2; continue }
                    else -> Unit
                }
            }
            if (!c.isWhitespace()) previous = c
            require(depth >= 0 && tokens <= JsonNative.MAX_NODES * 2) { "JSON structure exceeds preview limit" }
        }
        require(depth == 0) { "Incomplete JSON structure" }
        return trimmed
    }

    private fun legacy(text: String): Any? {
        val tokener = JSONTokener(text)
        val value = tokener.nextValue()
        require(tokener.nextClean() == '\u0000') { "Unexpected content after JSON value" }
        return value
    }

    fun parse(text: String, native: Boolean = true): Result<JsonNode> = runCatching {
        val trimmed = checked(text)
        if (native) JsonNative.parse(trimmed)?.let { return@runCatching it }
        toNode("root", "root", legacy(trimmed), JsonBudget(), 0)
    }

    fun validate(text: String, native: Boolean = true): JsonError? =
        parse(text, native).exceptionOrNull()?.let { JsonError(it.message ?: "Invalid JSON") }

    fun pretty(text: String, native: Boolean = true): Result<String> = format(text, true, native)

    fun minify(text: String, native: Boolean = true): Result<String> = format(text, false, native)

    private fun format(text: String, pretty: Boolean, native: Boolean): Result<String> = runCatching {
        val trimmed = checked(text)
        if (native) {
            JsonNative.process(trimmed, if (pretty) 1 else 2)?.let {
                require(it.size <= MAX_INPUT) { "Formatted JSON exceeds preview limit" }
                return@runCatching it.toString(Charsets.UTF_8)
            }
        }
        val value = legacy(trimmed)
        // Apply the same node/path budget before formatting unfamiliar input.
        toNode("root", "root", value, JsonBudget(), 0)
        val result = when (value) {
            is JSONObject -> if (pretty) value.toString(2) else value.toString()
            is JSONArray -> if (pretty) value.toString(2) else value.toString()
            is String -> JSONObject.quote(value)
            JSONObject.NULL, null -> "null"
            else -> value.toString()
        }
        require(result.length <= MAX_INPUT) { "Formatted JSON exceeds preview limit" }
        result
    }

    fun count(node: JsonNode): Int = when (node) {
        is JsonObjectNode -> 1 + node.children.sumOf { count(it) }
        is JsonArrayNode -> 1 + node.children.sumOf { count(it) }
        is JsonValueNode -> 1
    }

    private fun toNode(key: String, path: String, value: Any?, budget: JsonBudget, depth: Int): JsonNode {
        budget.take(path, depth)
        return when (value) {
            is JSONObject -> {
                val children = ArrayList<JsonNode>()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next() as String
                    children += toNode(k, jsonChildPath(path, k), value.opt(k), budget, depth + 1)
                }
                JsonObjectNode(key, path, children)
            }
            is JSONArray -> {
                val children = ArrayList<JsonNode>()
                for (i in 0 until value.length()) {
                    children += toNode("[$i]", "$path[$i]", value.opt(i), budget, depth + 1)
                }
                JsonArrayNode(key, path, children)
            }
            JSONObject.NULL, null -> JsonValueNode(key, path, "null", JsonValueKind.NULL)
            is String -> JsonValueNode(key, path, value, JsonValueKind.STRING)
            is Boolean -> JsonValueNode(key, path, value.toString(), JsonValueKind.BOOLEAN)
            is Number -> JsonValueNode(key, path, value.toString(), JsonValueKind.NUMBER)
            else -> JsonValueNode(key, path, value.toString(), JsonValueKind.STRING)
        }
    }
}
