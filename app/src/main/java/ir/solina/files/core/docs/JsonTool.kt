// Batch C: JSON visualizer / formatter / validator.
// Uses org.json from the Android framework only, no new dependency.
package ir.solina.files.core.docs

import org.json.JSONArray
import org.json.JSONException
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

    fun parse(text: String): Result<JsonNode> = runCatching {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw JSONException("Empty document")
        val value = JSONTokener(trimmed).nextValue()
        toNode("root", "root", value)
    }

    fun validate(text: String): JsonError? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return JsonError("Empty document")
        return try {
            JSONTokener(trimmed).nextValue()
            null
        } catch (e: JSONException) {
            JsonError(e.message ?: "Invalid JSON")
        }
    }

    fun pretty(text: String): Result<String> = runCatching {
        val trimmed = text.trim()
        when {
            trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
            trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
            else -> JSONObject(JSONTokener(trimmed).nextValue().toString()).toString(2)
        }
    }

    fun minify(text: String): Result<String> = runCatching {
        val trimmed = text.trim()
        when {
            trimmed.startsWith("{") -> JSONObject(trimmed).toString()
            trimmed.startsWith("[") -> JSONArray(trimmed).toString()
            else -> JSONTokener(trimmed).nextValue().toString()
        }
    }

    fun count(node: JsonNode): Int = when (node) {
        is JsonObjectNode -> 1 + node.children.sumOf { count(it) }
        is JsonArrayNode -> 1 + node.children.sumOf { count(it) }
        is JsonValueNode -> 1
    }

    private fun toNode(key: String, path: String, value: Any?): JsonNode = when (value) {
        is JSONObject -> {
            val children = ArrayList<JsonNode>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                children += toNode(k, "$path.$k", value.opt(k))
            }
            JsonObjectNode(key, path, children)
        }
        is JSONArray -> {
            val children = ArrayList<JsonNode>()
            for (i in 0 until value.length()) {
                children += toNode("[$i]", "$path[$i]", value.opt(i))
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
