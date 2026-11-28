package io.github.kormium

import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonElement

/** Backend-specific conversion of a bound value to the driver's wire form. */
public interface TypeMapper {
    /** Converts [value] to the form bound as a parameter (e.g. UUID/Decimal → text). */
    public fun toParameter(value: Any?): Any?

    /**
     * Converts a raw SQL param (`execute` / `executeUpdate`) to what the driver binds. Kotlin value
     * types map like DSL literals via [toParameter]; anything else, e.g. driver-native objects,
     * passes through unchanged. Backends override it to add the types of their own modules.
     */
    public fun toRawParameter(value: Any?): Any? = when (value) {
        is Uuid, is Instant, is LocalDate, is LocalTime, is LocalDateTime, is JsonElement -> toParameter(value)
        else -> value
    }
}

internal fun TypeMapper.rawParams(params: Map<String, Any?>): Map<String, Any?> =
    params.mapValues { (_, value) -> toRawParameter(value) }

/**
 * Text-based mapping shared by drivers that bind values as text (libpq, and JDBC with
 * `stringtype=unspecified`). Non-primitive values are sent through toString(). Reading is
 * handled per column by [ColumnType.read], not here.
 */
public object StandardTypeMapper : TypeMapper {
    override fun toParameter(value: Any?): Any? = when (value) {
        // ByteArray passes through so backends can bind it as binary (blob/bytea) rather than text.
        null, is Boolean, is Int, is Long, is Double, is String, is ByteArray -> value
        else -> value.toString()
    }
}
