package com.orchestrator.app.data.account

import com.orchestrator.app.data.mock.KeyStatus
import com.orchestrator.app.data.mock.Provider
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class MemoryTokens(var tokens: SessionTokens? = null) : TokenStore {
  override fun load() = tokens

  override fun save(tokens: SessionTokens) {
    this.tokens = tokens
  }

  override fun clear() {
    tokens = null
  }
}

private fun json(body: String, code: Int = 200) =
  MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

private const val TOKENS = """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":900}"""

// Response shapes copied from backend/src/orchestrator_api.
private const val KEY =
  """{"provider":"anthropic","last_four":"WXYZ","status":"valid","last_checked_at":"2026-11-08T19:50:03.123456Z"}"""

class ApiAccountGatewayTest {
  private lateinit var server: MockWebServer
  private lateinit var tokens: MemoryTokens
  private lateinit var gateway: ApiAccountGateway

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    tokens = MemoryTokens(SessionTokens("old-access", "old-refresh"))
    gateway = ApiAccountGateway(createApi(server.url("/").toString(), tokens), tokens)
  }

  @After fun tearDown() = server.shutdown()

  @Test
  fun signInSendsTheGoogleTokenAndKeepsTheSession() = runBlocking {
    tokens.tokens = null
    server.enqueue(json(TOKENS))

    assertEquals(ApiResult.Ok(Unit), gateway.signIn("google-token"))

    val request = server.takeRequest()
    assertEquals("/v1/auth/google", request.path)
    assertEquals("""{"id_token":"google-token"}""", request.body.readUtf8())
    assertNull(request.getHeader("Authorization"))
    assertEquals("new-refresh", tokens.tokens?.refresh)
  }

  @Test
  fun aRefusedGoogleTokenIsAnErrorRatherThanASessionEnding() = runBlocking {
    tokens.tokens = null
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))

    val result = gateway.signIn("bad") as ApiResult.Failed

    assertEquals(FailReason.REJECTED, result.reason)
    assertEquals(1, server.requestCount)
  }

  @Test
  fun requestsCarryTheAccessToken() = runBlocking {
    server.enqueue(json("""{"id":"1","email":"a@example.com","name":null}"""))

    assertEquals(ApiResult.Ok(AccountUser(null, "a@example.com")), gateway.me())

    assertEquals("Bearer old-access", server.takeRequest().getHeader("Authorization"))
  }

  @Test
  fun anExpiredTokenIsRefreshedAndTheRequestRepeated() = runBlocking {
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))
    server.enqueue(json(TOKENS))
    server.enqueue(json("[$KEY]"))

    val keys = (gateway.listKeys() as ApiResult.Ok).value

    assertEquals("WXYZ", keys.single().lastFour)
    server.takeRequest()
    val refresh = server.takeRequest()
    assertEquals("/v1/auth/refresh", refresh.path)
    assertEquals("""{"refresh_token":"old-refresh"}""", refresh.body.readUtf8())
    assertNull(refresh.getHeader("Authorization"))
    assertEquals("Bearer new-access", server.takeRequest().getHeader("Authorization"))
    assertEquals("new-refresh", tokens.tokens?.refresh)
  }

  /** A second use of a refresh token would make the server end the session as if it were stolen. */
  @Test
  fun simultaneousExpiredRequestsRefreshOnlyOnce() = runBlocking {
    val refreshes = AtomicInteger()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          when {
            request.path == "/v1/auth/refresh" -> {
              refreshes.incrementAndGet()
              json(TOKENS)
            }
            request.getHeader("Authorization") == "Bearer new-access" -> json("[]")
            else -> json("""{"detail":"Not signed in"}""", 401)
          }
      }

    val results = List(8) { async(Dispatchers.IO) { gateway.listKeys() } }.awaitAll()

    assertTrue(results.all { it is ApiResult.Ok })
    assertEquals(1, refreshes.get())
  }

  @Test
  fun aRefusedRefreshEndsTheSession() = runBlocking {
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))

    val result = gateway.listKeys() as ApiResult.Failed

    assertEquals(FailReason.SESSION_ENDED, result.reason)
    assertNull(tokens.tokens)
  }

  @Test
  fun aServerProblemDuringRefreshKeepsTheSession() = runBlocking {
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))
    server.enqueue(json("""{"detail":"down"}""", 503))

    val result = gateway.listKeys() as ApiResult.Failed

    assertEquals(FailReason.OFFLINE, result.reason)
    assertEquals("old-refresh", tokens.tokens?.refresh)
  }

  @Test
  fun aLostConnectionKeepsTheSession() = runBlocking {
    server.shutdown()

    val result = gateway.listKeys() as ApiResult.Failed

    assertEquals(FailReason.OFFLINE, result.reason)
    assertNotNull(tokens.tokens)
  }

  @Test
  fun savingAKeyUsesTheBackendProviderNameAndReturnsOnlyTheMaskedKey() = runBlocking {
    server.enqueue(json(KEY))

    val saved = (gateway.saveKey(Provider.CLAUDE, "sk-secret-WXYZ") as ApiResult.Ok).value

    val request = server.takeRequest()
    assertEquals("PUT", request.method)
    assertEquals("/v1/provider-keys/anthropic", request.path)
    assertEquals("""{"api_key":"sk-secret-WXYZ"}""", request.body.readUtf8())
    assertEquals(KeyStatus.VALID, saved.status)
    assertEquals("WXYZ", saved.lastFour)
    assertFalse(saved.toString().contains("sk-secret"))
  }

  @Test
  fun everyProviderMapsToTheBackendName() {
    assertEquals("anthropic", Provider.CLAUDE.apiName)
    assertEquals("openai", Provider.CHATGPT.apiName)
    assertEquals("google", Provider.GEMINI.apiName)
    Provider.entries.forEach { assertEquals(it, providerFromApi(it.apiName)) }
  }

  @Test
  fun aKeyTheProviderRejectsShowsTheServerMessage() = runBlocking {
    val message = "The provider rejected this key. Check it and try again."
    server.enqueue(json("""{"detail":"$message"}""", 422))

    assertEquals(
      ApiResult.Failed(FailReason.REJECTED, message),
      gateway.saveKey(Provider.CHATGPT, "sk-secret-1234"),
    )
  }

  @Test
  fun aBadlyFormedKeyShowsAPlainMessageRatherThanFieldErrors() = runBlocking {
    server.enqueue(json("""{"detail":[{"type":"value_error","loc":["body","api_key"],"msg":"bad"}]}""", 422))

    val result = gateway.saveKey(Provider.GEMINI, "short") as ApiResult.Failed

    assertEquals(FailReason.REJECTED, result.reason)
    assertFalse(result.message.contains("api_key"))
  }

  @Test
  fun anUnconfirmedKeyCheckIsNotARejection() = runBlocking {
    server.enqueue(json("""{"detail":"The provider couldn't confirm this key right now. Try again later."}""", 503))

    val result = gateway.testKey(Provider.CLAUDE) as ApiResult.Failed

    assertEquals(FailReason.UNAVAILABLE, result.reason)
    assertEquals("/v1/provider-keys/anthropic/test", server.takeRequest().path)
  }

  @Test
  fun anUnreadableReplyIsAnErrorRatherThanACrash() = runBlocking {
    server.enqueue(json("<html>"))

    assertEquals(FailReason.UNAVAILABLE, (gateway.listKeys() as ApiResult.Failed).reason)
  }

  @Test
  fun deletingAKeyAcceptsAnEmptyReply() = runBlocking {
    server.enqueue(MockResponse().setResponseCode(204))

    assertEquals(ApiResult.Ok(Unit), gateway.deleteKey(Provider.GEMINI))

    val request = server.takeRequest()
    assertEquals("DELETE", request.method)
    assertEquals("/v1/provider-keys/google", request.path)
  }

  @Test
  fun deletingTheAccountEndsTheSessionOnThisPhone() = runBlocking {
    server.enqueue(MockResponse().setResponseCode(204))

    assertEquals(ApiResult.Ok(Unit), gateway.deleteAccount("fresh-google-token"))

    val request = server.takeRequest()
    assertEquals("/v1/me/delete", request.path)
    assertEquals("""{"id_token":"fresh-google-token"}""", request.body.readUtf8())
    assertNull(tokens.tokens)
  }

  @Test
  fun aRefusedDeletionConfirmationKeepsTheSession() = runBlocking {
    val message = "Sign in with Google again to confirm deleting this account"
    server.enqueue(json("""{"detail":"$message"}""", 403))

    assertEquals(ApiResult.Failed(FailReason.REJECTED, message), gateway.deleteAccount("stale"))
    assertNotNull(tokens.tokens)
  }

  @Test
  fun signingOutClearsThePhoneEvenIfTheServerCantBeReached() = runBlocking {
    server.shutdown()

    gateway.logOut()

    assertNull(tokens.tokens)
  }

  @Test
  fun checkedTimeIsShownInThePersonsZone() {
    val text = checkedText(Provider.CLAUDE, "2026-11-08T19:50:03.123456Z", Locale.UK, TimeZone.getTimeZone("GMT+3"))

    assertEquals("Checked 8 Nov 2026, 22:50", text)
  }

  @Test
  fun aKeyNeverCheckedSaysWhy() {
    assertEquals("Gemini didn't give a clear answer", checkedText(Provider.GEMINI, null))
  }
}
