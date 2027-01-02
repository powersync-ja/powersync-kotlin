package com.powersync.connector.supabase

import com.powersync.PowerSyncException
import com.powersync.connectors.PowerSyncBackendConnector
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFailsWith

class SupabaseAuthenticatorTest {
    @Test
    fun resolvesCurrentSessionWithoutPostgrest() =
        runTest {
            val client =
                createSupabaseClient("https://example.supabase.co", "test-key") {
                    install(Auth) {
                        autoLoadFromStorage = false
                        autoSaveToStorage = false
                        alwaysAutoRefresh = false
                    }
                }
            try {
                val authenticator = SupabaseAuthenticator(client)
                val error = assertFailsWith<PowerSyncException> { authenticator.resolveCredentials() }
                error.cause!!.message shouldBe "Supabase client is not authenticated"

                val session =
                    UserSession(
                        accessToken = "first-token",
                        refreshToken = "refresh-token",
                        expiresIn = 3600,
                        tokenType = "bearer",
                        user = UserInfo(aud = "authenticated", id = "user-id"),
                    )
                client.auth.importSession(session)
                authenticator.resolveCredentials() shouldBe "first-token"

                client.auth.importSession(session.copy(accessToken = "refreshed-token"))
                authenticator.resolveCredentials() shouldBe "refreshed-token"
            } finally {
                client.close()
            }
        }

    @Test
    fun refreshesExpiredSessionOnce() =
        runTest {
            var refreshes = 0
            val client = refreshingClient { refreshes++ }
            try {
                val authenticator = SupabaseAuthenticator(client)
                // Not starting the refresh timer here simulates a process that was suspended.
                client.auth.importSession(session("old-token", expiresIn = 0), autoRefresh = false)

                List(3) { async { authenticator.resolveCredentials() } }.awaitAll() shouldBe List(3) { "new-token" }
                refreshes shouldBe 1
            } finally {
                client.close()
            }
        }

    @Test
    fun refreshesSessionAboutToExpire() =
        runTest {
            val client = refreshingClient()
            try {
                val authenticator = SupabaseAuthenticator(client)
                client.auth.importSession(session("old-token", expiresIn = 20), autoRefresh = false)
                authenticator.resolveCredentials() shouldBe "new-token"
            } finally {
                client.close()
            }
        }

    @Test
    fun doesNotRefreshIfAutomaticRefreshesAreDisabled() =
        runTest {
            val client = refreshingClient(alwaysAutoRefresh = false) { error("Should not refresh") }
            try {
                val authenticator = SupabaseAuthenticator(client)
                client.auth.importSession(session("old-token", expiresIn = 20))
                authenticator.resolveCredentials() shouldBe "old-token"
            } finally {
                client.close()
            }
        }

    @Suppress("DEPRECATION")
    @Test
    fun legacyConnectorRefreshesExpiredSession() =
        runTest {
            val client = refreshingClient()
            try {
                client.auth.importSession(session("old-token", expiresIn = 0), autoRefresh = false)
                val connector = SupabaseConnector(client, "https://example.powersync.com")
                connector.fetchCredentials().token shouldBe "new-token"
            } finally {
                client.close()
            }
        }

    private fun session(
        accessToken: String,
        expiresIn: Long,
    ) = UserSession(
        accessToken = accessToken,
        refreshToken = "refresh-token",
        expiresIn = expiresIn,
        tokenType = "bearer",
        user = UserInfo(aud = "authenticated", id = "user-id"),
    )

    @OptIn(SupabaseInternal::class)
    private fun refreshingClient(
        alwaysAutoRefresh: Boolean = true,
        onRefresh: () -> Unit = {},
    ) = createSupabaseClient("https://example.supabase.co", "test-key") {
        httpEngine =
            MockEngine {
                onRefresh()
                respond(
                    Json.encodeToString(session("new-token", expiresIn = 3600)),
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        install(Auth) {
            autoLoadFromStorage = false
            autoSaveToStorage = false
            this.alwaysAutoRefresh = alwaysAutoRefresh
        }
        install(Postgrest)
    }

    @Suppress("DEPRECATION")
    @Test
    fun legacyConnectorStillProvidesCredentialsAndCaching() =
        runTest {
            val client =
                createSupabaseClient("https://example.supabase.co", "test-key") {
                    install(Auth) {
                        autoLoadFromStorage = false
                        autoSaveToStorage = false
                        alwaysAutoRefresh = false
                    }
                    install(Postgrest)
                }
            try {
                client.auth.importSession(
                    UserSession(
                        accessToken = "legacy-token",
                        refreshToken = "refresh-token",
                        expiresIn = 3600,
                        tokenType = "bearer",
                        user = UserInfo(aud = "authenticated", id = "user-id"),
                    ),
                )
                val connector = SupabaseConnector(client, "https://example.powersync.com")
                val legacy: PowerSyncBackendConnector = connector
                connector.powerSyncEndpoint shouldBe "https://example.powersync.com"
                legacy.fetchCredentials()!!.endpoint shouldBe "https://example.powersync.com"
                legacy.getCredentialsCached()!!.token shouldBe "legacy-token"
                legacy.invalidateCredentials()
                legacy.getCredentialsCached()!!.token shouldBe "legacy-token"
            } finally {
                client.close()
            }
        }
}
