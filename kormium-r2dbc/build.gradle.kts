plugins {
    kotlin("multiplatform")
}

repositories {
    mavenCentral()
}

kotlin {
    explicitApi()

    jvmToolchain(21)

    jvm {
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
        }
    }

    sourceSets {
        val jvmMain by getting {
            dependencies {
                // The r2dbc driver returns core's ResultSet and implements core's
                // SuspendDatabase, so :kormium-core is part of the public API.
                api(project(":kormium-core"))
                // PostgresDialect (the ::uuid cast) is reused verbatim for SQL rendering.
                api(project(":kormium-postgres"))
                // MySqlDialect + MySqlJvmTypeMapper for the MySQL r2dbc factory.
                api(project(":kormium-mysql"))
                implementation("org.postgresql:r2dbc-postgresql:1.1.2.RELEASE")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
                // r2dbc-postgresql 1.1 annotates its API with JSpecify and ships the annotations
                // as `provided`, so Kotlin needs them on the compile classpath to read the
                // nullability off signatures like PostgresqlConnection.notifications.
                compileOnly("org.jspecify:jspecify:1.0.0")
                implementation("io.asyncer:r2dbc-mysql:1.4.3")
                implementation("io.r2dbc:r2dbc-pool:1.0.2.RELEASE")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.11.0")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test"))
                // Decimal + Instant round-trips over r2dbc (the two types the JDBC/native
                // suites cover but this backend otherwise would not).
                implementation(project(":kormium-decimal"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
                implementation("org.testcontainers:postgresql:1.21.4")
                implementation("org.testcontainers:mysql:1.21.4")
            }
        }
    }
}
