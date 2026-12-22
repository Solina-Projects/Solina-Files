package ir.solina.files.core.sync


import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.syncStore: DataStore<Preferences> by preferencesDataStore(name = "solina_sync_pairs")

class FolderSyncRepository(private val context: Context) {

    private val key = stringPreferencesKey("pairs")
    private val json = Json { ignoreUnknownKeys = true }

    val pairs: Flow<List<SyncPair>> = context.syncStore.data.map { decode(it[key]) }

    suspend fun save(pair: SyncPair): List<SyncPair> {
        var result = emptyList<SyncPair>()
        context.syncStore.edit { prefs ->
            val p = if (pair.id.isBlank()) pair.copy(id = UUID.randomUUID().toString()) else pair
            val list = decode(prefs[key]).toMutableList()
            val index = list.indexOfFirst { it.id == p.id }
            if (index < 0) list += p else list[index] = p
            result = list
            prefs[key] = json.encodeToString(list)
        }
        return result
    }

    suspend fun remove(id: String) {
        context.syncStore.edit { prefs ->
            val list = decode(prefs[key]).filterNot { it.id == id }
            prefs[key] = json.encodeToString(list)
        }
    }

    private fun decode(raw: String?): List<SyncPair> =
        if (raw.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString<List<SyncPair>>(raw) }.getOrDefault(emptyList())
}
