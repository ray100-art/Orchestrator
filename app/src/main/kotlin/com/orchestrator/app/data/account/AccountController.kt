package com.orchestrator.app.data.account

import android.content.Context
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.ProviderKey
import com.orchestrator.app.data.mock.SaveKeyResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AccountState(
  val signedIn: Boolean = false,
  val preview: Boolean = false,
  val loading: Boolean = false,
  val user: AccountUser? = null,
  val keys: List<ProviderKey> = emptyList(),
  /** Why the account or its keys couldn't be loaded. */
  val loadError: String? = null,
  /** Shown on the sign-in screen, such as why the person was signed out. */
  val signInNotice: String? = null,
)

/**
 * The signed-in account, its keys, and the rules for when a session ends.
 *
 * @param onRealKeys tells the sample chat screens which providers really have keys.
 */
class AccountController(
  private val gateway: AccountGateway,
  private val previewGateway: AccountGateway,
  val google: GoogleAuth,
  private val scope: CoroutineScope,
  startSignedIn: Boolean,
  private val onRealKeys: (List<ProviderKey>) -> Unit = {},
) {
  private val _state = MutableStateFlow(AccountState(signedIn = startSignedIn))
  val state: StateFlow<AccountState> = _state

  private val active: AccountGateway
    get() = if (_state.value.preview) previewGateway else gateway

  init {
    if (startSignedIn) {
      onRealKeys(emptyList())
      scope.launch { refresh() }
    }
  }

  /** Returns a message to show, or null if signed in or the person cancelled. */
  suspend fun signIn(context: Context): String? {
    val token =
      when (val result = google.idToken(context)) {
        is GoogleAuthResult.Token -> result.idToken
        GoogleAuthResult.Cancelled -> return null
        is GoogleAuthResult.Failed -> return result.message
      }
    return when (val result = gateway.signIn(token)) {
      is ApiResult.Failed -> result.message
      is ApiResult.Ok -> {
        onRealKeys(emptyList())
        _state.value = AccountState(signedIn = true)
        scope.launch { refresh() }
        null
      }
    }
  }

  fun startPreview() {
    _state.value = AccountState(signedIn = true, preview = true)
    scope.launch { refresh() }
  }

  suspend fun refresh() {
    _state.update { it.copy(loading = true, loadError = null) }
    val user = active.me()
    val keys = active.listKeys()
    if (endedSession(user) || endedSession(keys)) return
    val error = (user as? ApiResult.Failed)?.message ?: (keys as? ApiResult.Failed)?.message
    _state.update {
      it.copy(loading = false, loadError = error, user = (user as? ApiResult.Ok)?.value ?: it.user)
    }
    if (keys is ApiResult.Ok) publishKeys(keys.value)
  }

  suspend fun saveKey(provider: Provider, key: String): SaveKeyResult =
    keyResult(active.saveKey(provider, key), provider)

  suspend fun recheckKey(provider: Provider): SaveKeyResult = keyResult(active.testKey(provider), provider)

  /** Returns a message to show, or null if deleted. */
  suspend fun deleteKey(provider: Provider): String? =
    when (val result = active.deleteKey(provider)) {
      is ApiResult.Ok -> {
        publishKeys(_state.value.keys.filterNot { it.provider == provider })
        null
      }
      is ApiResult.Failed -> if (endedSession(result)) null else result.message
    }

  suspend fun signOut() {
    active.logOut()
    endSession(notice = null)
  }

  /** Returns a message to show, or null if deleted or the person cancelled. */
  suspend fun deleteAccount(context: Context): String? {
    // The server asks for a fresh Google sign-in, so a stolen session can't delete an account.
    val token =
      if (_state.value.preview) {
        ""
      } else {
        when (val result = google.idToken(context)) {
          is GoogleAuthResult.Token -> result.idToken
          GoogleAuthResult.Cancelled -> return null
          is GoogleAuthResult.Failed -> return result.message
        }
      }
    return when (val result = active.deleteAccount(token)) {
      is ApiResult.Ok -> {
        endSession("Your account and everything in it have been deleted.")
        null
      }
      is ApiResult.Failed -> if (endedSession(result)) null else result.message
    }
  }

  /** Another part of the app found the session over, such as a chat request refused with 401. */
  fun sessionEnded() {
    if (_state.value.signedIn) endSession("You've been signed out. Sign in again to continue.")
  }

  private fun keyResult(result: ApiResult<ProviderKey>, provider: Provider): SaveKeyResult =
    when (result) {
      is ApiResult.Ok -> {
        publishKeys(_state.value.keys.filterNot { it.provider == provider } + result.value)
        SaveKeyResult.Saved(result.value.status)
      }
      is ApiResult.Failed ->
        when {
          endedSession(result) -> SaveKeyResult.Failed(result.message)
          result.reason == FailReason.REJECTED -> SaveKeyResult.Rejected(result.message)
          else -> SaveKeyResult.Failed(result.message)
        }
    }

  private fun publishKeys(keys: List<ProviderKey>) {
    _state.update { it.copy(keys = keys) }
    if (!_state.value.preview) onRealKeys(keys)
  }

  private fun endedSession(result: ApiResult<*>): Boolean {
    if (result !is ApiResult.Failed || result.reason != FailReason.SESSION_ENDED) return false
    endSession(result.message)
    return true
  }

  private fun endSession(notice: String?) {
    _state.value = AccountState(signInNotice = notice)
  }
}
