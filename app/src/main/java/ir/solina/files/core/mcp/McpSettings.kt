package ir.solina.files.core.mcp

import android.content.Context
import android.os.Environment
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.SecureRandom

private val Context.mcpStore by preferencesDataStore(name = "solina_mcp")

/** MCP server configuration. The token lives in this DataStore, which is excluded from backups. */
data class McpConfig(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val token: String = "",
    val roots: List<String> = emptyList(),
) {
    companion object {
        const val DEFAULT_PORT = 8765
    }
}

object McpSettings {

    private val ENABLED = booleanPreferencesKey("enabled")
    private val PORT = intPreferencesKey("port")
    private val TOKEN = stringPreferencesKey("token")
    private val ROOTS = stringPreferencesKey("roots")

    fun config(context: Context): Flow<McpConfig> = context.mcpStore.data.map { prefs ->
        McpConfig(
            enabled = prefs[ENABLED] ?: false,
            port = (prefs[PORT] ?: McpConfig.DEFAULT_PORT).coerceIn(1024, 65535),
            token = prefs[TOKEN] ?: "",
            roots = decodeRoots(prefs[ROOTS]).ifEmpty { defaultRoots() },
        )
    }

    suspend fun snapshot(context: Context): McpConfig = config(context).first()

    suspend fun setEnabled(context: Context, enabled: Boolean) {
        context.mcpStore.edit { it[ENABLED] = enabled }
    }

    suspend fun setPort(context: Context, port: Int) {
        require(port in 1024..65535) { "port out of range: $port" }
        context.mcpStore.edit { it[PORT] = port }
    }

    suspend fun setRoots(context: Context, roots: List<String>) {
        context.mcpStore.edit { it[ROOTS] = roots.joinToString("\n") }
    }

    /** Returns the stored token, generating and persisting one on first use. */
    suspend fun ensureToken(context: Context): String {
        val current = snapshot(context).token
        if (current.isNotBlank()) return current
        val fresh = generateToken()
        context.mcpStore.edit { it[TOKEN] = fresh }
        return fresh
    }

    suspend fun regenerateToken(context: Context): String {
        val fresh = generateToken()
        context.mcpStore.edit { it[TOKEN] = fresh }
        return fresh
    }

    private fun generateToken(): String =
        ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

    private fun decodeRoots(raw: String?): List<String> =
        raw.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun defaultRoots(): List<String> = listOfNotNull(
        runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull(),
    )
}
