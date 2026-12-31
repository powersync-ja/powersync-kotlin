package com.powersync.db

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteStatement
import com.powersync.PowerSyncException

/**
 * The storage type of a value in SQLite.
 */
public enum class ColumnType {
    INTEGER,
    FLOAT,
    TEXT,
    BLOB,
    NULL,
}

public interface SqlCursor {
    public fun getBoolean(index: Int): Boolean?

    public fun getBytes(index: Int): ByteArray?

    public fun getDouble(index: Int): Double?

    public fun getLong(index: Int): Long?

    public fun getString(index: Int): String?

    public fun columnName(index: Int): String?

    /**
     * The SQLite storage type of the value at [index]. Read the value with the getter that matches
     * it, for example [getLong] for [ColumnType.INTEGER].
     *
     * @throws UnsupportedOperationException if this cursor cannot report types.
     */
    public fun getType(index: Int): ColumnType = throw UnsupportedOperationException("This cursor does not report column types.")

    public val columnCount: Int

    public val columnNames: Map<String, Int>
}

private inline fun <T> SqlCursor.getColumnValue(
    name: String,
    getValue: (Int) -> T?,
): T {
    val index = columnNames[name] ?: throw IllegalArgumentException("Column '$name' not found")
    return getValue(index) ?: throw IllegalArgumentException("Null value found for column '$name'")
}

internal class StatementBasedCursor(
    private val stmt: SQLiteStatement,
) : SqlCursor {
    override fun getBoolean(index: Int): Boolean? = getNullable(index) { index -> stmt.getLong(index) != 0L }

    override fun getBytes(index: Int): ByteArray? = getNullable(index, SQLiteStatement::getBlob)

    override fun getDouble(index: Int): Double? = getNullable(index, SQLiteStatement::getDouble)

    override fun getLong(index: Int): Long? = getNullable(index, SQLiteStatement::getLong)

    override fun getString(index: Int): String? = getNullable(index, SQLiteStatement::getText)

    private inline fun <T> getNullable(
        index: Int,
        read: SQLiteStatement.(Int) -> T,
    ): T? =
        if (stmt.isNull(index)) {
            null
        } else {
            stmt.read(index)
        }

    override fun columnName(index: Int): String? = stmt.getColumnName(index)

    override fun getType(index: Int): ColumnType =
        when (stmt.getColumnType(index)) {
            SQLITE_DATA_INTEGER -> ColumnType.INTEGER
            SQLITE_DATA_FLOAT -> ColumnType.FLOAT
            SQLITE_DATA_TEXT -> ColumnType.TEXT
            SQLITE_DATA_BLOB -> ColumnType.BLOB
            else -> ColumnType.NULL
        }

    override val columnCount: Int
        get() = stmt.getColumnCount()

    override val columnNames: Map<String, Int> by lazy {
        buildMap {
            stmt.getColumnNames().forEachIndexed { index, key ->
                val finalKey =
                    if (containsKey(key)) {
                        var index = 1
                        val basicKey = "$key&JOIN"
                        var finalKey = basicKey + index
                        while (containsKey(finalKey)) {
                            finalKey = basicKey + ++index
                        }
                        finalKey
                    } else {
                        key
                    }

                put(finalKey, index)
            }
        }
    }
}

private inline fun <T> SqlCursor.getColumnValueOptional(
    name: String,
    getValue: (Int) -> T?,
): T? = columnNames[name]?.let { getValue(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getBoolean(name: String): Boolean = getColumnValue(name) { getBoolean(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getBytes(name: String): ByteArray = getColumnValue(name) { getBytes(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getDouble(name: String): Double = getColumnValue(name) { getDouble(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getLong(name: String): Long = getColumnValue(name) { getLong(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getString(name: String): String = getColumnValue(name) { getString(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getBooleanOptional(name: String): Boolean? = getColumnValueOptional(name) { getBoolean(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getBytesOptional(name: String): ByteArray? = getColumnValueOptional(name) { getBytes(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getDoubleOptional(name: String): Double? = getColumnValueOptional(name) { getDouble(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getLongOptional(name: String): Long? = getColumnValueOptional(name) { getLong(it) }

@Throws(PowerSyncException::class, IllegalArgumentException::class)
public fun SqlCursor.getStringOptional(name: String): String? = getColumnValueOptional(name) { getString(it) }
