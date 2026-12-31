package eu.kanade.tachiyomi.data.sync

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import tachiyomi.data.Database
import tachiyomi.data.Extension_storeQueries

/** The real queries and table of the extension stores. The app's own driver doesn't load in a unit test. */
internal fun inMemoryExtensionStores(): Extension_storeQueries {
    val driver = AndroidSqlDriver(SQLiteDatabase.create(null))
    Database.Schema.create(driver)
    return Extension_storeQueries(driver)
}

private class AndroidSqlDriver(private val database: SQLiteDatabase) : SqlDriver {
    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        // Of the schema, only this table is needed
        if (identifier != null || sql.startsWith("CREATE TABLE extension_store")) {
            database.compileStatement(sql).use { statement ->
                binders?.invoke(Binder(statement))
                statement.execute()
            }
        }
        return QueryResult.Value(0L)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        require(parameters == 0) { "Not needed so far" }
        return QueryResult.Value(database.rawQuery(sql, null).use { mapper(Row(it)).value })
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> = throw UnsupportedOperationException()
    override fun currentTransaction(): Transacter.Transaction? = null
    override fun addListener(vararg queryKeys: String, listener: Query.Listener) = Unit
    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) = Unit
    override fun notifyListeners(vararg queryKeys: String) = Unit
    override fun close() = database.close()

    private class Binder(private val statement: SQLiteStatement) : SqlPreparedStatement {
        private fun <T : Any> bind(index: Int, value: T?, bind: (Int, T) -> Unit) {
            if (value == null) statement.bindNull(index + 1) else bind(index + 1, value)
        }

        override fun bindBytes(index: Int, bytes: ByteArray?) = bind(index, bytes, statement::bindBlob)
        override fun bindLong(index: Int, long: Long?) = bind(index, long, statement::bindLong)
        override fun bindDouble(index: Int, double: Double?) = bind(index, double, statement::bindDouble)
        override fun bindString(index: Int, string: String?) = bind(index, string, statement::bindString)
        override fun bindBoolean(index: Int, boolean: Boolean?) = bindLong(index, boolean?.let { if (it) 1L else 0L })
    }

    private class Row(private val cursor: Cursor) : SqlCursor {
        private fun <T> at(index: Int, read: (Int) -> T): T? = if (cursor.isNull(index)) null else read(index)

        override fun next(): QueryResult<Boolean> = QueryResult.Value(cursor.moveToNext())
        override fun getString(index: Int): String? = at(index, cursor::getString)
        override fun getLong(index: Int): Long? = at(index, cursor::getLong)
        override fun getBytes(index: Int): ByteArray? = at(index, cursor::getBlob)
        override fun getDouble(index: Int): Double? = at(index, cursor::getDouble)
        override fun getBoolean(index: Int): Boolean? = getLong(index)?.let { it == 1L }
    }
}
