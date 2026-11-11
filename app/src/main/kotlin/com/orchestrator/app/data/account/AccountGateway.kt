package com.orchestrator.app.data.account

import com.orchestrator.app.data.mock.KeyStatus
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.ProviderKey
import com.orchestrator.app.data.mock.SaveKeyResult
import java.io.IOException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import retrofit2.HttpException

data class AccountUser(val name: String?, val email: String)

enum class FailReason { OFFLINE, SESSION_ENDED, REJECTED, UNAVAILABLE }

sealed interface ApiResult<out T> {
  data class Ok<T>(val value: T) : ApiResult<T>

  data class Failed(val reason: FailReason, val message: String) : ApiResult<Nothing>
}

/** Everything the app asks of the account backend. */
interface AccountGateway {
  suspend fun signIn(idToken: String): ApiResult<Unit>

  suspend fun logOut()

  suspend fun me(): ApiResult<AccountUser>

  suspend fun deleteAccount(idToken: String): ApiResult<Unit>

  suspend fun listKeys(): ApiResult<List<ProviderKey>>

  suspend fun saveKey(provider: Provider, key: String): ApiResult<ProviderKey>

  suspend fun testKey(provider: Provider): ApiResult<ProviderKey>

  suspend fun deleteKey(provider: Provider): ApiResult<Unit>
}

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_SERVER_ERRORS = 500
private const val OFFLINE_MESSAGE = "Couldn't reach the server. Check your connection and try again."
private const val SERVER_MESSAGE = "Something went wrong on the server. Try again shortly."
private const val SESSION_MESSAGE = "You've been signed out. Sign in again to continue."
private const val BAD_REQUEST_MESSAGE = "That wasn't accepted. Check what you entered and try again."

internal class ApiAccountGateway(private val api: OrchestratorApi, private val tokens: TokenStore) : AccountGateway {
  override suspend fun signIn(idToken: String): ApiResult<Unit> =
    when (val result = call { api.signIn(GoogleTokenBody(idToken)) }) {
      is ApiResult.Ok ->
        try {
          tokens.save(SessionTokens(result.value.accessToken, result.value.refreshToken))
          ApiResult.Ok(Unit)
        } catch (_: IOException) {
          ApiResult.Failed(FailReason.UNAVAILABLE, "Couldn't save your sign-in on this phone. Try again.")
        }
      is ApiResult.Failed ->
        // No session exists yet, so this 401 means Google's token was refused.
        if (result.reason == FailReason.SESSION_ENDED) {
          ApiResult.Failed(FailReason.REJECTED, "Google sign-in wasn't accepted. Try again.")
        } else {
          result
        }
    }

  /** Always ends the session on this phone, even if the server can't be told. */
  override suspend fun logOut() {
    call { api.logOut() }
    tokens.clear()
  }

  override suspend fun me(): ApiResult<AccountUser> = call {
    val user = api.me()
    AccountUser(user.name, user.email)
  }

  override suspend fun deleteAccount(idToken: String): ApiResult<Unit> {
    val result = call { api.deleteAccount(GoogleTokenBody(idToken)) }
    if (result is ApiResult.Ok) tokens.clear()
    return result
  }

  override suspend fun listKeys(): ApiResult<List<ProviderKey>> = call {
    api.listKeys().mapNotNull { it.toProviderKey() }
  }

  override suspend fun saveKey(provider: Provider, key: String): ApiResult<ProviderKey> = keyCall {
    api.saveKey(provider.apiName, SaveKeyBody(key))
  }

  override suspend fun testKey(provider: Provider): ApiResult<ProviderKey> = keyCall {
    api.testKey(provider.apiName)
  }

  override suspend fun deleteKey(provider: Provider): ApiResult<Unit> = call { api.deleteKey(provider.apiName) }

  private suspend fun keyCall(block: suspend () -> ProviderKeyResponse): ApiResult<ProviderKey> = call {
    block().toProviderKey() ?: throw SerializationException("Unknown provider")
  }

  private suspend fun <T> call(block: suspend () -> T): ApiResult<T> =
    try {
      ApiResult.Ok(block())
    } catch (error: HttpException) {
      failureFrom(error)
    } catch (_: IOException) {
      ApiResult.Failed(FailReason.OFFLINE, OFFLINE_MESSAGE)
    } catch (_: SerializationException) {
      ApiResult.Failed(FailReason.UNAVAILABLE, SERVER_MESSAGE)
    }

  private fun failureFrom(error: HttpException): ApiResult.Failed {
    if (error.code() == HTTP_UNAUTHORIZED) {
      tokens.clear()
      return ApiResult.Failed(FailReason.SESSION_ENDED, SESSION_MESSAGE)
    }
    val detail = readDetail(error)
    return if (error.code() >= HTTP_SERVER_ERRORS) {
      ApiResult.Failed(FailReason.UNAVAILABLE, detail ?: SERVER_MESSAGE)
    } else {
      ApiResult.Failed(FailReason.REJECTED, detail ?: BAD_REQUEST_MESSAGE)
    }
  }

  /** The server's own sentence. Field validation errors are a list, and aren't meant for people. */
  private fun readDetail(error: HttpException): String? =
    try {
      val body = error.response()?.errorBody()?.string() ?: return null
      (ApiJson.parseToJsonElement(body).jsonObject["detail"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: IOException) {
      null
    } catch (_: IllegalArgumentException) { // Includes JSON that isn't an object.
      null
    }
}

private fun ProviderKeyResponse.toProviderKey(): ProviderKey? {
  val known = providerFromApi(provider) ?: return null
  val keyStatus =
    when (status) {
      "valid" -> KeyStatus.VALID
      "invalid" -> KeyStatus.INVALID
      else -> KeyStatus.UNCHECKED
    }
  return ProviderKey(known, lastFour, keyStatus, checkedText(known, lastCheckedAt))
}

private const val ISO_SECONDS_LENGTH = 19

/** Formats by hand because `java.time` needs Android 8, and this app supports Android 7. */
internal fun checkedText(
  provider: Provider,
  lastCheckedAt: String?,
  locale: Locale = Locale.getDefault(),
  zone: TimeZone = TimeZone.getDefault(),
): String {
  if (lastCheckedAt == null) return "${provider.label} didn't give a clear answer"
  val parser =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
      timeZone = TimeZone.getTimeZone("UTC") // The server always sends UTC.
    }
  val date =
    try {
      parser.parse(lastCheckedAt.take(ISO_SECONDS_LENGTH))
    } catch (_: ParseException) {
      null
    } ?: return "Checked"
  val formatter = SimpleDateFormat("d MMM yyyy, HH:mm", locale).apply { timeZone = zone }
  return "Checked ${formatter.format(date)}"
}

/** Debug builds only: the account screens on sample data, without a server. */
internal class PreviewGateway(private val store: MockStore) : AccountGateway {
  private fun key(provider: Provider) = store.state.value.keys.first { it.provider == provider }

  override suspend fun signIn(idToken: String): ApiResult<Unit> = ApiResult.Ok(Unit)

  override suspend fun logOut() = Unit

  override suspend fun me(): ApiResult<AccountUser> = ApiResult.Ok(AccountUser("Sample Person", "sample@example.com"))

  override suspend fun deleteAccount(idToken: String): ApiResult<Unit> = ApiResult.Ok(Unit)

  override suspend fun listKeys(): ApiResult<List<ProviderKey>> = ApiResult.Ok(store.state.value.keys)

  override suspend fun saveKey(provider: Provider, key: String): ApiResult<ProviderKey> =
    fromStore(store.saveKey(provider, key), provider)

  override suspend fun testKey(provider: Provider): ApiResult<ProviderKey> =
    fromStore(store.recheckKey(provider), provider)

  override suspend fun deleteKey(provider: Provider): ApiResult<Unit> {
    store.deleteKey(provider)
    return ApiResult.Ok(Unit)
  }

  private fun fromStore(result: SaveKeyResult, provider: Provider): ApiResult<ProviderKey> =
    when (result) {
      is SaveKeyResult.Saved -> ApiResult.Ok(key(provider))
      is SaveKeyResult.Rejected -> ApiResult.Failed(FailReason.REJECTED, result.message)
      is SaveKeyResult.Failed -> ApiResult.Failed(FailReason.OFFLINE, result.message)
    }
}
