package ir.solina.files.feature.sqlite

import android.app.Application
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ir.solina.files.R
import ir.solina.files.core.i18n.tr
import ir.solina.files.core.sys.SqliteColumn
import ir.solina.files.core.sys.SqliteDb
import ir.solina.files.core.sys.SqliteResult
import ir.solina.files.core.sys.SqliteTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class SqliteUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val name: String = "",
    val isCopy: Boolean = false,
    val tables: List<SqliteTable> = emptyList(),
    val selectedTable: String? = null,
    val columns: List<SqliteColumn> = emptyList(),
    val rows: List<List<String?>> = emptyList(),
    val rowIdColumn: Int = -1,
    val totalCount: Long = 0,
    val offset: Int = 0,
    val query: String = "",
    val queryResult: SqliteResult? = null,
    val queryError: String? = null,
    val message: String? = null,
)

class SqliteViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(SqliteUiState())
    val state: StateFlow<SqliteUiState> = _state.asStateFlow()

    private var db: SqliteDb? = null
    private var path: String = ""

    fun open(dbPath: String) {
        if (dbPath == path && db != null) return
        path = dbPath
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val opened = runCatching {
                withContext(Dispatchers.IO) { SqliteDb.open(File(dbPath), getApplication<Application>().cacheDir) }
            }
            opened.onFailure { e ->
                _state.update { it.copy(loading = false, error = tr(R.string.c_sys_sqlite_open_failed, e.message.orEmpty())) }
                return@launch
            }
            db?.close()
            db = opened.getOrThrow()
            val tables = withContext(Dispatchers.IO) { db!!.listTables() }
            _state.update {
                it.copy(
                    loading = false,
                    name = File(dbPath).name,
                    isCopy = db!!.isCopy,
                    tables = tables,
                    selectedTable = tables.firstOrNull()?.name,
                )
            }
            _state.value.selectedTable?.let { selectTable(it) }
        }
    }

    fun selectTable(name: String) {
        val current = db ?: return
        viewModelScope.launch {
            _state.update { it.copy(selectedTable = name, offset = 0, queryResult = null, queryError = null) }
            loadPage(current, name, 0)
        }
    }

    fun nextPage() {
        val current = db ?: return
        val s = _state.value
        val table = s.selectedTable ?: return
        if (s.offset + PAGE >= s.totalCount) return
        viewModelScope.launch { loadPage(current, table, s.offset + PAGE) }
    }

    fun prevPage() {
        val current = db ?: return
        val s = _state.value
        val table = s.selectedTable ?: return
        if (s.offset == 0) return
        viewModelScope.launch { loadPage(current, table, (s.offset - PAGE).coerceAtLeast(0)) }
    }

    private suspend fun loadPage(current: SqliteDb, table: String, offset: Int) {
        val result = runCatching {
            withContext(Dispatchers.IO) {
                val rows = current.browse(table, PAGE, offset)
                val total = current.count(table)
                val cols = runCatching { current.columns(table) }.getOrDefault(emptyList())
                Triple(rows, total, cols)
            }
        }
        result.onFailure { e ->
            _state.update { it.copy(queryError = tr(R.string.c_sys_sqlite_query_error, e.message.orEmpty())) }
            return
        }
        val (rows, total, cols) = result.getOrThrow()
        _state.update {
            it.copy(
                columns = cols,
                rows = rows.rows,
                rowIdColumn = rows.rowIdColumn,
                totalCount = total,
                offset = offset,
            )
        }
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun runQuery() {
        val current = db ?: return
        val sql = _state.value.query
        if (sql.isBlank()) return
        viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { current.runSql(sql) } }
            result.onFailure { e ->
                _state.update { it.copy(queryResult = null, queryError = tr(R.string.c_sys_sqlite_query_error, e.message.orEmpty())) }
                return@launch
            }
            _state.update { it.copy(queryResult = result.getOrThrow(), queryError = null) }
        }
    }

    fun saveCell(rowIndex: Int, column: String, value: String?) {
        val current = db ?: return
        val s = _state.value
        val table = s.selectedTable ?: return
        if (s.rowIdColumn < 0) return
        val rowId = s.rows.getOrNull(rowIndex)?.getOrNull(s.rowIdColumn)?.toLongOrNull() ?: return
        val clean = value?.ifBlank { null }
        viewModelScope.launch {
            val ok = runCatching { withContext(Dispatchers.IO) { current.updateCell(table, column, rowId, clean) } }.isSuccess
            if (ok) {
                _state.update { it.copy(message = tr(R.string.c_sys_sqlite_cell_saved)) }
                loadPage(current, table, s.offset)
            } else {
                _state.update { it.copy(message = tr(R.string.c_sys_sqlite_query_error, "")) }
            }
        }
    }

    fun deleteRow(rowIndex: Int) {
        val current = db ?: return
        val s = _state.value
        val table = s.selectedTable ?: return
        if (s.rowIdColumn < 0) return
        val rowId = s.rows.getOrNull(rowIndex)?.getOrNull(s.rowIdColumn)?.toLongOrNull() ?: return
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { current.deleteRow(table, rowId) } }
            _state.update { it.copy(message = tr(R.string.c_sys_sqlite_row_deleted)) }
            loadPage(current, table, s.offset)
        }
    }

    fun addRow(values: List<String?>) {
        val current = db ?: return
        val s = _state.value
        val table = s.selectedTable ?: return
        val cols = s.columns.map { it.name }
        if (cols.isEmpty()) return
        viewModelScope.launch {
            val ok = runCatching {
                withContext(Dispatchers.IO) { current.insertRow(table, cols, values.map { it?.ifBlank { null } }) }
            }.isSuccess
            _state.update { it.copy(message = if (ok) tr(R.string.c_sys_sqlite_row_added) else tr(R.string.c_sys_sqlite_query_error, "")) }
            if (ok) loadPage(current, table, s.offset)
        }
    }

    fun saveCopy() {
        val current = db ?: return
        viewModelScope.launch {
            val out = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(Environment.getExternalStorageDirectory(), "Solina/SQLite").apply { mkdirs() }
                    val dest = File(dir, _state.value.name)
                    File(current.openedPath).copyTo(dest, overwrite = true)
                    dest
                }
            }
            out.onSuccess { dest ->
                _state.update { it.copy(message = tr(R.string.c_sys_sqlite_saved_copy, dest.path)) }
            }
            out.onFailure { e ->
                _state.update { it.copy(message = tr(R.string.c_sys_sqlite_query_error, e.message.orEmpty())) }
            }
        }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        db?.close()
        super.onCleared()
    }

    companion object {
        const val PAGE = 100
    }
}
