package com.orchestrator.app.data.account

import com.orchestrator.app.data.agent.AgentApi
import com.orchestrator.app.data.automation.AutomationApi
import com.orchestrator.app.data.chat.ChatApi
import com.orchestrator.app.data.chat.ReplyStreamer
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Authenticator
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

private const val AUTHORIZATION = "Authorization"
private const val HTTP_UNAUTHORIZED = 401
private val JSON_TYPE = "application/json".toMediaType()

private fun bearer(token: String) = "Bearer $token"

private class BearerInterceptor(private val tokens: TokenStore) : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val current = tokens.load() ?: return chain.proceed(request)
    return chain.proceed(request.newBuilder().header(AUTHORIZATION, bearer(current.access)).build())
  }
}

/**
 * Swaps an expired access token for a new one and repeats the request.
 *
 * Refresh tokens work once, and the server treats a second use as theft and ends the session, so
 * only one refresh may run at a time. A request that was waiting just uses the result.
 */
private class RefreshingAuthenticator(
  private val tokens: TokenStore,
  private val refreshClient: OkHttpClient,
  private val refreshUrl: HttpUrl,
) : Authenticator {
  private val lock = Any()

  override fun authenticate(route: Route?, response: Response): Request? {
    val sent = response.request.header(AUTHORIZATION) ?: return null
    // A brand-new token was refused too, so another refresh won't help.
    if (response.priorResponse != null) return null

    synchronized(lock) {
      val current = tokens.load() ?: return null
      val access = if (bearer(current.access) == sent) refresh(current.refresh) ?: return null else current.access
      return response.request.newBuilder().header(AUTHORIZATION, bearer(access)).build()
    }
  }

  /** The new access token, or null if the session is over. Other failures keep the session. */
  private fun refresh(refreshToken: String): String? {
    val body = ApiJson.encodeToString(RefreshBody.serializer(), RefreshBody(refreshToken))
    val request = Request.Builder().url(refreshUrl).post(body.toRequestBody(JSON_TYPE)).build()
    refreshClient.newCall(request).execute().use { reply ->
      if (reply.code == HTTP_UNAUTHORIZED) {
        tokens.clear()
        return null
      }
      if (!reply.isSuccessful) throw IOException("Couldn't refresh the session: ${reply.code}")
      val text = reply.body?.string() ?: throw IOException("Empty refresh response")
      val fresh =
        try {
          ApiJson.decodeFromString(TokenResponse.serializer(), text)
        } catch (error: IllegalArgumentException) {
          throw IOException("Unreadable refresh response", error)
        }
      tokens.save(SessionTokens(fresh.accessToken, fresh.refreshToken))
      return fresh.accessToken
    }
  }
}

/** The API clients, sharing one connection pool and one token refresh. */
internal class ApiClients(
  val account: OrchestratorApi,
  val chat: ChatApi,
  val streamer: ReplyStreamer,
  /** For uploading exports, which can be large and take the server a while to read. */
  val uploads: ChatApi,
  val agents: AgentApi,
  val automations: AutomationApi,
)

/** There is deliberately no logging interceptor: these requests carry API keys, tokens and chats. */
internal fun createClients(baseUrl: String, tokens: TokenStore): ApiClients {
  val root = baseUrl.toHttpUrl()
  val base =
    OkHttpClient.Builder()
      .connectTimeout(10, TimeUnit.SECONDS)
      // Saving a key waits for the provider to answer, and a free hosted server that has gone to
      // sleep takes about a minute to wake before it answers anything.
      .readTimeout(90, TimeUnit.SECONDS)
      .writeTimeout(30, TimeUnit.SECONDS)
      .build()
  val client =
    base
      .newBuilder()
      .addInterceptor(BearerInterceptor(tokens))
      .authenticator(RefreshingAuthenticator(tokens, base, root.resolve("v1/auth/refresh")!!))
      .build()
  // A model can think for a while before its first words. The server gives up on a silent
  // provider itself, so this only catches a connection that died without closing.
  val streaming = client.newBuilder().readTimeout(STREAM_IDLE_SECONDS, TimeUnit.SECONDS).build()
  val retrofit =
    Retrofit.Builder()
      .baseUrl(root)
      .client(client)
      .addConverterFactory(ApiJson.asConverterFactory(JSON_TYPE))
      .build()
  val uploading =
    client.newBuilder()
      .writeTimeout(UPLOAD_SECONDS, TimeUnit.SECONDS)
      .readTimeout(UPLOAD_SECONDS, TimeUnit.SECONDS)
      .build()
  return ApiClients(
    account = retrofit.create(OrchestratorApi::class.java),
    chat = retrofit.create(ChatApi::class.java),
    streamer = ReplyStreamer(streaming, root),
    uploads = retrofit.newBuilder().client(uploading).build().create(ChatApi::class.java),
    // Adding a tool server waits while the server contacts it and lists its tools.
    agents =
      retrofit
        .newBuilder()
        .client(client.newBuilder().readTimeout(TOOL_SERVER_SECONDS, TimeUnit.SECONDS).build())
        .build()
        .create(AgentApi::class.java),
    automations = retrofit.create(AutomationApi::class.java),
  )
}

private const val UPLOAD_SECONDS = 300L

private const val TOOL_SERVER_SECONDS = 90L

private const val STREAM_IDLE_SECONDS = 150L

internal fun createApi(baseUrl: String, tokens: TokenStore): OrchestratorApi = createClients(baseUrl, tokens).account
