package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.account.SessionTokens
import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.createClients
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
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

private fun sse(vararg events: Pair<String, String>) =
  MockResponse()
    .setHeader("Content-Type", "text/event-stream")
    .setBody(events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" })

// Shapes copied from backend/src/orchestrator_api/chats.py.
private const val CHAT =
  """{"id":"c1","title":"New chat","provider":"anthropic","model":"claude-x","created_at":"2026-11-20T10:00:00Z","updated_at":"2026-11-20T10:00:00Z"}"""

private fun message(id: String, role: String, content: String, status: String = "complete", parent: String? = null) =
  """{"id":"$id","parent_id":${parent?.let { "\"$it\"" } ?: "null"},"role":"$role","content":"$content",""" +
    """"provider":${if (role == "assistant") "\"anthropic\"" else "null"},"model":null,"status":"$status",""" +
    """"error_code":null,"input_tokens":null,"output_tokens":null,"created_at":"2026-11-20T10:00:00Z",""" +
    """"version":1,"version_count":1,"sibling_ids":["$id"]}"""

class ApiChatGatewayTest {
  private lateinit var server: MockWebServer
  private lateinit var tokens: MemoryTokens
  private lateinit var gateway: ApiChatGateway

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    tokens = MemoryTokens(SessionTokens("access", "refresh"))
    val clients = createClients(server.url("/").toString(), tokens)
    gateway = ApiChatGateway(clients.chat, clients.streamer, tokens)
  }

  @After fun tearDown() = server.shutdown()

  @Test
  fun listsChatsWithTheCursor() = runBlocking {
    server.enqueue(json("""{"chats":[$CHAT],"next_cursor":"abc"}"""))
    val page = (gateway.listChats() as ChatResult.Ok).value
    assertEquals(listOf("c1"), page.chats.map { it.id })
    assertEquals(Provider.CLAUDE, page.chats[0].provider)
    assertEquals("abc", page.nextCursor)
    assertEquals("Bearer access", server.takeRequest().getHeader("Authorization"))
  }

  @Test
  fun createsAChatWithTheBackendsProviderName() = runBlocking {
    server.enqueue(json(CHAT, 201))
    gateway.createChat(Provider.CLAUDE, "claude-x")
    val body = server.takeRequest().body.readUtf8()
    assertTrue(body, body.contains("\"provider\":\"anthropic\""))
  }

  @Test
  fun readsTheServersErrorCode() = runBlocking {
    server.enqueue(json("""{"detail":{"code":"chat_not_found","message":"Chat not found"}}""", 404))
    val failure = (gateway.messages("c1") as ChatResult.Failed).failure
    assertEquals("chat_not_found", failure.code)
    assertEquals(FailReason.REJECTED, failure.reason)
    assertEquals("This chat was deleted.", failure.error.message)
  }

  @Test
  fun anEndedSessionForgetsTheTokens() = runBlocking {
    server.enqueue(json("""{"detail":"Not signed in"}""", 401))
    server.enqueue(json("""{"detail":"Refresh token is not valid"}""", 401))
    val failure = (gateway.listChats() as ChatResult.Failed).failure
    assertEquals(FailReason.SESSION_ENDED, failure.reason)
    assertNull(tokens.tokens)
  }

  @Test
  fun streamsAReplyAndSendsTheMessageId() = runBlocking {
    server.enqueue(
      sse(
        "start" to
          """{"reply_id":"r1","reply":${message("r1", "assistant", "", "streaming", "u1")},"user_message":${message("u1", "user", "Hi")}}""",
        "text" to """{"reply_id":"r1","text":"Hel"}""",
        "text" to """{"reply_id":"r1","text":"lo"}""",
        "done" to """{"reply_id":"r1","reply":${message("r1", "assistant", "Hello", parent = "u1")}}""",
      )
    )
    val events = gateway.send("c1", "Hi", "m-1").toList()
    assertEquals(4, events.size)
    val started = events[0] as ReplyEvent.Started
    assertEquals("u1", started.userMessage?.id)
    assertEquals(ReplyStatus.STREAMING, started.reply.status)
    assertEquals(listOf("Hel", "lo"), events.filterIsInstance<ReplyEvent.Text>().map { it.text })
    assertEquals("Hello", (events[3] as ReplyEvent.Finished).reply.text)

    val request = server.takeRequest()
    assertEquals("/v1/chats/c1/messages", request.path)
    assertEquals("""{"text":"Hi","message_id":"m-1"}""", request.body.readUtf8())
    assertEquals("text/event-stream", request.getHeader("Accept"))
  }

  @Test
  fun aFailedReplyArrivesAsFinishedWithItsCode() = runBlocking {
    val failed = message("r1", "assistant", "", "failed", "u1").replace("\"error_code\":null", "\"error_code\":\"key_rejected\"")
    server.enqueue(sse("error" to """{"reply_id":"r1","reply":$failed}"""))
    val event = gateway.regenerate("c1", "r0").toList().single() as ReplyEvent.Finished
    assertEquals(ReplyStatus.FAILED, event.reply.status)
    assertEquals("key_rejected", event.reply.errorCode)
    assertEquals("/v1/chats/c1/messages/r0/regenerate", server.takeRequest().path)
  }

  @Test
  fun aRefusalBeforeStreamingKeepsItsCode() = runBlocking {
    server.enqueue(json("""{"detail":{"code":"key_missing","message":"Add an API key"}}""", 409))
    assertEquals(listOf(ReplyEvent.Refused(null, "key_missing")), gateway.send("c1", "Hi", "m-1").toList())
  }

  @Test
  fun tooManySendsIsWordedAsTooFast() = runBlocking {
    server.enqueue(json("""{"detail":"Too many attempts. Try again shortly."}""", 429))
    assertEquals(listOf(ReplyEvent.Refused(null, "too_fast")), gateway.send("c1", "Hi", "m-1").toList())
  }

  @Test
  fun aStreamThatEndsEarlyIsAConnectionLoss() = runBlocking {
    server.enqueue(
      sse(
        "start" to """{"reply_id":"r1","seq":1,"reply":${message("r1", "assistant", "", "streaming")},"user_message":null}""",
        "text" to """{"reply_id":"r1","seq":2,"text":"Hel"}""",
      )
    )
    val events = gateway.regenerate("c1", "r0").toList()
    assertEquals(ReplyEvent.ConnectionLost("r1", 2), events.last())
  }

  @Test
  fun followsAReplyFromAnEventNumber() = runBlocking {
    server.enqueue(sse("done" to """{"reply_id":"r1","seq":4,"reply":${message("r1", "assistant", "Hello")}}"""))
    val events = gateway.follow("c1", "r1", 3).toList()
    assertEquals("Hello", (events.single() as ReplyEvent.Finished).reply.text)
    val request = server.takeRequest()
    assertEquals("GET", request.method)
    assertEquals("/v1/chats/c1/replies/r1/events?after=3", request.path)
  }

  @Test
  fun stopsAReplyOnTheServer() = runBlocking {
    server.enqueue(json(message("r1", "assistant", "Half", "stopped")))
    val stopped = (gateway.stop("c1", "r1") as ChatResult.Ok).value
    assertEquals(ReplyStatus.STOPPED, stopped.status)
    val request = server.takeRequest()
    assertEquals("POST", request.method)
    assertEquals("/v1/chats/c1/replies/r1/stop", request.path)
  }

  @Test
  fun noServerIsAConnectionLossWithNoReply() = runBlocking {
    server.shutdown()
    assertEquals(listOf(ReplyEvent.ConnectionLost(null)), gateway.send("c1", "Hi", "m-1").toList())
  }

  @Test
  fun modelListsSayWhichProvidersHaveKeys() = runBlocking {
    server.enqueue(
      json(
        """{"providers":[
          {"provider":"anthropic","status":"ok","default_model":"claude-x","models":[{"id":"claude-x","name":"Claude X"}]},
          {"provider":"openai","status":"key_missing","models":[]},
          {"provider":"google","status":"error","error_code":"key_rejected","models":[]}]}"""
      )
    )
    val providers = (gateway.models() as ChatResult.Ok).value
    assertEquals(listOf(true, false, true), providers.map { it.hasKey })
    assertEquals("claude-x", providers[0].defaultModel)
    assertNull(providers[0].problem)
    assertTrue(providers[2].problem!!.contains("didn't accept your API key"))
  }
}
