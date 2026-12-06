package com.orchestrator.app.data.agent

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.chat.ChatError
import com.orchestrator.app.data.chat.ChatFailure
import com.orchestrator.app.data.chat.ChatResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AgentsState(
  val agents: List<AgentInfo> = emptyList(),
  /** The newest runs of every agent. */
  val runs: List<AgentRun> = emptyList(),
  /** Runs waiting for the person to approve or decline a tool call. */
  val approvals: List<AgentRun> = emptyList(),
  val servers: List<ToolServer> = emptyList(),
  /** True until the first load has finished or failed. */
  val loading: Boolean = true,
  val loadError: ChatError? = null,
  /** Runs opened on screen, with their steps, by ID. */
  val details: Map<String, AgentRun> = emptyMap(),
  /** Something is being saved, started or answered. */
  val busy: Boolean = false,
  /** Why the last action failed, until it's dismissed or another starts. */
  val notice: ChatError? = null,
) {
  fun agent(id: String): AgentInfo? = agents.firstOrNull { it.id == id }

  fun server(id: String): ToolServer? = servers.firstOrNull { it.id == id }

  /** The run with its steps when it has been opened, else its summary. */
  fun run(id: String): AgentRun? = details[id] ?: runs.firstOrNull { it.id == id } ?: approvals.firstOrNull { it.id == id }
}

/** Agents, their runs, approvals and tool servers. */
class AgentsController(
  private val gateway: () -> AgentGateway,
  private val scope: CoroutineScope,
  private val onSessionEnded: () -> Unit,
  /** How often a working run is checked while it's on screen. */
  private val followMillis: Long = 2_000,
) {
  private val _state = MutableStateFlow(AgentsState())
  val state: StateFlow<AgentsState> = _state.asStateFlow()

  fun reset() {
    _state.value = AgentsState()
  }

  fun clearNotice() = _state.update { it.copy(notice = null) }

  /** Loads everything the Agents tab shows. */
  fun refresh() {
    scope.launch {
      val agents = gateway().agents()
      val runs = gateway().runs()
      val approvals = gateway().approvals()
      val servers = gateway().toolServers()
      val failed = listOf(agents, runs, approvals, servers).filterIsInstance<ChatResult.Failed>().firstOrNull()
      if (failed != null && ended(failed.failure)) return@launch
      _state.update { state ->
        state.copy(
          agents = (agents as? ChatResult.Ok)?.value ?: state.agents,
          runs = (runs as? ChatResult.Ok)?.value ?: state.runs,
          approvals = (approvals as? ChatResult.Ok)?.value ?: state.approvals,
          servers = (servers as? ChatResult.Ok)?.value ?: state.servers,
          loading = false,
          loadError = failed?.failure?.let { loadError(it) },
        )
      }
    }
  }

  /** Just the approvals, for the bell on every tab. */
  fun refreshApprovals() {
    scope.launch {
      when (val result = gateway().approvals()) {
        is ChatResult.Ok -> _state.update { it.copy(approvals = result.value) }
        is ChatResult.Failed -> ended(result.failure)
      }
    }
  }

  fun saveAgent(agentId: String?, draft: AgentDraft, onSaved: (AgentInfo) -> Unit) =
    act(draft.provider.label, { gateway().saveAgent(agentId, draft) }) { saved ->
      _state.update { state ->
        val known = state.agents.any { it.id == saved.id }
        state.copy(agents = if (known) state.agents.map { if (it.id == saved.id) saved else it } else state.agents + saved)
      }
      onSaved(saved)
    }

  fun deleteAgent(agentId: String, onDeleted: () -> Unit) =
    act(null, { gateway().deleteAgent(agentId) }) {
      _state.update { state ->
        state.copy(
          agents = state.agents.filterNot { it.id == agentId }.map { it.copy(memberIds = it.memberIds - agentId) },
          runs = state.runs.filterNot { it.agentId == agentId },
          approvals = state.approvals.filterNot { it.agentId == agentId },
        )
      }
      onDeleted()
    }

  fun startRun(agentId: String, task: String, onStarted: (String) -> Unit) {
    if (task.isBlank()) return
    val providerName = _state.value.agent(agentId)?.provider?.label
    act(providerName, { gateway().startRun(agentId, task) }) { run ->
      remember(run)
      onStarted(run.id)
    }
  }

  /** Keeps a run on screen up to date until it ends. Cancel the caller to stop following. */
  suspend fun follow(runId: String) {
    while (true) {
      when (val result = gateway().run(runId)) {
        is ChatResult.Ok -> {
          remember(result.value)
          if (result.value.status != RunStatus.RUNNING) return
        }
        is ChatResult.Failed -> {
          if (ended(result.failure)) return
          // Offline or a server hiccup: keep the last known state and try again.
          if (result.failure.reason == FailReason.REJECTED) return
        }
      }
      delay(followMillis)
    }
  }

  fun answer(runId: String, approved: Boolean) =
    act(null, { gateway().answer(runId, approved) }) { run ->
      remember(run)
      _state.update { state -> state.copy(approvals = state.approvals.filterNot { it.id == runId }) }
    }

  fun stopRun(runId: String) = act(null, { gateway().stopRun(runId) }) { remember(it) }

  fun deleteRun(runId: String, onDeleted: () -> Unit) =
    act(null, { gateway().deleteRun(runId) }) {
      _state.update { state ->
        state.copy(runs = state.runs.filterNot { it.id == runId }, details = state.details - runId)
      }
      onDeleted()
    }

  fun addServer(draft: ToolServerDraft, onAdded: (ToolServer) -> Unit) =
    act(null, { gateway().addToolServer(draft) }) { server ->
      _state.update { it.copy(servers = it.servers + server) }
      onAdded(server)
    }

  fun setAskFirst(serverId: String, askFirst: Boolean) =
    act(null, { gateway().setAskFirst(serverId, askFirst) }) { replaceServer(it) }

  fun refreshServer(serverId: String) = act(null, { gateway().refreshToolServer(serverId) }) { replaceServer(it) }

  fun deleteServer(serverId: String) =
    act(null, { gateway().deleteToolServer(serverId) }) {
      _state.update { state ->
        state.copy(
          servers = state.servers.filterNot { it.id == serverId },
          agents = state.agents.map { agent -> agent.copy(toolServerIds = agent.toolServerIds - serverId) },
        )
      }
    }

  private fun replaceServer(server: ToolServer) =
    _state.update { state -> state.copy(servers = state.servers.map { if (it.id == server.id) server else it }) }

  /** Saves a run's latest state everywhere it's shown. */
  private fun remember(run: AgentRun) =
    _state.update { state ->
      val known = state.runs.any { it.id == run.id }
      val summary = run.copy(steps = emptyList())
      state.copy(
        details = state.details + (run.id to run),
        runs = if (known) state.runs.map { if (it.id == run.id) summary else it } else listOf(summary) + state.runs,
        approvals =
          if (run.status == RunStatus.WAITING) {
            state.approvals.filterNot { it.id == run.id } + summary
          } else {
            state.approvals.filterNot { it.id == run.id }
          },
      )
    }

  private fun <T> act(providerName: String?, request: suspend () -> ChatResult<T>, onOk: (T) -> Unit) {
    if (_state.value.busy) return
    _state.update { it.copy(busy = true, notice = null) }
    scope.launch {
      val result = request()
      _state.update { it.copy(busy = false) }
      when (result) {
        is ChatResult.Ok -> onOk(result.value)
        is ChatResult.Failed ->
          if (!ended(result.failure)) {
            _state.update { it.copy(notice = actionError(result.failure, providerName)) }
          }
      }
    }
  }

  private fun ended(failure: ChatFailure): Boolean {
    if (failure.reason != FailReason.SESSION_ENDED) return false
    reset()
    onSessionEnded()
    return true
  }

  private fun loadError(failure: ChatFailure): ChatError =
    if (failure.reason == FailReason.OFFLINE) {
      ChatError("You're offline. Agents will load when you're back online.", canRetry = true)
    } else {
      agentError(failure.code)
    }

  private fun actionError(failure: ChatFailure, providerName: String?): ChatError =
    when {
      failure.reason == FailReason.OFFLINE -> ChatError("You're offline. Try again when you're back online.", canRetry = true)
      failure.code == "too_fast" -> ChatError("That was a lot of requests at once. Wait a moment, then try again.", canRetry = true)
      else -> agentError(failure.code, providerName ?: "The provider")
    }
}
