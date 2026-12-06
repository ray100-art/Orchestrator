package com.orchestrator.app.data.automation

import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.apiName
import com.orchestrator.app.data.agent.AgentRun
import com.orchestrator.app.data.agent.toRun
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.chat.apiCall
import com.orchestrator.app.data.mock.Provider

interface AutomationGateway {
  suspend fun automations(): ChatResult<List<AutomationInfo>>

  suspend fun automation(id: String): ChatResult<AutomationInfo>

  suspend fun save(id: String?, draft: AutomationDraft): ChatResult<SavedAutomation>

  suspend fun setEnabled(id: String, enabled: Boolean): ChatResult<AutomationInfo>

  suspend fun runNow(id: String): ChatResult<AgentRun>

  suspend fun newWebhook(id: String): ChatResult<SavedAutomation>

  suspend fun delete(id: String): ChatResult<Unit>

  /** Drafts an automation from [description] with the person's key. Nothing is saved. */
  suspend fun draft(description: String, provider: Provider, model: String): ChatResult<DraftOutcome>
}

/** Talks to the server. [serverUrl] turns a webhook's path into the full address to share. */
internal class ApiAutomationGateway(
  private val api: AutomationApi,
  private val tokens: TokenStore,
  private val serverUrl: String,
) : AutomationGateway {
  override suspend fun automations() = call { api.automations().mapNotNull { it.toAutomation() } }

  override suspend fun automation(id: String) = call { api.automation(id).toAutomation() ?: unknown() }

  override suspend fun save(id: String?, draft: AutomationDraft) = call {
    val body =
      AutomationBody(
        name = draft.name.trim(),
        agentId = draft.agentId.orEmpty(),
        task = draft.task.trim(),
        enabled = draft.enabled,
        trigger = draft.trigger.apiName,
        scheduleDays = if (draft.trigger == AutomationTrigger.SCHEDULE) draft.days.sorted() else emptyList(),
        scheduleTime = draft.time,
        timezone = draft.timezone,
      )
    saved(if (id == null) api.create(body) else api.update(id, body))
  }

  override suspend fun setEnabled(id: String, enabled: Boolean) = call {
    api.setEnabled(id, EnabledBody(enabled)).toAutomation() ?: unknown()
  }

  override suspend fun runNow(id: String) = call { api.runNow(id).toRun() }

  override suspend fun newWebhook(id: String) = call { saved(api.newWebhook(id)) }

  override suspend fun delete(id: String) = call { api.delete(id) }

  override suspend fun draft(description: String, provider: Provider, model: String) = call {
    val response = api.draft(DraftRequestBody(description.trim(), provider.apiName, model))
    val found = response.draft
    val trigger = found?.let { AutomationTrigger.fromApi(it.trigger) }
    if (found == null || trigger == null) {
      DraftOutcome.Question(response.question ?: "Could you say a bit more about what it should do, and when?")
    } else {
      DraftOutcome.Proposed(
        AutomationDraft(
          name = found.name,
          agentId = found.agentId,
          task = found.task,
          trigger = trigger,
          days = found.scheduleDays.filter { it in 0..6 }.toSet(),
          time = found.scheduleTime,
        ),
        found.explanation,
      )
    }
  }

  private fun saved(response: AutomationResponse) =
    SavedAutomation(
      response.toAutomation() ?: unknown(),
      response.webhookPath?.let { serverUrl.trimEnd('/') + it },
    )

  private fun unknown(): Nothing = throw kotlinx.serialization.SerializationException("Unknown trigger")

  private suspend fun <T> call(block: suspend () -> T): ChatResult<T> = apiCall(tokens, block)
}

internal fun AutomationResponse.toAutomation(): AutomationInfo? {
  val known = AutomationTrigger.fromApi(trigger) ?: return null
  return AutomationInfo(
    id = id,
    name = name,
    agentId = agentId,
    agentName = agentName,
    task = task,
    enabled = enabled,
    trigger = known,
    days = scheduleDays.filter { it in 0..6 }.toSet(),
    time = scheduleTime,
    timezone = timezone,
    hasWebhook = hasWebhook,
    nextRunAt = nextRunAt,
    lastTriggeredAt = lastTriggeredAt,
    lastSkip = lastSkip,
    runs = runs.map { it.toRun() },
  )
}
