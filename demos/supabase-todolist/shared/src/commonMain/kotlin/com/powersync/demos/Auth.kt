package com.powersync.demos

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import com.powersync.ExperimentalCheckpointRequestsApi
import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.PowerSyncDatabase
import com.powersync.connector.supabase.SupabaseAuthenticator
import com.powersync.connector.supabase.SupabaseUploader
import com.powersync.sync.CheckpointMode
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.RefreshFailureCause
import io.github.jan.supabase.auth.status.SessionStatus
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class AuthOptions(
    /**
     * Whether the auth view mode is responsible for connecting to PowerSync.
     * This is a simplification we use in the default example. When starting the
     * androidBackgroundSync app, this is false because we're connecting from a
     * foreground service.
     */
    val connectFromViewModel: Boolean,
)

sealed class AuthState {
    data object SignedOut : AuthState()

    data object SignedIn : AuthState()
}

internal class AuthViewModel(
    private val supabase: SupabaseAuthenticator,
    private val uploader: SupabaseUploader,
    private val db: PowerSyncDatabase,
    private val navController: NavController,
    authOptions: AuthOptions,
) : ViewModel() {
    private val auth = supabase.supabaseClient.auth
    private val _authState = MutableStateFlow<AuthState>(AuthState.SignedOut)
    val authState: StateFlow<AuthState> = _authState
    private val _userId = MutableStateFlow<String?>(null)
    val userId: StateFlow<String?> = _userId

    init {
        if (authOptions.connectFromViewModel) {
            viewModelScope.launch {
                auth.sessionStatus.collect {
                    when (it) {
                        is SessionStatus.Authenticated -> {
                            db.connect(
                                endpoint = Config.POWERSYNC_URL,
                                authenticator = supabase,
                                uploader = uploader,
                                options =
                                    SyncOptions(
                                        newClientImplementation = true,
                                        // Diagnostics events give PowerSync DevTools the total operation count of each bucket.
                                        diagnostics = true,
                                        checkpointMode = if (Config.USE_CHECKPOINT_REQUESTS) {
                                            @OptIn(ExperimentalCheckpointRequestsApi::class)
                                            CheckpointMode.Requests()
                                        } else {
                                            CheckpointMode.Legacy
                                        },
                                        clientConfiguration =
                                            SyncClientConfiguration.ExtendedConfig {
                                                install(Logging) {
                                                    level = LogLevel.ALL
                                                    logger =
                                                        object :
                                                            io.ktor.client.plugins.logging.Logger {
                                                            override fun log(message: String) {
                                                                Logger.d { message }
                                                            }
                                                        }
                                                }
                                            },
                                        appMetadata = mapOf(
                                            "appVersion" to Config.APP_VERSION
                                        ),
                                    ),
                            )
                        }

                        is SessionStatus.NotAuthenticated -> {
                            db.disconnectAndClear()
                        }

                        else -> {
                            // Ignore
                        }
                    }
                }
            }
        }

        viewModelScope.launch {
            auth.sessionStatus.collect {
                when (it) {
                    is SessionStatus.Authenticated -> {
                        _authState.value = AuthState.SignedIn
                        _userId.value = it.session.user?.id
                        navController.navigate(Screen.Home)
                    }

                    SessionStatus.Initializing -> Logger.e("Loading from storage")
                    is SessionStatus.RefreshFailure -> {
                        when (it.cause) {
                            is RefreshFailureCause.NetworkError -> Logger.e("Network error occurred")
                            is RefreshFailureCause.InternalServerError -> Logger.e("Internal server error occurred")
                        }
                    }

                    is SessionStatus.NotAuthenticated -> {
                        _authState.value = AuthState.SignedOut
                        navController.navigate(Screen.SignIn)
                    }
                }
            }
        }
    }

    suspend fun signIn(
        email: String,
        password: String,
    ) {
        auth.signInWith(Email) {
            this.email = email
            this.password = password
        }
        _authState.value = AuthState.SignedIn
    }

    suspend fun signUp(
        email: String,
        password: String,
    ) {
        auth.signUpWith(Email) {
            this.email = email
            this.password = password
        }
        _authState.value = AuthState.SignedIn
    }

    suspend fun signOut() {
        try {
            auth.signOut()
        } catch (e: Exception) {
            Logger.e("Error signing out: $e")
        } finally {
            _authState.value = AuthState.SignedOut
        }
    }
}
