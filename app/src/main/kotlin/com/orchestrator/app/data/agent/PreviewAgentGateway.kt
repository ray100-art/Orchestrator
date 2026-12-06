package com.orchestrator.app.data.agent

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.chat.ChatFailure
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.mock.Provider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val SAMPLE_SERVER = "server-sample"
private const val SAMPLE_WAIT_MILLIS = 300L

/**
 * Sample agents for the preview, kept in memory. A new run moves on one step each time it's
 * checked, and pauses for approval before its "send" step, like a real one.
 */
class PreviewAgentGateway(private val hasKey: (Provider) -> Boolean) : AgentGateway {
  private val lock = Mutex()
  private var servers = sampleServers()
  private var agents = sampleAgents()
  private var runs = sampleRuns()

  fun reset() {
    servers = sampleServers()
    agents = sampleAgents()
    runs = sampleRuns()
  }

  override suspend fun toolServers() = ok { servers }

  override suspend fun addToolServer(draft: ToolServerDraft) = ok {
    delay(SAMPLE_WAIT_MILLIS)
    val server =
      ToolServer(
        "server-${UUID.randomUUID()}",
        draft.name.trim(),
        draft.url.trim(),
        !draft.token.isNullOrBlank(),
        draft.askFirst,
        listOf(ToolInfo("lookup", "A sample tool.")),
      )
    servers = servers + server
    server
  }

  override suspend fun setAskFirst(serverId: String, askFirst: Boolean) = ok {
    servers = servers.map { if (it.id == serverId) it.copy(askFirst = askFirst) else it }
    servers.first { it.id == serverId }
  }

  override suspend fun refreshToolServer(serverId: String) = ok { servers.first { it.id == serverId } }

  override suspend fun deleteToolServer(serverId: String) = ok {
    servers = servers.filterNot { it.id == serverId }
    agents = agents.map { it.copy(toolServerIds = it.toolServerIds - serverId) }
  }

  override suspend fun agents() = ok { agents }

  /** The runs an automation started, newest first. */
  internal suspend fun runsOf(automationId: String): List<AgentRun> =
    lock.withLock { runs.filter { it.automationId == automationId }.map { it.copy(steps = emptyList()) } }

  internal suspend fun agentName(agentId: String): String? = lock.withLock { agents.firstOrNull { it.id == agentId }?.name }

  override suspend fun saveAgent(agentId: String?, draft: AgentDraft) = ok {
    val saved =
      AgentInfo(
        agentId ?: "agent-${UUID.randomUUID()}",
        draft.name.trim(),
        draft.instructions.trim(),
        draft.provider,
        draft.model.trim(),
        draft.monthlyTokenBudget,
        agents.firstOrNull { it.id == agentId }?.tokensUsedThisMonth ?: 0,
        draft.searchChats,
        draft.toolServerIds,
        draft.memberIds,
      )
    agents = if (agentId == null) agents + saved else agents.map { if (it.id == agentId) saved else it }
    saved
  }

  override suspend fun deleteAgent(agentId: String) = ok {
    agents = agents.filterNot { it.id == agentId }.map { it.copy(memberIds = it.memberIds - agentId) }
    runs = runs.filterNot { it.agentId == agentId }
  }

  override suspend fun startRun(agentId: String, task: String): ChatResult<AgentRun> = start(agentId, task, null)

  /** Starts a run for a sample automation. */
  internal suspend fun start(agentId: String, task: String, automationId: String?): ChatResult<AgentRun> = lock.withLock {
    val agent = agents.firstOrNull { it.id == agentId } ?: return failed("agent_gone")
    if (automationId != null && runs.any { it.automationId == automationId && it.status.active }) {
      return failed("still_running")
    }
    if (!hasKey(agent.provider)) return failed("key_missing")
    val run =
      AgentRun(
        id = "run-${UUID.randomUUID()}",
        agentId = agent.id,
        agentName = agent.name,
        task = task.trim(),
        status = RunStatus.RUNNING,
        errorCode = null,
        answer = null,
        pending = emptyList(),
        modelCalls = 0,
        tokens = 0,
        createdAt = nowIso(),
        steps = emptyList(),
        automationId = automationId,
      )
    runs = listOf(run) + runs
    ChatResult.Ok(run)
  }

  override suspend fun runs(agentId: String?) = ok {
    runs
      .filter { it.parentRunId == null && (agentId == null || it.agentId == agentId) }
      .map { it.copy(steps = emptyList()) }
  }

  override suspend fun run(runId: String) = ok {
    val run = runs.first { it.id == runId }
    val next = if (run.status == RunStatus.RUNNING) advance(run) else run
    save(next)
  }

  override suspend fun answer(runId: String, approved: Boolean): ChatResult<AgentRun> = lock.withLock {
    val run = runs.first { it.id == runId }
    if (run.status != RunStatus.WAITING) return failed("not_waiting")
    val steps =
      run.steps.map {
        if (it.status != RunStepStatus.WAITING) {
          it
        } else if (approved) {
          it.copy(status = RunStepStatus.DONE, result = "Sent (sample).")
        } else {
          it.copy(status = RunStepStatus.DECLINED)
        }
      }
    ChatResult.Ok(save(run.copy(status = RunStatus.RUNNING, pending = emptyList(), steps = steps)))
  }

  override suspend fun stopRun(runId: String) = ok {
    val run = runs.first { it.id == runId }
    if (!run.status.active) return@ok run
    save(
      run.copy(
        status = RunStatus.STOPPED,
        pending = emptyList(),
        steps =
          run.steps.map {
            if (it.status == RunStepStatus.WAITING || it.status == RunStepStatus.RUNNING) {
              it.copy(status = RunStepStatus.DECLINED)
            } else {
              it
            }
          },
      )
    )
  }

  override suspend fun deleteRun(runId: String): ChatResult<Unit> = lock.withLock {
    if (runs.first { it.id == runId }.parentRunId != null) return failed("part_of_team_run")
    runs = runs.filterNot { it.id == runId || it.parentRunId == runId }
    ChatResult.Ok(Unit)
  }

  override suspend fun approvals() = ok {
    runs.filter { it.status == RunStatus.WAITING }.map { it.copy(steps = emptyList()) }
  }

  /** One step further: thinking, then asking to send, then the answer. */
  private fun advance(run: AgentRun): AgentRun {
    val turn = run.modelCalls + 1
    val tokens = run.tokens + 420
    return when {
      run.steps.isEmpty() ->
        run.copy(
          modelCalls = turn,
          tokens = tokens,
          steps =
            listOf(
              RunStep(1, RunStepKind.THOUGHT, RunStepStatus.DONE, "Thinking", "I'll draft a short summary, then send it.", null),
              RunStep(
                2,
                RunStepKind.TOOL,
                RunStepStatus.WAITING,
                "Sample web tools: send_email",
                "{\n \"to\": \"you@example.com\",\n \"subject\": \"${run.task.take(40)}\"\n}",
                null,
              ),
            ),
          status = RunStatus.WAITING,
          pending =
            listOf(PendingCall("call-1", "Sample web tools: send_email", "{\n \"to\": \"you@example.com\"\n}")),
        )
      else ->
        run.copy(
          modelCalls = turn,
          tokens = tokens,
          status = RunStatus.DONE,
          answer = "Done. This is a sample answer: the real agent's answer appears here.",
          steps =
            run.steps +
              RunStep(
                run.steps.size + 1L,
                RunStepKind.ANSWER,
                RunStepStatus.DONE,
                "Answer",
                "Done. This is a sample answer: the real agent's answer appears here.",
                null,
              ),
        )
    }
  }

  private fun save(run: AgentRun): AgentRun {
    runs = runs.map { if (it.id == run.id) run else it }
    return run
  }

  private suspend fun <T> ok(block: suspend () -> T): ChatResult<T> = lock.withLock { ChatResult.Ok(block()) }

  private fun failed(code: String): ChatResult<Nothing> =
    ChatResult.Failed(ChatFailure(FailReason.REJECTED, code, agentError(code)))
}

// By hand, because java.time needs Android 8 and this app supports Android 7.
private fun nowIso(): String =
  SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

private fun sampleServers() =
  listOf(
    ToolServer(
      SAMPLE_SERVER,
      "Sample web tools",
      "https://tools.example.com/mcp",
      hasToken = false,
      askFirst = true,
      tools = listOf(ToolInfo("fetch_page", "Reads a web page."), ToolInfo("send_email", "Sends an email.")),
    )
  )

private fun sampleAgents() =
  listOf(
    AgentInfo(
      "agent-research",
      "Research assistant",
      "Find good sources and summarise them briefly, with links.",
      Provider.CLAUDE,
      "sample-claude",
      monthlyTokenBudget = 1_000_000,
      tokensUsedThisMonth = 182_000,
      searchChats = true,
      toolServerIds = listOf(SAMPLE_SERVER),
      memberIds = listOf("agent-writer"),
    ),
    AgentInfo(
      "agent-inbox",
      "Inbox helper",
      "Draft replies to email. Never send without asking.",
      Provider.CHATGPT,
      "sample-gpt",
      monthlyTokenBudget = 500_000,
      tokensUsedThisMonth = 24_000,
      searchChats = false,
      toolServerIds = emptyList(),
    ),
    AgentInfo(
      "agent-writer",
      "Writer",
      "Turn notes into short, clear text.",
      Provider.CLAUDE,
      "sample-claude",
      monthlyTokenBudget = 300_000,
      tokensUsedThisMonth = 6_000,
      searchChats = false,
      toolServerIds = emptyList(),
    ),
  )

private fun sampleRuns() =
  listOf(
    AgentRun(
      id = "run-waiting",
      agentId = "agent-research",
      agentName = "Research assistant",
      task = "Summarise this week's news on solar panels and email it to me",
      status = RunStatus.WAITING,
      errorCode = null,
      answer = null,
      pending = listOf(PendingCall("call-1", "Sample web tools: send_email", "{\n \"to\": \"you@example.com\"\n}")),
      modelCalls = 3,
      tokens = 9_800,
      createdAt = "2026-12-06T08:15:00Z",
      steps =
        listOf(
          RunStep(1, RunStepKind.TOOL, RunStepStatus.DONE, "Sample web tools: fetch_page", "{\n \"url\": \"https://news.example.com/solar\"\n}", "Five stories found."),
          RunStep(
            2,
            RunStepKind.TOOL,
            RunStepStatus.DONE,
            "Asked Writer",
            "{\n \"task\": \"Summarise these five stories in a short paragraph\"\n}",
            "Solar prices fell again this week, and two new rooftop schemes opened.",
            childRunId = "run-writer",
          ),
          RunStep(3, RunStepKind.THOUGHT, RunStepStatus.DONE, "Thinking", "I have a summary. I'll email it.", null),
          RunStep(4, RunStepKind.TOOL, RunStepStatus.WAITING, "Sample web tools: send_email", "{\n \"to\": \"you@example.com\"\n}", null),
        ),
    ),
    AgentRun(
      id = "run-writer",
      agentId = "agent-writer",
      agentName = "Writer",
      task = "Summarise these five stories in a short paragraph",
      status = RunStatus.DONE,
      errorCode = null,
      answer = "Solar prices fell again this week, and two new rooftop schemes opened.",
      pending = emptyList(),
      modelCalls = 1,
      tokens = 1_500,
      createdAt = "2026-12-06T08:14:00Z",
      steps =
        listOf(
          RunStep(1, RunStepKind.ANSWER, RunStepStatus.DONE, "Answer", "Solar prices fell again this week, and two new rooftop schemes opened.", null),
        ),
      parentRunId = "run-waiting",
    ),
    AgentRun(
      id = "run-done",
      agentId = "agent-inbox",
      agentName = "Inbox helper",
      task = "Draft a polite reply declining Friday's meeting",
      status = RunStatus.DONE,
      errorCode = null,
      answer = "Here's a draft: \"Thanks for the invite. I can't make Friday, but I'm free on Monday.\"",
      pending = emptyList(),
      modelCalls = 1,
      tokens = 1_200,
      createdAt = "2026-12-05T16:40:00Z",
      steps =
        listOf(
          RunStep(1, RunStepKind.ANSWER, RunStepStatus.DONE, "Answer", "Here's a draft: \"Thanks for the invite. I can't make Friday, but I'm free on Monday.\"", null),
        ),
    ),
  )
