package com.powersync.connector.supabase

import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import com.powersync.inMemory
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.SupabaseClientBuilder
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration

internal suspend fun TestScope.databaseWithPendingUser(): PowerSyncDatabase {
    val db =
        PowerSyncDatabase.inMemory(
            scope = this,
            schema = Schema(Table("users", listOf(Column.text("name")))),
        )
    db.execute("INSERT INTO users (id, name) VALUES ('user-id', 'Alice')")
    return db
}

internal fun supabaseClient(
    configure: SupabaseClientBuilder.() -> Unit = {},
    status: suspend (HttpRequestData) -> HttpStatusCode,
): SupabaseClient =
    createSupabaseClient("https://example.supabase.co", "test-key") {
        httpEngine =
            MockEngine { request ->
                respond(
                    content = """{"code":"42501","message":"new row violates row-level security policy"}""",
                    status = status(request),
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        requestTimeout = Duration.INFINITE
        install(Postgrest)
        configure()
    }
