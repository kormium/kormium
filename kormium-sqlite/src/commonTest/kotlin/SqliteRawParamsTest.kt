@file:OptIn(io.github.kormium.DelicateKormiumApi::class)

import io.github.kormium.autocommit
import io.github.kormium.createSqliteDatabase
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SqliteRawParamsTest {

    @Test
    fun rawSqlBindsKotlinValueTypesAsText() {
        val id = Uuid.random()
        val checks = listOf(
            ":id = '$id'",
            ":at = '2024-01-02T03:04:05Z'",
            ":day = '2024-01-02'",
            ":time = '03:04:05'",
            ":dateTime = '2024-01-02T03:04:05'",
            "json_extract(:doc, '$.a') = 'b'",
        )
        val typed = createSqliteDatabase().use { db ->
            db.autocommit {
                execute(
                    "SELECT ${checks.joinToString()}",
                    params = mapOf(
                        "id" to id,
                        "at" to Instant.parse("2024-01-02T03:04:05Z"),
                        "day" to LocalDate.parse("2024-01-02"),
                        "time" to LocalTime.parse("03:04:05"),
                        "dateTime" to LocalDateTime.parse("2024-01-02T03:04:05"),
                        "doc" to buildJsonObject { put("a", JsonPrimitive("b")) },
                    ),
                    invalidates = emptyList(),
                ) { rs -> checks.indices.map { rs.getBoolean(it) } }
            }
        }
        assertEquals(listOf(checks.map { true }), typed)
    }
}
