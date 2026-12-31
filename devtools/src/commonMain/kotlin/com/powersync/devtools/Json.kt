package com.powersync.devtools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64
import kotlin.time.Instant

internal val JsonElement?.stringValue: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.intValue: Int?
    get() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

internal val JsonElement?.doubleValue: Double?
    get() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

internal val JsonElement?.objectValue: JsonObject?
    get() = this as? JsonObject

internal val JsonElement?.arrayValue: JsonArray?
    get() = this as? JsonArray

internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

internal fun jsonObjectOf(vararg entries: Pair<String, Any?>): JsonObject = JsonObject(entries.associate { it.first to it.second.toJson() })

/**
 * Converts SDK values to JSON. Blobs become `{ "binary": "<base64>" }`, and instants become epoch
 * milliseconds.
 */
internal fun Any?.toJson(): JsonElement =
    when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is ByteArray -> jsonObjectOf("binary" to Base64.encode(this))
        is Instant -> JsonPrimitive(toEpochMilliseconds())
        is Map<*, *> -> JsonObject(entries.associate { (key, value) -> key.toString() to value.toJson() })
        is Iterable<*> -> JsonArray(map { it.toJson() })
        else -> JsonPrimitive(toString())
    }

/**
 * The value to bind for a `?` placeholder. Booleans become 1 or 0, as SQLite stores them.
 */
internal fun JsonElement.toSqlParameter(): Any? =
    when (this) {
        is JsonNull -> {
            null
        }

        is JsonPrimitive -> {
            when {
                isString -> content
                booleanOrNull != null -> if (booleanOrNull == true) 1L else 0L
                else -> longOrNull ?: doubleOrNull ?: content
            }
        }

        else -> {
            toString()
        }
    }
