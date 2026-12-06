package com.orchestrator.app.data.agent

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.chat.ChatFailure
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun failed(reason: FailReason, code: String? = null) =
  ChatResult.Failed(ChatFailure(reason, code, agentError(code)))

/** The preview gateway, with a few answers that can be changed for a test. */
private class Gateway(val preview: PreviewAgentGateway = PreviewAgentGateway { true }) : AgentGateway by preview {
  var startFailure: ChatResult.Failed? = null
  var approvalsFailure: ChatResult.Failed? = null

  override suspend fun approvals() = approvalsFailure ?: preview.approvals()

  override suspend fun startRun(agentId: String, task: String) = startFailure ?: preview.startRun(agentId, task)
}

@OptIn(ExperimentalCoroutinesApi::class)
class AgentsControllerTest {
  private val gateway = Gateway()
  private var sessionEnded = false

  private fun TestScope.controller() =
    AgentsController({ gateway }, this, onSessionEnded = { sessionEnded = true }, followMillis = 1_000)

  @Test
  fun refreshLoadsAgentsRunsApprovalsAndServers() = runTest {
    val agents = controller()
    agents.refresh()
    advanceUntilIdle()
    val state = agents.state.value
    assertFalse(state.loading)
    assertEquals(listOf("Research assistant", "Inbox helper", "Writer"), state.agents.map { it.name })
    assertEquals(listOf("run-waiting"), state.approvals.map { it.id })
    assertEquals(1, state.servers.size)
    assertEquals(2, state.runs.size)
  }

  @Test
  fun aStartedRunIsFollowedUntilItWaitsThenFinishesAfterApproval() = runTest {
    val agents = controller()
    var started: String? = null
    agents.startRun("agent-inbox", "Plan my week") { started = it }
    advanceUntilIdle()
    val runId = started!!
    assertEquals(RunStatus.RUNNING, agents.state.value.run(runId)!!.status)

    val following = launch { agents.follow(runId) }
    advanceUntilIdle()
    // It stops following when the run waits for approval.
    assertTrue(following.isCompleted)
    val waiting = agents.state.value.run(runId)!!
    assertEquals(RunStatus.WAITING, waiting.status)
    assertEquals("Sample web tools: send_email", waiting.pending.single().title)
    assertTrue(agents.state.value.approvals.any { it.id == runId })

    agents.answer(runId, approved = true)
    advanceUntilIdle()
    assertFalse(agents.state.value.approvals.any { it.id == runId })
    launch { agents.follow(runId) }
    advanceUntilIdle()
    val done = agents.state.value.run(runId)!!
    assertEquals(RunStatus.DONE, done.status)
    assertTrue(done.answer!!.contains("sample answer"))
    assertEquals(RunStepStatus.DONE, done.steps.first { it.kind == RunStepKind.TOOL }.status)
  }

  @Test
  fun aRunningRunIsCheckedAgainUntilItChanges() = runTest {
    val agents = controller()
    var started: String? = null
    agents.startRun("agent-inbox", "Plan") { started = it }
    advanceUntilIdle()
    // Advances one step per check, so the first check already sees it waiting.
    val following = launch { agents.follow(started!!) }
    runCurrent()
    advanceTimeBy(1_500)
    assertTrue(following.isCompleted)
  }

  @Test
  fun declinedStepsAreMarkedAndStoppingEndsTheRun() = runTest {
    val agents = controller()
    agents.answer("run-waiting", approved = false)
    advanceUntilIdle()
    val run = agents.state.value.run("run-waiting")!!
    assertEquals(RunStepStatus.DECLINED, run.steps.last().status)

    agents.stopRun("run-waiting")
    advanceUntilIdle()
    assertEquals(RunStatus.STOPPED, agents.state.value.run("run-waiting")!!.status)
  }

  @Test
  fun aRefusedStartShowsWhy() = runTest {
    gateway.startFailure = failed(FailReason.REJECTED, "budget_reached")
    val agents = controller()
    var started = false
    agents.startRun("agent-inbox", "Plan") { started = true }
    advanceUntilIdle()
    assertFalse(started)
    assertTrue(agents.state.value.notice!!.message.contains("budget"))
    agents.clearNotice()
    assertNull(agents.state.value.notice)
  }

  @Test
  fun savingAnAgentAddsItAndEditingReplacesIt() = runTest {
    val agents = controller()
    agents.refresh()
    advanceUntilIdle()
    var saved: AgentInfo? = null
    agents.saveAgent(null, AgentDraft("Writer", "Short.", Provider.GEMINI, "g-1", 5_000)) { saved = it }
    advanceUntilIdle()
    assertEquals("Writer", agents.state.value.agents.last().name)

    val writer = saved!!
    agents.saveAgent(writer.id, writer.toDraft().copy(name = "Editor")) {}
    advanceUntilIdle()
    assertEquals(
      listOf("Research assistant", "Inbox helper", "Writer", "Editor"),
      agents.state.value.agents.map { it.name },
    )

    agents.deleteAgent(writer.id) {}
    advanceUntilIdle()
    assertEquals(3, agents.state.value.agents.size)
  }

  @Test
  fun aTeamMembersRunOpensFromItsLeadsStepAndDeletingAMemberLeavesTheTeam() = runTest {
    val agents = controller()
    agents.refresh()
    advanceUntilIdle()
    assertEquals(listOf("agent-writer"), agents.state.value.agent("agent-research")!!.memberIds)
    // Member runs aren't listed on their own.
    assertNull(agents.state.value.runs.firstOrNull { it.id == "run-writer" })

    launch { agents.follow("run-waiting") }
    advanceUntilIdle()
    val asked = agents.state.value.run("run-waiting")!!.steps.first { it.childRunId != null }
    launch { agents.follow(asked.childRunId!!) }
    advanceUntilIdle()
    val member = agents.state.value.run("run-writer")!!
    assertEquals("run-waiting", member.parentRunId)
    assertEquals(RunStatus.DONE, member.status)

    var deleted = false
    agents.deleteRun("run-writer") { deleted = true }
    advanceUntilIdle()
    assertFalse(deleted)
    assertTrue(agents.state.value.notice!!.message.contains("lead's run"))

    agents.deleteAgent("agent-writer") {}
    advanceUntilIdle()
    assertEquals(emptyList<String>(), agents.state.value.agent("agent-research")!!.memberIds)
  }

  @Test
  fun anEndedSessionResetsEverything() = runTest {
    val agents = controller()
    agents.refresh()
    advanceUntilIdle()
    gateway.approvalsFailure = failed(FailReason.SESSION_ENDED)
    agents.refreshApprovals()
    advanceUntilIdle()
    assertTrue(sessionEnded)
    assertEquals(AgentsState(), agents.state.value)
  }

  @Test
  fun tokenCountsAreShort() {
    assertEquals("950", com.orchestrator.app.ui.agents.tokenCount(950))
    assertEquals("182k", com.orchestrator.app.ui.agents.tokenCount(182_400))
    assertEquals("1M", com.orchestrator.app.ui.agents.tokenCount(1_000_000))
    assertEquals("1.5M", com.orchestrator.app.ui.agents.tokenCount(1_540_000))
  }
}
