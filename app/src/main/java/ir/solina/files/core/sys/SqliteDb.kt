package ir.solina.files.core.sys

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File

// Batch C: SQLite viewer/editor on top of Android's built-in
// android.database.sqlite. No new dependency.
data class SqliteTable(val name: String, val sql: String?)

data class SqliteColumn(val name: String, val type: String, val notNull: Boolean, val primaryKey: Boolean)

data class SqliteResult(
    val columns: List<String>,
    val rows: List<List<String?>>,
    // Index of the rowid column in columns, or -1 when the table has none
    // (WITHOUT ROWID tables): then rows cannot be edited in place.
    val rowIdColumn: Int = -1,
    val affected: Int = -1,
)

class SqliteDb private constructor(
    private val db: SQLiteDatabase,
    val openedPath: String,
    // True when the file could not be opened for writing and a cache copy
    // was opened instead: edits land in the copy, not the original file.
    val isCopy: Boolean,
    val originalPath: String,
) {
    companion object {
        fun open(file: File, cacheDir: File): SqliteDb {
            runCatching {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
            }.onSuccess { return SqliteDb(it, file.path, false, file.path) }
            val copy = File(cacheDir, "sqlite-" + System.currentTimeMillis() + "-" + file.name)
            file.copyTo(copy, overwrite = true)
            val opened = SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE)
            return SqliteDb(opened, copy.path, true, file.path)
        }
    }

    fun close() = runCatching { db.close() }

    fun listTables(): List<SqliteTable> {
        val out = ArrayList<SqliteTable>()
        db.rawQuery(
            "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            null,
        ).use { c ->
            while (c.moveToNext()) out += SqliteTable(c.getString(0), c.getString(1))
        }
        return out
    }

    fun columns(table: String): List<SqliteColumn> {
        val out = ArrayList<SqliteColumn>()
        db.rawQuery("PRAGMA table_info(" + quoteIdent(table) + ")", null).use { c ->
            while (c.moveToNext()) {
                out += SqliteColumn(
                    name = c.getString(1),
                    type = c.getString(2).orEmpty(),
                    notNull = c.getInt(3) == 1,
                    primaryKey = c.getInt(5) > 0,
                )
            }
        }
        return out
    }

    fun browse(table: String, limit: Int = 100, offset: Int = 0): SqliteResult {
        // Prefer rowid so rows can be edited/deleted; WITHOUT ROWID tables
        // throw here and fall back to a plain select.
        runCatching {
            val sql = "SELECT rowid, * FROM " + quoteIdent(table) + " LIMIT ? OFFSET ?"
            return readResult(db.rawQuery(sql, arrayOf(limit.toString(), offset.toString())), rowIdColumn = 0)
        }
        val sql = "SELECT * FROM " + quoteIdent(table) + " LIMIT ? OFFSET ?"
        return readResult(db.rawQuery(sql, arrayOf(limit.toString(), offset.toString())), rowIdColumn = -1)
    }

    fun count(table: String): Long {
        db.rawQuery("SELECT COUNT(*) FROM " + quoteIdent(table), null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun runSql(sql: String): SqliteResult {
        val head = sql.trimStart().take(20).uppercase()
        if (head.startsWith("SELECT") || head.startsWith("WITH") || head.startsWith("EXPLAIN") || head.startsWith("PRAGMA")) {
            return readResult(db.rawQuery(sql, null), rowIdColumn = -1)
        }
        val affected = runCatching { db.compileStatement(sql).executeUpdateDelete() }.getOrElse {
            db.execSQL(sql)
            -1
        }
        return SqliteResult(emptyList(), emptyList(), affected = affected)
    }

    fun updateCell(table: String, column: String, rowId: Long, value: String?) {
        val sql = "UPDATE " + quoteIdent(table) + " SET " + quoteIdent(column) + " = ? WHERE rowid = ?"
        db.execSQL(sql, arrayOf<Any?>(value, rowId))
    }

    fun deleteRow(table: String, rowId: Long) {
        db.execSQL("DELETE FROM " + quoteIdent(table) + " WHERE rowid = ?", arrayOf<Any?>(rowId))
    }

    fun insertRow(table: String, columns: List<String>, values: List<String?>) {
        val names = columns.joinToString(", ") { quoteIdent(it) }
        val marks = columns.joinToString(", ") { "?" }
        db.execSQL(
            "INSERT INTO " + quoteIdent(table) + " (" + names + ") VALUES (" + marks + ")",
            values.map { it as Any? }.toTypedArray(),
        )
    }

    private fun readResult(cursor: android.database.Cursor, rowIdColumn: Int): SqliteResult {
        cursor.use { c ->
            val cols = (0 until c.columnCount).map { c.getColumnName(it) }
            val rows = ArrayList<List<String?>>()
            var guard = 0
            while (c.moveToNext() && guard < 2000) {
                guard++
                rows += (0 until c.columnCount).map { i -> if (c.isNull(i)) null else c.getString(i) }
            }
            return SqliteResult(cols, rows, rowIdColumn = rowIdColumn)
        }
    }

    private fun quoteIdent(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
}
