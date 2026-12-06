package com.orchestrator.app.data.agent

import com.orchestrator.app.data.chat.ChatError
import com.orchestrator.app.data.mock.Provider

data class ToolInfo(val name: String, val description: String)

/** An MCP server the person added. Its token, if any, never comes back from the server. */
data class ToolServer(
  val id: String,
  val name: String,
  val url: String,
  val hasToken: Boolean,
  /** Tools on this server run only after the person approves each call. */
  val askFirst: Boolean,
  val tools: List<ToolInfo>,
)

/** What the person typed to add a server. Not a data class, so printing it can't show the token. */
class ToolServerDraft(val name: String, val url: String, val token: String?, val askFirst: Boolean)

data class AgentInfo(
  val id: String,
  val name: String,
  val instructions: String,
  val provider: Provider,
  val model: String,
  val monthlyTokenBudget: Long,
  val tokensUsedThisMonth: Long,
  val searchChats: Boolean,
  val toolServerIds: List<String>,
  /** The agents in its team, if it leads one. */
  val memberIds: List<String> = emptyList(),
) {
  val budgetReached: Boolean get() = tokensUsedThisMonth >= monthlyTokenBudget

  fun toDraft() =
    AgentDraft(name, instructions, provider, model, monthlyTokenBudget, searchChats, toolServerIds, memberIds)
}

data class AgentDraft(
  val name: String = "",
  val instructions: String = "",
  val provider: Provider = Provider.CLAUDE,
  val model: String = "",
  val monthlyTokenBudget: Long = DEFAULT_MONTHLY_TOKENS,
  val searchChats: Boolean = false,
  val toolServerIds: List<String> = emptyList(),
  val memberIds: List<String> = emptyList(),
) {
  val canSave: Boolean get() = name.isNotBlank() && model.isNotBlank() && monthlyTokenBudget > 0

  companion object {
    const val DEFAULT_MONTHLY_TOKENS = 1_000_000L
  }
}

enum class RunStatus(val apiName: String, val label: String) {
  RUNNING("running", "Working"),
  WAITING("waiting", "Needs your approval"),
  DONE("done", "Finished"),
  FAILED("failed", "Failed"),
  STOPPED("stopped", "Stopped");

  val active: Boolean get() = this == RUNNING || this == WAITING

  companion object {
    fun fromApi(name: String): RunStatus = entries.firstOrNull { it.apiName == name } ?: FAILED
  }
}

enum class RunStepKind { THOUGHT, TOOL, ANSWER }

enum class RunStepStatus { RUNNING, WAITING, DONE, DECLINED, FAILED }

data class RunStep(
  val id: Long,
  val kind: RunStepKind,
  val status: RunStepStatus,
  val title: String,
  /** For a tool, the arguments sent. Otherwise the text. */
  val detail: String,
  /** For a tool, what came back. */
  val result: String?,
  /** For a step that asked a team member, the member's run. */
  val childRunId: String? = null,
)

/** A tool call waiting for the person, with exactly what would be sent. */
data class PendingCall(val id: String, val title: String, val arguments: String)

data class AgentRun(
  val id: String,
  val agentId: String,
  val agentName: String,
  val task: String,
  val status: RunStatus,
  /** Why it failed or stopped early, as a fixed code. */
  val errorCode: String?,
  val answer: String?,
  val pending: List<PendingCall>,
  val modelCalls: Int,
  val tokens: Long,
  /** ISO time from the server, in UTC. */
  val createdAt: String,
  /** Only filled in for a single run's details. */
  val steps: List<RunStep> = emptyList(),
  /** For a team member's run, the run of the lead that asked it. */
  val parentRunId: String? = null,
  /** Set when an automation started the run. */
  val automationId: String? = null,
)

/** Wording for an agent's codes, falling back to the chat wording for provider codes. */
fun agentError(code: String?, providerName: String = "The provider"): ChatError =
  when (code) {
    "key_missing", "no_key" ->
      ChatError("Add your $providerName API key in Settings so this agent can work.", canRetry = false, needsKey = true)
    "budget_reached" ->
      ChatError("This agent has used its token budget for this month. Raise it to carry on.", canRetry = false)
    "step_limit" -> ChatError("The agent took 25 steps without finishing, so it stopped.", canRetry = true)
    "time_limit" -> ChatError("The agent worked for 30 minutes without finishing, so it stopped.", canRetry = true)
    "blocked" -> ChatError("$providerName blocked the agent's reply under its safety rules.", canRetry = false)
    "agent_gone" -> ChatError("This agent was deleted.", canRetry = false)
    "agent_not_found" -> ChatError("This agent was deleted.", canRetry = false)
    "run_not_found" -> ChatError("This run was deleted.", canRetry = false)
    "tool_server_not_found" -> ChatError("That tool server was removed.", canRetry = false)
    "too_many_runs" -> ChatError("Three runs are already working. Wait for one to finish.", canRetry = true)
    "too_many_agents" -> ChatError("You have 50 agents, the most allowed. Delete one first.", canRetry = false)
    "too_many_tool_servers" -> ChatError("You have 20 tool servers, the most allowed. Remove one first.", canRetry = false)
    "address_not_allowed" ->
      ChatError("Use the server's full https:// address, without a user name or password.", canRetry = false)
    "server_not_public" -> ChatError("That address leads to a private network, which isn't allowed.", canRetry = false)
    "server_unreachable" ->
      ChatError("The server couldn't be reached, or isn't an MCP server. Check the address and token.", canRetry = true)
    "not_waiting" -> ChatError("This run isn't waiting for you any more.", canRetry = false)
    "run_in_progress" -> ChatError("Stop the run before deleting it.", canRetry = false)
    "part_of_team_run" -> ChatError("This is part of a team's run. Delete the lead's run instead.", canRetry = false)
    else -> ChatError.forCode(code, providerName)
  }
