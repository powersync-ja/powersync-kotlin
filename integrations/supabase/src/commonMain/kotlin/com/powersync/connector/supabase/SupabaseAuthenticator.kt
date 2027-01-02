package com.powersync.connector.supabase

import com.powersync.connectors.Authenticator
import com.powersync.db.runWrapped
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Authenticates against PowerSync using the current Supabase session.
 * Supabase manages token persistence and automatic refresh through its Auth plugin.
 */
public open class SupabaseAuthenticator(
    public val supabaseClient: SupabaseClient,
) : Authenticator {
    public constructor(
        supabaseUrl: String,
        supabaseKey: String,
    ) : this(
        createSupabaseClient(supabaseUrl, supabaseKey) {
            install(Auth)
        },
    )

    init {
        require(supabaseClient.pluginManager.getPluginOrNull(Auth) != null) { "The Auth plugin must be installed on the Supabase client" }
    }

    private val refreshMutex = Mutex()

    /**
     * Get credentials for PowerSync.
     *
     * If the session has expired or is about to expire, it is refreshed first. The timer Supabase uses for automatic
     * refreshes doesn't run while the process is suspended, so the current session can hold an expired token.
     */
    override suspend fun resolveCredentials(): String =
        runWrapped {
            var session = currentSession()
            // Without automatic refreshes, the app is responsible for updating the session.
            if (supabaseClient.auth.config.alwaysAutoRefresh && session.expiresSoon()) {
                refreshMutex.withLock {
                    // A concurrent call might have refreshed the session already.
                    if (currentSession().expiresSoon()) {
                        supabaseClient.auth.refreshCurrentSession()
                    }
                }
                session = currentSession()
            }

            check(session.user != null) { "No user data" }
            session.accessToken
        }

    private fun currentSession(): UserSession {
        check(supabaseClient.auth.sessionStatus.value is SessionStatus.Authenticated) { "Supabase client is not authenticated" }
        return supabaseClient.auth.currentSessionOrNull() ?: error("Could not fetch Supabase credentials")
    }

    private fun UserSession.expiresSoon() = expiresAt <= Clock.System.now() + 1.minutes
}
