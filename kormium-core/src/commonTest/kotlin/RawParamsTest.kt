@file:OptIn(io.github.kormium.DelicateKormiumApi::class)

import io.github.kormium.autocommit
import io.github.kormium.suspendAutocommit
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant
import kotlin.uuid.Uuid

class RawParamsTest {

    private class DriverValue

    @Test
    fun rawParamsMapKotlinValueTypesAndKeepTheRest() {
        val db = DatabaseMock().apply { result = 0L }
        val id = Uuid.random()
        val native = DriverValue()
        db.autocommit {
            executeUpdate(
                "UPDATE t SET a = :id",
                params = mapOf(
                    "id" to id,
                    "at" to Instant.parse("2024-01-02T03:04:05Z"),
                    "day" to LocalDate.parse("2024-01-02"),
                    "time" to LocalTime.parse("03:04:05"),
                    "dateTime" to LocalDateTime.parse("2024-01-02T03:04:05"),
                    "json" to JsonPrimitive("x"),
                    "native" to native,
                    "n" to 1,
                    "none" to null,
                ),
                invalidates = emptyList(),
            )
        }
        val bound = db.internalParams
        assertEquals(id.toString(), bound["id"])
        assertEquals("2024-01-02T03:04:05Z", bound["at"])
        assertEquals("2024-01-02", bound["day"])
        assertEquals("03:04:05", bound["time"])
        assertEquals("2024-01-02T03:04:05", bound["dateTime"])
        assertEquals("\"x\"", bound["json"])
        assertSame(native, bound["native"])
        assertEquals(1, bound["n"])
        assertEquals(null, bound["none"])
    }

    @Test
    fun suspendRawQueryMapsUuid() = runTest {
        val db = DatabaseMock()
        val id = Uuid.random()
        db.suspendAutocommit { execute("SELECT :id", params = mapOf("id" to id), invalidates = emptyList()) { it.getInt(0) } }
        assertEquals(id.toString(), db.internalParams["id"])
    }
}
