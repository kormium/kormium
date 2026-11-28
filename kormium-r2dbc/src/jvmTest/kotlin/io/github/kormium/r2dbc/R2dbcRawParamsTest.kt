@file:OptIn(io.github.kormium.DelicateKormiumApi::class)

package io.github.kormium.r2dbc

import io.github.kormium.Catalog
import io.github.kormium.Vector
import io.github.kormium.database.SuspendDatabase
import io.github.kormium.suspendAutocommit
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Raw SQL binds every Kotlin value type of the Postgres modules without a cast, like the JDBC driver. */
class R2dbcRawParamsTest {

    private object RawCatalog : Catalog

    private val dockerAvailable = DockerClientFactory.instance().isDockerAvailable
    private var container: PostgreSQLContainer<*>? = null
    private var db: SuspendDatabase<RawCatalog>? = null

    @BeforeTest
    fun setUp() {
        if (!dockerAvailable) return
        val pg = PostgreSQLContainer(DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres"))
        pg.start()
        container = pg
        db = createR2dbcDatabase(
            host = pg.host,
            port = pg.firstMappedPort,
            database = pg.databaseName,
            user = pg.username,
            password = pg.password,
            poolSize = 1,
        )
    }

    @AfterTest
    fun tearDown() {
        db?.close()
        container?.stop()
    }

    @Test
    fun rawSqlBindsKotlinValueTypesWithoutCasts() {
        if (!dockerAvailable) return
        val id = Uuid.random()
        val checks = listOf(
            ":id = '$id'::uuid",
            ":at = timestamptz '2024-01-02 03:04:05+00'",
            ":day = date '2024-01-02'",
            ":time = time '03:04:05'",
            ":dateTime = timestamp '2024-01-02 03:04:05'",
            ":doc ->> 'a' = 'b'",
            ":embedding = '[1,2]'::vector",
        )
        val typed = runBlocking {
            db!!.suspendAutocommit {
                executeUpdate("CREATE EXTENSION IF NOT EXISTS vector", params = emptyMap(), invalidates = emptyList())
                execute(
                    "SELECT ${checks.joinToString()}",
                    params = mapOf(
                        "id" to id,
                        "at" to Instant.parse("2024-01-02T03:04:05Z"),
                        "day" to LocalDate.parse("2024-01-02"),
                        "time" to LocalTime.parse("03:04:05"),
                        "dateTime" to LocalDateTime.parse("2024-01-02T03:04:05"),
                        "doc" to buildJsonObject { put("a", JsonPrimitive("b")) },
                        "embedding" to Vector.of(1f, 2f),
                    ),
                    invalidates = emptyList(),
                ) { rs -> checks.indices.map { rs.getBoolean(it) } }
            }
        }
        assertEquals(listOf(checks.map { true }), typed)
    }
}
