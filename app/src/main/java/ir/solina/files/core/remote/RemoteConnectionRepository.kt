package ir.solina.files.core.remote

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.remoteStore: DataStore<Preferences> by preferencesDataStore(name = "solina_remotes")

class RemoteConnectionRepository(private val context: Context) {

    private val key = stringPreferencesKey("connections")

    init {
        RemoteCredentialCrypto.init(context)
    }

    val connections: Flow<List<RemoteConnection>> = context.remoteStore.data.map { decodeStored(it[key]) }

    suspend fun edit(transform: (List<RemoteConnection>) -> List<RemoteConnection>): List<RemoteConnection> {
        var result = emptyList<RemoteConnection>()
        context.remoteStore.edit { prefs ->
            result = transform(decodeStored(prefs[key]))
            prefs[key] = RemoteConnections.encode(encodeStored(result))
        }
        return result
    }

    suspend fun save(connection: RemoteConnection) = edit { RemoteConnections.upsert(it, connection) }

    suspend fun remove(id: String) = edit { RemoteConnections.remove(it, id) }

    /**
     * Batch A1: one-time migration of legacy plaintext passwords. Any saved
     * password that is not encrypted yet is re-saved in encrypted form.
     * Returns true when anything was migrated.
     */
    suspend fun migrateLegacyPasswords(): Boolean {
        val raw = context.remoteStore.data.first()[key] ?: return false
        val stored = RemoteConnections.decode(raw)
        if (stored.none { it.savePassword && it.password.isNotBlank() && !RemoteCredentialCrypto.isEncrypted(it.password) }) {
            return false
        }
        edit { it }
        return true
    }

    /** Stored form -> in-memory form: decrypt passwords. A password that can no longer be decrypted becomes blank. */
    private fun decodeStored(raw: String?): List<RemoteConnection> =
        RemoteConnections.decode(raw).map { c ->
            if (c.password.isBlank() || !RemoteCredentialCrypto.isEncrypted(c.password)) c
            else c.copy(password = RemoteCredentialCrypto.decrypt(c.id, c.password) ?: "")
        }

    /** In-memory form -> stored form: encrypt passwords before they touch disk. */
    private fun encodeStored(list: List<RemoteConnection>): List<RemoteConnection> =
        list.map { c ->
            if (!c.savePassword || c.password.isBlank() || RemoteCredentialCrypto.isEncrypted(c.password)) c
            else c.copy(password = RemoteCredentialCrypto.encrypt(c.id, c.password))
        }
}
