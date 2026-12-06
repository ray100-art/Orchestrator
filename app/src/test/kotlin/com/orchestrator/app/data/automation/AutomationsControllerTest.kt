package com.orchestrator.app.data.automation

import com.orchestrator.app.data.agent.PreviewAgentGateway
import com.orchestrator.app.data.agent.RunStatus
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutomationsControllerTest {
  private val agents = PreviewAgentGateway { true }
  private val gateway = PreviewAutomationGateway(agents)

  private fun TestScope.controller() = AutomationsController({ gateway }, this, onSessionEnded = {})

  @Test
  fun refreshLoadsTheSamples() = runTest {
    val automations = controller()
    automations.refresh()
    advanceUntilIdle()
    val state = automations.state.value
    assertFalse(state.loading)
    assertEquals(listOf("Morning news brief", "New order replies"), state.automations.map { it.name })
    assertEquals("Weekdays at 07:00", state.automations.first().triggerText())
  }

  @Test
  fun aNewWebhookAutomationShowsItsAddressOnceUntilDismissed() = runTest {
    val automations = controller()
    var saved: AutomationInfo? = null
    val draft =
      AutomationDraft(name = "Orders", agentId = "agent-inbox", task = "Reply", trigger = AutomationTrigger.WEBHOOK)
    automations.save(null, draft) { saved = it }
    advanceUntilIdle()
    val address = automations.state.value.webhook!!
    assertEquals(saved!!.id, address.automationId)
    assertTrue(address.url.startsWith("https://example.com/v1/hooks/"))
    automations.dismissWebhook()
    assertNull(automations.state.value.webhook)

    automations.newWebhook(saved!!.id)
    advanceUntilIdle()
    assertTrue(automations.state.value.webhook!!.url != address.url)
  }

  @Test
  fun runNowStartsTheAgentAndAnotherWaitsForItToFinish() = runTest {
    val automations = controller()
    automations.open("automation-news")
    advanceUntilIdle()
    var started: String? = null
    automations.runNow("automation-news") { started = it }
    advanceUntilIdle()
    val run = automations.state.value.automation("automation-news")!!.runs.single()
    assertEquals(started, run.id)
    assertEquals(RunStatus.RUNNING, run.status)

    var again = false
    automations.runNow("automation-news") { again = true }
    advanceUntilIdle()
    assertFalse(again)
    assertTrue(automations.state.value.notice!!.message.contains("still working"))
  }

  @Test
  fun turningOffAndDeleting() = runTest {
    val automations = controller()
    automations.refresh()
    advanceUntilIdle()
    automations.setEnabled("automation-news", false)
    advanceUntilIdle()
    assertFalse(automations.state.value.automation("automation-news")!!.enabled)
    var deleted = false
    automations.delete("automation-news") { deleted = true }
    advanceUntilIdle()
    assertTrue(deleted)
    assertNull(automations.state.value.automation("automation-news"))
  }

  @Test
  fun aDescriptionBecomesADraftOrAQuestion() = runTest {
    val automations = controller()
    automations.draft("hi", Provider.CLAUDE, "sample")
    advanceUntilIdle()
    assertTrue(automations.state.value.proposal is DraftOutcome.Question)

    automations.draft("Every weekend, summarise the week's solar news", Provider.CLAUDE, "sample")
    advanceUntilIdle()
    val proposed = automations.state.value.proposal as DraftOutcome.Proposed
    assertEquals(setOf(5, 6), proposed.draft.days)
    assertEquals(AutomationTrigger.SCHEDULE, proposed.draft.trigger)
    assertFalse(automations.state.value.drafting)
    automations.takeDraft()
    assertNull(automations.state.value.proposal)
    // Nothing was saved.
    automations.refresh()
    advanceUntilIdle()
    assertEquals(2, automations.state.value.automations.size)
  }

  @Test
  fun schedulesReadNaturally() {
    assertEquals("Every day at 06:00", scheduleText((0..6).toSet(), "06:00"))
    assertEquals("Weekends at 09:30", scheduleText(setOf(5, 6), "09:30"))
    assertEquals("Mon, Wed at 07:00", scheduleText(setOf(2, 0), "07:00"))
    assertFalse(AutomationDraft(name = "x", agentId = "a", task = "t", days = emptySet()).canSave)
    assertTrue(AutomationDraft(name = "x", agentId = "a", task = "t", days = emptySet(), trigger = AutomationTrigger.WEBHOOK).canSave)
  }
}
