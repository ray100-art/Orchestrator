package com.orchestrator.app.data.agent

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.account.SessionTokens
import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.createClients
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

// Shapes copied from backend/src/orchestrator_api/agents_api.py.
private const val AGENT =
  """{"id":"a1","name":"Researcher","instructions":"Be brief.","provider":"anthropic","model":"claude-x",""" +
    """"monthly_token_budget":1000000,"tokens_used_this_month":42,"search_chats":true,"tool_server_ids":["s1"],""" +
    """"member_ids":["a2"],""" +
    """"created_at":"2026-12-06T10:00:00Z","updated_at":"2026-12-06T10:00:00Z"}"""

private const val WAITING_RUN =
  """{"id":"r1","agent_id":"a1","agent_name":"Researcher","task":"Email it","status":"waiting","error_code":null,""" +
    """"answer":null,"pending_approval":[{"id":"c1","title":"Helpers: send_email","arguments":"{\n \"to\": \"x\"\n}"}],""" +
    """"model_calls":1,"input_tokens":10,"output_tokens":2,"created_at":"2026-12-06T10:00:00Z",""" +
    """"updated_at":"2026-12-06T10:00:00Z","finished_at":null,"parent_run_id":null,"steps":[{"id":5,"kind":"tool",""" +
    """"status":"waiting","title":"Helpers: send_email","detail":"{}","result":null,"child_run_id":"r2",""" +
    """"created_at":"2026-12-06T10:00:00Z"}]}"""

class ApiAgentGatewayTest {
  private lateinit var server: MockWebServer
  private lateinit var tokens: MemoryTokens
  private lateinit var gateway: ApiAgentGateway

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    tokens = MemoryTokens(SessionTokens("access", "refresh"))
    gateway = ApiAgentGateway(createClients(server.url("/").toString(), tokens).agents, tokens)
  }

  @After fun tearDown() = server.shutdown()

  @Test
  fun readsAgents() = runBlocking {
    server.enqueue(json("[$AGENT]"))
    val agents = (gateway.agents() as ChatResult.Ok).value
    val agent = agents.single()
    assertEquals(Provider.CLAUDE, agent.provider)
    assertEquals(42L, agent.tokensUsedThisMonth)
    assertEquals(listOf("s1"), agent.toolServerIds)
    assertTrue(agent.searchChats)
    assertEquals(listOf("a2"), agent.memberIds)
    assertEquals("/v1/agents", server.takeRequest().path)
  }

  @Test
  fun savingSendsTheWholeAgent() = runBlocking {
    server.enqueue(json(AGENT))
    gateway.saveAgent(
      "a1",
      AgentDraft(" Researcher ", "Be brief.", Provider.CLAUDE, "claude-x", 5000, true, listOf("s1"), listOf("a2")),
    )
    val request = server.takeRequest()
    assertEquals("PATCH", request.method)
    assertEquals("/v1/agents/a1", request.path)
    val body = request.body.readUtf8()
    assertTrue(body.contains("\"name\":\"Researcher\""))
    assertTrue(body.contains("\"provider\":\"anthropic\""))
    assertTrue(body.contains("\"monthly_token_budget\":5000"))
    assertTrue(body.contains("\"tool_server_ids\":[\"s1\"]"))
    assertTrue(body.contains("\"member_ids\":[\"a2\"]"))
  }

  @Test
  fun readsAWaitingRunWithItsStepsAndAnswersIt() = runBlocking {
    server.enqueue(json(WAITING_RUN))
    val run = (gateway.run("r1") as ChatResult.Ok).value
    assertEquals(RunStatus.WAITING, run.status)
    assertEquals(12L, run.tokens)
    assertEquals("Helpers: send_email", run.pending.single().title)
    assertEquals(RunStepStatus.WAITING, run.steps.single().status)
    assertEquals(RunStepKind.TOOL, run.steps.single().kind)
    assertEquals("r2", run.steps.single().childRunId)
    assertEquals(null, run.parentRunId)
    server.takeRequest()

    server.enqueue(json(WAITING_RUN.replace("\"status\":\"waiting\",\"error_code\"", "\"status\":\"running\",\"error_code\"")))
    gateway.answer("r1", approved = false)
    val request = server.takeRequest()
    assertEquals("/v1/runs/r1/approval", request.path)
    assertEquals("{\"approved\":false}", request.body.readUtf8())
  }

  @Test
  fun aToolServersTokenIsSentOnlyWhenGiven() = runBlocking {
    val response =
      """{"id":"s1","name":"Helpers","url":"https://t.example","has_token":true,"ask_first":true,""" +
        """"tools":[{"name":"add","description":"Adds."}],"tools_checked_at":null,"created_at":"2026-12-06T10:00:00Z"}"""
    server.enqueue(json(response))
    val added = (gateway.addToolServer(ToolServerDraft("Helpers", "https://t.example", "secret", true)) as ChatResult.Ok).value
    assertEquals(listOf(ToolInfo("add", "Adds.")), added.tools)
    assertTrue(server.takeRequest().body.readUtf8().contains("\"token\":\"secret\""))

    server.enqueue(json(response))
    gateway.addToolServer(ToolServerDraft("Helpers", "https://t.example", " ", false))
    assertFalse(server.takeRequest().body.readUtf8().contains("secret"))
  }

  @Test
  fun theServersCodeComesThrough() = runBlocking {
    server.enqueue(json("""{"detail":{"code":"server_unreachable","message":"x"}}""", code = 502))
    val result = gateway.addToolServer(ToolServerDraft("X", "https://down.example", null, true)) as ChatResult.Failed
    assertEquals("server_unreachable", result.failure.code)
    assertEquals(FailReason.UNAVAILABLE, result.failure.reason)
    assertTrue(agentError(result.failure.code).message.contains("couldn't be reached"))
  }

  @Test
  fun unknownStatusesAreShownAsFailed() {
    assertEquals(RunStatus.FAILED, RunStatus.fromApi("something-new"))
  }
}
