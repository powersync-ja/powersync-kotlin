package com.powersync.demos

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import com.powersync.PowerSyncDatabase
import com.powersync.androidexample.BuildConfig
import com.powersync.attachments.AttachmentQueue
import com.powersync.connector.supabase.SupabaseAuthenticator
import com.powersync.connector.supabase.SupabaseUploader
import com.powersync.sync.SyncOptions
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.RefreshFailureCause
import io.github.jan.supabase.auth.status.SessionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed class AuthState {
    data object SignedOut : AuthState()

    data object SignedIn : AuthState()
}

internal class AuthViewModel(
    private val supabase: SupabaseAuthenticator,
    private val uploader: SupabaseUploader,
    private val db: PowerSyncDatabase,
    private val navController: NavController,
    private val attachmentsQueue: AttachmentQueue?,
) : ViewModel() {
    private val auth = supabase.supabaseClient.auth
    private val _authState = MutableStateFlow<AuthState>(AuthState.SignedOut)
    val authState: StateFlow<AuthState> = _authState
    private val _userId = MutableStateFlow<String?>(null)
    val userId: StateFlow<String?> = _userId

    init {
        viewModelScope.launch {
            auth.sessionStatus.collect {
                when (it) {
                    is SessionStatus.Authenticated -> {
                        _authState.value = AuthState.SignedIn
                        _userId.value = it.session.user?.id
                        db.connect(
                            endpoint = BuildConfig.POWERSYNC_URL,
                            authenticator = supabase,
                            uploader = uploader,
                            // Diagnostics events give PowerSync DevTools the total operation count of each bucket.
                            options = SyncOptions(diagnostics = BuildConfig.DEBUG),
                        )
                        attachmentsQueue?.startSync()
                        if (navController.currentScreen.value is Screen.SignIn ||
                            navController.currentScreen.value is Screen.SignUp
                        ) {
                            navController.navigate(Screen.Home)
                        }
                    }
                    is SessionStatus.Initializing -> Logger.e("Loading from storage")
                    is SessionStatus.RefreshFailure -> {
                        when (it.cause) {
                            is RefreshFailureCause.NetworkError -> Logger.e("Network error occurred")
                            is RefreshFailureCause.InternalServerError -> Logger.e("Internal server error occurred")
                        }
                    }
                    is SessionStatus.NotAuthenticated -> {
                        db.disconnectAndClear()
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
            attachmentsQueue?.clearQueue()
            attachmentsQueue?.close()
            auth.signOut()
        } catch (e: Exception) {
            Logger.e("Error signing out: $e")
        } finally {
            _authState.value = AuthState.SignedOut
        }
    }
}
