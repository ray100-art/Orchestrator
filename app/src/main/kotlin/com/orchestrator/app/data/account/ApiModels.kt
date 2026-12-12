package com.orchestrator.app.data.account

import com.orchestrator.app.data.mock.Provider
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

internal val ApiJson = Json { ignoreUnknownKeys = true }

// Classes holding a secret are deliberately not data classes, so printing one can't reveal it.

@Serializable internal class GoogleTokenBody(@SerialName("id_token") val idToken: String)

@Serializable internal class RefreshBody(@SerialName("refresh_token") val refreshToken: String)

@Serializable internal class SaveKeyBody(@SerialName("api_key") val apiKey: String)

@Serializable
internal class TokenResponse(
  @SerialName("access_token") val accessToken: String,
  @SerialName("refresh_token") val refreshToken: String,
)

@Serializable internal class UserResponse(val email: String, val name: String? = null)

@Serializable
internal class ProviderKeyResponse(
  val provider: String,
  @SerialName("last_four") val lastFour: String,
  val status: String,
  @SerialName("last_checked_at") val lastCheckedAt: String? = null,
)

internal interface OrchestratorApi {
  @POST("v1/auth/google") suspend fun signIn(@Body body: GoogleTokenBody): TokenResponse

  @POST("v1/auth/logout") suspend fun logOut()

  @GET("v1/me") suspend fun me(): UserResponse

  @POST("v1/me/delete") suspend fun deleteAccount(@Body body: GoogleTokenBody)

  @GET("v1/provider-keys") suspend fun listKeys(): List<ProviderKeyResponse>

  @PUT("v1/provider-keys/{provider}")
  suspend fun saveKey(@Path("provider") provider: String, @Body body: SaveKeyBody): ProviderKeyResponse

  @POST("v1/provider-keys/{provider}/test")
  suspend fun testKey(@Path("provider") provider: String): ProviderKeyResponse

  @DELETE("v1/provider-keys/{provider}") suspend fun deleteKey(@Path("provider") provider: String)
}

/** The backend's name for each provider. */
internal val Provider.apiName: String
  get() =
    when (this) {
      Provider.CLAUDE -> "anthropic"
      Provider.CHATGPT -> "openai"
      Provider.GEMINI -> "google"
      Provider.GROQ -> "groq"
      Provider.OPENROUTER -> "openrouter"
      Provider.DEEPSEEK -> "deepseek"
      Provider.MISTRAL -> "mistral"
      Provider.XAI -> "xai"
    }

internal fun providerFromApi(name: String): Provider? = Provider.entries.firstOrNull { it.apiName == name }
