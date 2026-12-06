package com.orchestrator.app.data.automation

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class Tokens : TokenStore {
  private var tokens: SessionTokens? = SessionTokens("access", "refresh")

  override fun load() = tokens

  override fun save(tokens: SessionTokens) {
    this.tokens = tokens
  }

  override fun clear() {
    tokens = null
  }
}

private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

private fun automation(trigger: String, extra: String = "") =
  """{"id":"au1","name":"Orders","agent_id":"a1","agent_name":"Helper","task":"Reply","enabled":true,""" +
    """"trigger":"$trigger","schedule_days":[0,2],"schedule_time":"07:30","timezone":"Africa/Nairobi",""" +
    """"has_webhook":${trigger == "webhook"},"next_run_at":null,"last_triggered_at":null,"last_skip":"still_running",""" +
    """"created_at":"2026-12-06T10:00:00Z","updated_at":"2026-12-06T10:00:00Z"$extra}"""

class ApiAutomationGatewayTest {
  private lateinit var server: MockWebServer
  private lateinit var gateway: ApiAutomationGateway

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    val tokens = Tokens()
    gateway = ApiAutomationGateway(createClients(server.url("/").toString(), tokens).automations, tokens, "https://api.example.com/")
  }

  @After fun tearDown() = server.shutdown()

  @Test
  fun readsAScheduleAndSendsTheWholeAutomation() = runBlocking {
    server.enqueue(json(automation("schedule")))
    val draft = AutomationDraft("Orders", "a1", " Reply ", AutomationTrigger.SCHEDULE, setOf(2, 0), "07:30", "Africa/Nairobi")
    val saved = (gateway.save(null, draft) as ChatResult.Ok).value
    assertEquals(setOf(0, 2), saved.automation.days)
    assertEquals("still_running", saved.automation.lastSkip)
    assertNull(saved.webhookUrl)
    val request = server.takeRequest()
    assertEquals("POST", request.method)
    val body = request.body.readUtf8()
    assertTrue(body.contains("\"schedule_days\":[0,2]"))
    assertTrue(body.contains("\"task\":\"Reply\""))
    assertTrue(body.contains("\"timezone\":\"Africa/Nairobi\""))
  }

  @Test
  fun aNewWebhookPathBecomesAFullAddress() = runBlocking {
    server.enqueue(json(automation("webhook", ""","webhook_path":"/v1/hooks/secret"""")))
    val saved = (gateway.newWebhook("au1") as ChatResult.Ok).value
    assertEquals("https://api.example.com/v1/hooks/secret", saved.webhookUrl)
    assertEquals("/v1/automations/au1/webhook", server.takeRequest().path)
  }

  @Test
  fun aDraftFillsTheFormAndAQuestionComesBack() = runBlocking {
    server.enqueue(
      json(
        """{"draft":{"name":"News","task":"Summarise","agent_id":"a1","trigger":"schedule",""" +
          """"schedule_days":[0,4],"schedule_time":"07:05","explanation":"Mon and Fri."},"question":null}"""
      )
    )
    val proposed = (gateway.draft(" Every Monday ", Provider.CLAUDE, "claude-x") as ChatResult.Ok).value as DraftOutcome.Proposed
    assertEquals(setOf(0, 4), proposed.draft.days)
    assertEquals("a1", proposed.draft.agentId)
    assertEquals("Mon and Fri.", proposed.explanation)
    val request = server.takeRequest()
    assertEquals("/v1/automations/draft", request.path)
    assertEquals("""{"description":"Every Monday","provider":"anthropic","model":"claude-x"}""", request.body.readUtf8())

    server.enqueue(json("""{"draft":null,"question":"How often?"}"""))
    val asked = (gateway.draft("stuff", Provider.CLAUDE, "claude-x") as ChatResult.Ok).value
    assertEquals(DraftOutcome.Question("How often?"), asked)
  }

  @Test
  fun aSkippedRunNowKeepsTheServersCode() = runBlocking {
    server.enqueue(MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
      .setBody("""{"detail":{"code":"still_running","message":"x"}}"""))
    val result = gateway.runNow("au1") as ChatResult.Failed
    assertEquals("still_running", result.failure.code)
    assertTrue(automationError(result.failure.code).message.contains("still working"))
  }
}
