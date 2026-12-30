package ir.solina.files.core.data

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.nativebridge.NativeSettingsRemote
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

object SettingsBackup {

    const val FORMAT = "solina-settings"
    const val VERSION = 1

    private val pretty = Json { prettyPrint = true }

    fun encode(values: Map<String, Any>): String {
        val settings = values.toSortedMap().mapNotNull { (name, value) ->
            when (value) {
                is Boolean -> name to JsonPrimitive(value)
                is Int -> name to JsonPrimitive(value)
                is Long -> name to JsonPrimitive(value)
                is Float -> name to JsonPrimitive(value)
                is Double -> name to JsonPrimitive(value)
                is String -> name to JsonPrimitive(value)
                else -> null
            }
        }.toMap()
        val root = JsonObject(
            mapOf(
                "format" to JsonPrimitive(FORMAT),
                "version" to JsonPrimitive(VERSION),
                "settings" to JsonObject(settings),
            ),
        )
        return pretty.encodeToString(JsonObject.serializer(), root)
    }

    fun decode(text: String): Map<String, JsonElement> {
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw IllegalArgumentException(tr(R.string.settings_backup_not_solina))
        val format = (root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(format == FORMAT) { tr(R.string.settings_backup_not_solina) }
        val version = (root["version"] as? JsonPrimitive)?.intOrNull ?: 0
        require(version in 1..VERSION) { tr(R.string.settings_backup_newer, version) }
        val settings = root["settings"] as? JsonObject ?: throw IllegalArgumentException(tr(R.string.settings_backup_empty))
        return settings
    }

    fun put(p: MutablePreferences, name: String, value: JsonElement): Boolean {
        val primitive = value as? JsonPrimitive ?: return false
        val keys = SettingsRepository.Keys
        keys.BOOLEANS.firstOrNull { it.name == name }?.let { key ->
            val v = primitive.takeUnless { it.isString }?.booleanOrNull ?: return false
            p[key] = v
            return true
        }
        keys.INTS.firstOrNull { it.name == name }?.let { key ->
            val v = primitive.takeUnless { it.isString }?.longOrNull?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE } ?: return false
            p[key] = v.toInt()
            return true
        }
        keys.FLOATS.firstOrNull { it.name == name }?.let { key ->
            val v = primitive.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() } ?: return false
            p[key] = v.toFloat().takeIf { it.isFinite() } ?: return false
            return true
        }
        keys.STRINGS.firstOrNull { it.name == name }?.let { key ->
            if (!primitive.isString) return false
            p[key] = primitive.content
            return true
        }
        return false
    }

    fun known(name: String): Preferences.Key<*>? = SettingsRepository.Keys.let { k ->
        (k.BOOLEANS + k.INTS + k.FLOATS + k.STRINGS).firstOrNull { it.name == name }
    }

    // Op 108 record classification. Kotlin only labels each value; the
    // keep/drop/convert decisions are made in Rust (settings_remote_logic),
    // with encode()/put() above remaining the fallback at the call sites.

    internal fun exportRecords(values: Map<String, Any>): List<NativeSettingsRemote.Value> =
        values.map { (name, value) ->
            when (value) {
                is Boolean -> NativeSettingsRemote.Value(name, 0, long = if (value) 1 else 0)
                is Int -> NativeSettingsRemote.Value(name, 1, long = value.toLong())
                is Long -> NativeSettingsRemote.Value(name, 2, long = value)
                is Float -> NativeSettingsRemote.Value(name, 3, fbits = value.toRawBits().toLong())
                is Double -> NativeSettingsRemote.Value(name, 4, fbits = value.toRawBits())
                is String -> NativeSettingsRemote.Value(name, 5, string = value)
                else -> NativeSettingsRemote.Value(name, 6)
            }
        }

    /** Rebuild the value map from a native export plan, for encode(). */
    internal fun exportValues(planned: List<NativeSettingsRemote.Value>): Map<String, Any>? {
        val values = LinkedHashMap<String, Any>()
        for (row in planned) {
            values[row.name] = when (row.kind) {
                0 -> row.long != 0L
                1 -> row.long.toInt()
                2 -> row.long
                3 -> Float.fromBits(row.fbits.toInt())
                4 -> Double.fromBits(row.fbits)
                5 -> row.string
                else -> return null
            }
        }
        return values
    }

    internal fun importRecords(values: Map<String, JsonElement>): List<NativeSettingsRemote.Value> =
        values.map { (name, element) ->
            val primitive = element as? JsonPrimitive
            when {
                primitive == null -> NativeSettingsRemote.Value(name, 6)
                primitive.isString ->
                    NativeSettingsRemote.Value(name, 5, flags = 1, string = primitive.content)
                primitive.booleanOrNull != null -> NativeSettingsRemote.Value(
                    name, 0, long = if (primitive.booleanOrNull == true) 1 else 0,
                )
                primitive.longOrNull != null ->
                    NativeSettingsRemote.Value(name, 2, long = primitive.longOrNull ?: 0)
                primitive.doubleOrNull != null -> NativeSettingsRemote.Value(
                    name, 4, fbits = (primitive.doubleOrNull ?: Double.NaN).toRawBits(),
                )
                else -> NativeSettingsRemote.Value(name, 6)
            }
        }

    /** Apply a native import plan; each row is re-checked against the typed key lists. */
    internal fun applyImport(p: MutablePreferences, planned: List<NativeSettingsRemote.Value>): Int {
        val keys = SettingsRepository.Keys
        var applied = 0
        for (row in planned) {
            val done = when (row.kind) {
                0 -> keys.BOOLEANS.firstOrNull { it.name == row.name }
                    ?.also { p[it] = row.long != 0L } != null
                1 -> keys.INTS.firstOrNull { it.name == row.name }
                    ?.also { p[it] = row.long.toInt() } != null
                3 -> keys.FLOATS.firstOrNull { it.name == row.name }
                    ?.takeIf { Float.fromBits(row.fbits.toInt()).isFinite() }
                    ?.also { p[it] = Float.fromBits(row.fbits.toInt()) } != null
                5 -> keys.STRINGS.firstOrNull { it.name == row.name }
                    ?.also { p[it] = row.string } != null
                else -> false
            }
            if (done) applied++
        }
        return applied
    }

    fun fileName(epochMillis: Long): String =
        "solina-settings-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date(epochMillis)) + ".json"
}
