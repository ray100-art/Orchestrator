package com.orchestrator.app.data.account

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException

sealed interface GoogleAuthResult {
  class Token(val idToken: String) : GoogleAuthResult

  /** The person closed Google's account sheet. Not an error. */
  data object Cancelled : GoogleAuthResult

  data class Failed(val message: String) : GoogleAuthResult
}

interface GoogleAuth {
  /** False until a Google Cloud Web client ID is set for this build. */
  val available: Boolean

  /** [context] must be an Activity, because this shows Google's account sheet. */
  suspend fun idToken(context: Context): GoogleAuthResult
}

private const val NOT_SET_UP_MESSAGE = "Google sign-in isn't set up in this build yet."
private const val FAILED_MESSAGE = "Google sign-in didn't work. Try again."

class CredentialManagerGoogleAuth(private val webClientId: String) : GoogleAuth {
  override val available: Boolean = webClientId.isNotBlank()

  override suspend fun idToken(context: Context): GoogleAuthResult {
    if (!available) return GoogleAuthResult.Failed(NOT_SET_UP_MESSAGE)
    val option =
      GetGoogleIdOption.Builder().setServerClientId(webClientId).setFilterByAuthorizedAccounts(false).build()
    val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
    return try {
      val credential = CredentialManager.create(context).getCredential(context, request).credential
      if (
        credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
      ) {
        GoogleAuthResult.Token(GoogleIdTokenCredential.createFrom(credential.data).idToken)
      } else {
        GoogleAuthResult.Failed(FAILED_MESSAGE)
      }
    } catch (_: GetCredentialCancellationException) {
      GoogleAuthResult.Cancelled
    } catch (_: NoCredentialException) {
      GoogleAuthResult.Failed("No Google account is available. Add one to this phone and try again.")
    } catch (_: GetCredentialException) {
      GoogleAuthResult.Failed(FAILED_MESSAGE)
    } catch (_: GoogleIdTokenParsingException) {
      GoogleAuthResult.Failed(FAILED_MESSAGE)
    }
  }
}
