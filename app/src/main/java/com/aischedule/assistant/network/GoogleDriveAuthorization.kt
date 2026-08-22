package com.aischedule.assistant.network

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface DriveAuthorizationState {
    data class Authorized(
        val accessToken: String,
        val accountEmail: String,
        val displayName: String?
    ) : DriveAuthorizationState

    data object RequiresUserAction : DriveAuthorizationState
    data class Failed(val message: String) : DriveAuthorizationState
}

/** Google Drive의 앱 생성 파일만 다루는 최소 OAuth 범위를 요청합니다. */
object GoogleDriveAuthorization {
    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val GOOGLE_ACCOUNT_TYPE = "com.google"

    val scopes: List<Scope>
        get() = listOf(Scope(DRIVE_FILE_SCOPE))

    fun request(
        accountEmail: String? = null,
        selectAccount: Boolean = false
    ): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)

        accountEmail?.trim()?.takeIf { it.isNotBlank() }?.let {
            builder.setAccount(Account(it, GOOGLE_ACCOUNT_TYPE))
        }
        if (selectAccount) {
            builder.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        }
        return builder.build()
    }

    suspend fun authorizeSilently(
        context: Context,
        expectedAccountEmail: String
    ): DriveAuthorizationState = withContext(Dispatchers.IO) {
        try {
            val result = Tasks.await(
                Identity.getAuthorizationClient(context.applicationContext)
                    .authorize(request(accountEmail = expectedAccountEmail))
            )
            if (result.hasResolution()) return@withContext DriveAuthorizationState.RequiresUserAction

            val token = result.accessToken?.takeIf { it.isNotBlank() }
                ?: return@withContext DriveAuthorizationState.Failed("Google Drive 인증 토큰을 받지 못했습니다.")
            val account = result.toGoogleSignInAccount()
            DriveAuthorizationState.Authorized(
                accessToken = token,
                accountEmail = account?.email ?: expectedAccountEmail,
                displayName = account?.displayName
            )
        } catch (e: Exception) {
            DriveAuthorizationState.Failed(e.cause?.message ?: e.message ?: "Google Drive 인증에 실패했습니다.")
        }
    }

    suspend fun clearCachedToken(context: Context, token: String) = withContext(Dispatchers.IO) {
        Tasks.await(
            Identity.getAuthorizationClient(context.applicationContext).clearToken(
                ClearTokenRequest.builder().setToken(token).build()
            )
        )
    }

    fun revokeRequest(accountEmail: String): RevokeAccessRequest =
        RevokeAccessRequest.builder()
            .setAccount(Account(accountEmail, GOOGLE_ACCOUNT_TYPE))
            .setScopes(scopes)
            .build()
}
