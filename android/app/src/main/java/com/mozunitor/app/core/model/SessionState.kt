package com.mozunitor.app.core.model

sealed interface SessionState {
    data object LoggedOut : SessionState
    data object LoggingIn : SessionState
    data class LoggedIn(val csrf: String, val scope: String) : SessionState
    data class Error(val kind: ApiError) : SessionState
}
