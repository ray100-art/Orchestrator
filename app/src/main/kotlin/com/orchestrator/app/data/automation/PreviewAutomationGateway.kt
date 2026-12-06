package com.orchestrator.app.data.automation

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.agent.AgentRun
import com.orchestrator.app.data.agent.PreviewAgentGateway
import com.orchestrator.app.data.chat.ChatFailure
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.mock.Provider
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Sample automations for the preview, kept in memory. Their runs are the sample agents' runs. */
class PreviewAutomationGateway(private val agents: PreviewAgentGateway) : AutomationGateway {
  private val lock = Mutex()
  private var automations = sampleAutomations()

  fun reset() {
    automations = sampleAutomations()
  }

  override suspend fun automations() = ok { automations }

  override suspend fun automation(id: String): ChatResult<AutomationInfo> {
    val found = lock.withLock { automations.firstOrNull { it.id == id } } ?: return failed("automation_not_found")
    return ChatResult.Ok(found.copy(runs = agents.runsOf(id)))
  }

  override suspend fun save(id: String?, draft: AutomationDraft): ChatResult<SavedAutomation> {
    val agentName = agents.agentName(draft.agentId.orEmpty()) ?: return failed("agent_not_found")
    return lock.withLock {
      val old = automations.firstOrNull { it.id == id }
      val newWebhook = draft.trigger == AutomationTrigger.WEBHOOK && old?.hasWebhook != true
      val saved =
        AutomationInfo(
          id = id ?: "automation-${UUID.randomUUID()}",
          name = draft.name.trim(),
          agentId = draft.agentId.orEmpty(),
          agentName = agentName,
          task = draft.task.trim(),
          enabled = draft.enabled,
          trigger = draft.trigger,
          days = if (draft.trigger == AutomationTrigger.SCHEDULE) draft.days else emptySet(),
          time = draft.time,
          timezone = draft.timezone,
          hasWebhook = draft.trigger == AutomationTrigger.WEBHOOK,
          nextRunAt = null,
          lastTriggeredAt = old?.lastTriggeredAt,
          lastSkip = old?.lastSkip,
        )
      automations = if (old == null) automations + saved else automations.map { if (it.id == id) saved else it }
      ChatResult.Ok(SavedAutomation(saved, if (newWebhook) sampleAddress() else null))
    }
  }

  override suspend fun setEnabled(id: String, enabled: Boolean) = ok {
    automations = automations.map { if (it.id == id) it.copy(enabled = enabled) else it }
    automations.first { it.id == id }
  }

  override suspend fun runNow(id: String): ChatResult<AgentRun> {
    val automation = lock.withLock { automations.firstOrNull { it.id == id } } ?: return failed("automation_not_found")
    return agents.start(automation.agentId, automation.task, automation.id)
  }

  override suspend fun newWebhook(id: String) = ok { SavedAutomation(automations.first { it.id == id }, sampleAddress()) }

  override suspend fun delete(id: String) = ok { automations = automations.filterNot { it.id == id } }

  /** A rough draft from a few words in the description, standing in for the model. */
  override suspend fun draft(description: String, provider: Provider, model: String): ChatResult<DraftOutcome> {
    val words = description.lowercase()
    if (words.trim().split(Regex("\\s+")).size < 3) {
      return ChatResult.Ok(DraftOutcome.Question("What should it do, and when should it run?"))
    }
    val webhook = listOf("when ", "whenever", "webhook").any { it in words }
    val days =
      when {
        "weekend" in words -> setOf(5, 6)
        "every day" in words || "daily" in words -> (0..6).toSet()
        else -> AutomationDraft.WEEKDAYS
      }
    val time = if ("evening" in words || "night" in words) "19:00" else "07:00"
    val draft =
      AutomationDraft(
        name = description.trim().split(Regex("\\s+")).take(4).joinToString(" ").take(60),
        agentId = "agent-research",
        task = description.trim(),
        trigger = if (webhook) AutomationTrigger.WEBHOOK else AutomationTrigger.SCHEDULE,
        days = if (webhook) emptySet() else days,
        time = time,
      )
    val explanation =
      if (webhook) "Research assistant does this each time its webhook is called. (Sample draft.)"
      else "Research assistant does this ${scheduleText(days, time).replaceFirstChar { it.lowercase() }}. (Sample draft.)"
    return ChatResult.Ok(DraftOutcome.Proposed(draft, explanation))
  }

  private suspend fun <T> ok(block: suspend () -> T): ChatResult<T> = lock.withLock { ChatResult.Ok(block()) }

  private fun failed(code: String): ChatResult<Nothing> =
    ChatResult.Failed(ChatFailure(FailReason.REJECTED, code, automationError(code)))
}

private fun sampleAddress() = "https://example.com/v1/hooks/sample-${UUID.randomUUID().toString().take(8)}"

private fun sampleAutomations() =
  listOf(
    AutomationInfo(
      id = "automation-news",
      name = "Morning news brief",
      agentId = "agent-research",
      agentName = "Research assistant",
      task = "Summarise this morning's news on solar power in five lines, with links.",
      enabled = true,
      trigger = AutomationTrigger.SCHEDULE,
      days = AutomationDraft.WEEKDAYS,
      time = "07:00",
      timezone = "Africa/Nairobi",
      hasWebhook = false,
      nextRunAt = null,
      lastTriggeredAt = "2026-12-04T04:00:00Z",
      lastSkip = null,
    ),
    AutomationInfo(
      id = "automation-orders",
      name = "New order replies",
      agentId = "agent-inbox",
      agentName = "Inbox helper",
      task = "Draft a friendly reply thanking the customer for their order.",
      enabled = false,
      trigger = AutomationTrigger.WEBHOOK,
      days = emptySet(),
      time = "08:00",
      timezone = "Africa/Nairobi",
      hasWebhook = true,
      nextRunAt = null,
      lastTriggeredAt = null,
      lastSkip = "key_missing",
    ),
  )
