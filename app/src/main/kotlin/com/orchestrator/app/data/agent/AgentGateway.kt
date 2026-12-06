package com.orchestrator.app.data.agent

import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.apiName
import com.orchestrator.app.data.account.providerFromApi
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.chat.apiCall

/** Everything the app asks of the backend about agents, their runs and tool servers. */
interface AgentGateway {
  suspend fun toolServers(): ChatResult<List<ToolServer>>

  suspend fun addToolServer(draft: ToolServerDraft): ChatResult<ToolServer>

  suspend fun setAskFirst(serverId: String, askFirst: Boolean): ChatResult<ToolServer>

  /** Lists the server's tools again. */
  suspend fun refreshToolServer(serverId: String): ChatResult<ToolServer>

  suspend fun deleteToolServer(serverId: String): ChatResult<Unit>

  suspend fun agents(): ChatResult<List<AgentInfo>>

  /** Creates an agent, or changes the one with [agentId]. */
  suspend fun saveAgent(agentId: String?, draft: AgentDraft): ChatResult<AgentInfo>

  suspend fun deleteAgent(agentId: String): ChatResult<Unit>

  suspend fun startRun(agentId: String, task: String): ChatResult<AgentRun>

  /** The newest runs, of every agent or of one. */
  suspend fun runs(agentId: String? = null): ChatResult<List<AgentRun>>

  /** One run with its steps. */
  suspend fun run(runId: String): ChatResult<AgentRun>

  /** Approves or declines every tool call the run is waiting on. */
  suspend fun answer(runId: String, approved: Boolean): ChatResult<AgentRun>

  suspend fun stopRun(runId: String): ChatResult<AgentRun>

  suspend fun deleteRun(runId: String): ChatResult<Unit>

  suspend fun approvals(): ChatResult<List<AgentRun>>
}

internal class ApiAgentGateway(private val api: AgentApi, private val tokens: TokenStore) : AgentGateway {
  override suspend fun toolServers() = call { api.toolServers().map { it.toServer() } }

  override suspend fun addToolServer(draft: ToolServerDraft) = call {
    api.addToolServer(AddToolServerBody(draft.name, draft.url, draft.token?.ifBlank { null }, draft.askFirst)).toServer()
  }

  override suspend fun setAskFirst(serverId: String, askFirst: Boolean) = call {
    api.updateToolServer(serverId, UpdateToolServerBody(askFirst = askFirst)).toServer()
  }

  override suspend fun refreshToolServer(serverId: String) = call { api.refreshToolServer(serverId).toServer() }

  override suspend fun deleteToolServer(serverId: String) = call { api.deleteToolServer(serverId) }

  override suspend fun agents() = call { api.agents().mapNotNull { it.toAgent() } }

  override suspend fun saveAgent(agentId: String?, draft: AgentDraft) = call {
    val body =
      AgentBody(
        name = draft.name.trim(),
        instructions = draft.instructions.trim(),
        provider = draft.provider.apiName,
        model = draft.model.trim(),
        monthlyTokenBudget = draft.monthlyTokenBudget,
        searchChats = draft.searchChats,
        toolServerIds = draft.toolServerIds,
        memberIds = draft.memberIds,
      )
    val saved = if (agentId == null) api.createAgent(body) else api.updateAgent(agentId, body)
    saved.toAgent() ?: throw kotlinx.serialization.SerializationException("Unknown provider")
  }

  override suspend fun deleteAgent(agentId: String) = call { api.deleteAgent(agentId) }

  override suspend fun startRun(agentId: String, task: String) = call {
    api.startRun(agentId, StartRunBody(task.trim())).toRun()
  }

  override suspend fun runs(agentId: String?) = call { api.runs(agentId).map { it.toRun() } }

  override suspend fun run(runId: String) = call { api.run(runId).toRun() }

  override suspend fun answer(runId: String, approved: Boolean) = call {
    api.answer(runId, ApprovalBody(approved)).toRun()
  }

  override suspend fun stopRun(runId: String) = call { api.stopRun(runId).toRun() }

  override suspend fun deleteRun(runId: String) = call { api.deleteRun(runId) }

  override suspend fun approvals() = call { api.approvals().map { it.toRun() } }

  private suspend fun <T> call(block: suspend () -> T): ChatResult<T> = apiCall(tokens, block)
}

internal fun ToolServerResponse.toServer() =
  ToolServer(id, name, url, hasToken, askFirst, tools.map { ToolInfo(it.name, it.description) })

internal fun AgentResponse.toAgent(): AgentInfo? {
  val known = providerFromApi(provider) ?: return null
  return AgentInfo(
    id,
    name,
    instructions,
    known,
    model,
    monthlyTokenBudget,
    tokensUsedThisMonth,
    searchChats,
    toolServerIds,
    memberIds,
  )
}

internal fun RunResponse.toRun() =
  AgentRun(
    id = id,
    agentId = agentId,
    agentName = agentName,
    task = task,
    status = RunStatus.fromApi(status),
    errorCode = errorCode,
    answer = answer,
    pending = pendingApproval.map { PendingCall(it.id, it.title, it.arguments) },
    modelCalls = modelCalls,
    tokens = inputTokens + outputTokens,
    createdAt = createdAt,
    steps = steps.mapNotNull { it.toStep() },
    parentRunId = parentRunId,
    automationId = automationId,
  )

private fun StepResponse.toStep(): RunStep? {
  val kind = RunStepKind.entries.firstOrNull { it.name.equals(this.kind, ignoreCase = true) } ?: return null
  val status = RunStepStatus.entries.firstOrNull { it.name.equals(this.status, ignoreCase = true) } ?: RunStepStatus.DONE
  return RunStep(id, kind, status, title, detail, result, childRunId)
}
