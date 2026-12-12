package com.orchestrator.app.ui.agents

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AgentDetail
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.EditAgent
import com.orchestrator.app.RunDetail
import com.orchestrator.app.ToolServers
import com.orchestrator.app.data.agent.AgentDraft
import com.orchestrator.app.data.agent.AgentInfo
import com.orchestrator.app.data.agent.AgentRun
import com.orchestrator.app.data.agent.AgentsController
import com.orchestrator.app.data.agent.AgentsState
import com.orchestrator.app.data.agent.PendingCall
import com.orchestrator.app.data.agent.RunStatus
import com.orchestrator.app.data.agent.RunStep
import com.orchestrator.app.data.agent.RunStepKind
import com.orchestrator.app.data.agent.RunStepStatus
import com.orchestrator.app.data.agent.agentError
import com.orchestrator.app.data.chat.ProviderModels
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.ui.chats.shortTime
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.LoadingButton
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.PillTone
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SectionHeader
import com.orchestrator.app.ui.components.StatusPill

private val RunStatus.tone: PillTone
  get() =
    when (this) {
      RunStatus.RUNNING -> PillTone.NEUTRAL
      RunStatus.WAITING -> PillTone.WAITING
      RunStatus.DONE -> PillTone.GOOD
      RunStatus.FAILED,
      RunStatus.STOPPED -> PillTone.BAD
    }

/** Tokens in a short form, such as 182k or 1.5M. */
internal fun tokenCount(tokens: Long): String =
  when {
    tokens >= 1_000_000 -> {
      val tenths = tokens / 100_000
      if (tenths % 10 == 0L) "${tenths / 10}M" else "${tenths / 10}.${tenths % 10}M"
    }
    tokens >= 1_000 -> "${tokens / 1_000}k"
    else -> "$tokens"
  }

private fun AgentInfo.budgetText() = "${tokenCount(tokensUsedThisMonth)} of ${tokenCount(monthlyTokenBudget)} tokens this month"

/** Why a run ended early, or null when there's nothing to say. */
private fun AgentRun.endNote(provider: Provider?): String? =
  when (status) {
    RunStatus.FAILED -> agentError(errorCode, provider?.label ?: "The provider").message
    RunStatus.STOPPED -> errorCode?.let { agentError(it).message } ?: "You stopped this run."
    else -> null
  }

@Composable
internal fun Notice(state: AgentsState, controller: AgentsController, modifier: Modifier = Modifier) {
  val notice = state.notice ?: return
  InlineMessage(
    notice.message,
    MessageTone.ERROR,
    modifier,
    action = { TextButton(onClick = controller::clearNotice) { Text("Dismiss") } },
  )
}

@Composable
fun AgentsScreen(state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  LaunchedEffect(Unit) { controller.refresh() }
  AppScaffold(
    title = "Agents",
    actions = {
      IconButton(onClick = { nav.go(ToolServers) }) { Icon(Icons.Outlined.Build, contentDescription = "Tool servers") }
      ApprovalsBell(state.approvals.size) { nav.go(Approvals) }
    },
    floatingActionButton = {
      ExtendedFloatingActionButton(
        onClick = { nav.go(EditAgent()) },
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text("New agent") },
      )
    },
  ) { padding ->
    LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 96.dp)) {
      item {
        Text(
          "Agents work on longer tasks with tools, and ask you before doing anything important.",
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      state.loadError?.let { error ->
        item {
          InlineMessage(
            error.message,
            MessageTone.ERROR,
            Modifier.padding(16.dp),
            action = { TextButton(onClick = controller::refresh) { Text("Retry") } },
          )
        }
      }
      if (state.loading && state.agents.isEmpty()) {
        item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
      } else if (state.agents.isEmpty() && state.loadError == null) {
        item {
          EmptyState(
            Icons.Outlined.AutoAwesome,
            "No agents yet",
            "Make one with New agent: give it instructions, a model and tools, then hand it tasks.",
          )
        }
      }
      items(state.agents, key = { it.id }) { agent -> AgentRow(agent) { nav.go(AgentDetail(agent.id)) } }
      if (state.runs.isNotEmpty()) {
        item { SectionHeader("Recent runs") }
        items(state.runs, key = { "run-" + it.id }) { run -> RunRow(run, showAgent = true) { nav.go(RunDetail(run.id)) } }
      }
    }
  }
}

@Composable
private fun AgentRow(agent: AgentInfo, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(agent.provider) },
    headlineContent = { Text(agent.name) },
    supportingContent = {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (agent.instructions.isNotBlank()) {
          Text(agent.instructions, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(agent.budgetText(), style = MaterialTheme.typography.labelSmall)
      }
    },
  )
}

@Composable
private fun RunRow(run: AgentRun, showAgent: Boolean, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    headlineContent = { Text(run.task, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    supportingContent = {
      val who = if (showAgent) "${run.agentName} · " else ""
      Text("$who${shortTime(run.createdAt)} · ${tokenCount(run.tokens)} tokens", style = MaterialTheme.typography.labelSmall)
    },
    trailingContent = { StatusPill(run.status.label, run.status.tone) },
  )
}

@Composable
fun AgentDetailScreen(agentId: String, state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  val agent = state.agent(agentId)
  if (agent == null) {
    MissingItem("Agent", nav::back)
    return
  }
  var task by rememberSaveable { mutableStateOf("") }
  var confirmDelete by rememberSaveable { mutableStateOf(false) }
  val runs = state.runs.filter { it.agentId == agentId }
  val servers = agent.toolServerIds.mapNotNull { state.server(it) }

  AppScaffold(
    title = agent.name,
    onBack = nav::back,
    actions = {
      IconButton(onClick = { nav.go(EditAgent(agentId)) }) { Icon(Icons.Outlined.Edit, contentDescription = "Edit agent") }
      IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = "Delete agent") }
    },
  ) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding).imePadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
      item {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          LabelledRow {
            ProviderBadge(agent.provider, 28.dp)
            Text("${agent.provider.label} · ${agent.model}", style = MaterialTheme.typography.labelLarge)
          }
          if (agent.instructions.isNotBlank()) Text(agent.instructions, style = MaterialTheme.typography.bodyLarge)
          OutlinedTextField(
            value = task,
            onValueChange = { task = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("What should it work on?") },
            minLines = 2,
          )
          Notice(state, controller)
          LoadingButton(
            text = "Start",
            busyText = "Starting…",
            busy = state.busy,
            enabled = task.isNotBlank() && !agent.budgetReached,
            onClick = {
              controller.startRun(agentId, task) { runId ->
                task = ""
                nav.go(RunDetail(runId))
              }
            },
          )
        }
      }
      item { SectionHeader("Budget this month") }
      item {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          LinearProgressIndicator(
            progress = { (agent.tokensUsedThisMonth.toFloat() / agent.monthlyTokenBudget).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
          )
          Text(
            "${agent.budgetText()}. It stops and tells you if it reaches the limit.",
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }
      item { SectionHeader("Tools it can use") }
      if (agent.searchChats) {
        item { ListItem(headlineContent = { Text("Search your chats") }, supportingContent = { Text("Built in. Only reads.") }) }
      }
      items(servers, key = { "server-" + it.id }) { server ->
        ListItem(
          headlineContent = { Text(server.name) },
          supportingContent = {
            val tools = server.tools.joinToString { it.name }.ifEmpty { "No tools listed" }
            Text(if (server.askFirst) "$tools. Asks you first." else tools)
          },
        )
      }
      if (!agent.searchChats && servers.isEmpty()) {
        item {
          Text(
            "None. It can only think and answer. Edit the agent to give it tools.",
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
      val members = agent.memberIds.mapNotNull { state.agent(it) }
      if (members.isNotEmpty()) {
        item { SectionHeader("Team") }
        item {
          Text(
            "It can hand parts of a task to these agents. Each one uses its own budget.",
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
        items(members, key = { "member-" + it.id }) { member -> AgentRow(member) { nav.go(AgentDetail(member.id)) } }
      }
      item { SectionHeader("Runs") }
      if (runs.isEmpty()) {
        item {
          Text("No runs yet.", modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
        }
      }
      items(runs, key = { "run-" + it.id }) { run -> RunRow(run, showAgent = false) { nav.go(RunDetail(run.id)) } }
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text("Delete ${agent.name}?") },
      text = { Text("Its runs are deleted too, and any it's working on stop.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = false
            controller.deleteAgent(agentId) { nav.back() }
          }
        ) {
          Text("Delete")
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
  }
}

@Composable
fun EditAgentScreen(
  agentId: String?,
  state: AgentsState,
  controller: AgentsController,
  models: (Provider) -> ProviderModels?,
  nav: AppNavigator,
) {
  val existing = agentId?.let { state.agent(it) }
  if (agentId != null && existing == null) {
    MissingItem("Agent", nav::back)
    return
  }
  val start = existing?.toDraft() ?: AgentDraft(model = models(Provider.CLAUDE)?.defaultModel.orEmpty())
  var name by rememberSaveable { mutableStateOf(start.name) }
  var instructions by rememberSaveable { mutableStateOf(start.instructions) }
  var provider by rememberSaveable { mutableStateOf(start.provider) }
  var model by rememberSaveable { mutableStateOf(start.model) }
  var budget by rememberSaveable { mutableStateOf((start.monthlyTokenBudget / 1_000).toString()) }
  var searchChats by rememberSaveable { mutableStateOf(start.searchChats) }
  var serverIds by rememberSaveable { mutableStateOf(start.toolServerIds) }
  var memberIds by rememberSaveable { mutableStateOf(start.memberIds) }
  val budgetTokens = budget.toLongOrNull()?.times(1_000)
  val draft = AgentDraft(name, instructions, provider, model, budgetTokens ?: 0, searchChats, serverIds, memberIds)
  val others = state.agents.filter { it.id != agentId }

  AppScaffold(title = if (existing == null) "New agent" else "Edit agent", onBack = nav::back) { padding ->
    LazyColumn(
      Modifier.fillMaxSize().padding(padding).imePadding(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
      }
      item {
        OutlinedTextField(
          instructions,
          { instructions = it.take(8_000) },
          Modifier.fillMaxWidth(),
          label = { Text("Instructions") },
          supportingText = { Text("What it's for and how it should work, in your words.") },
          minLines = 3,
        )
      }
      item { Text("Provider", style = MaterialTheme.typography.titleSmall) }
      item {
        // Wraps onto more lines, since the providers don't fit on one.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Provider.entries.forEach { option ->
            FilterChip(
              selected = provider == option,
              onClick = {
                if (provider != option) {
                  provider = option
                  model = models(option)?.defaultModel.orEmpty()
                }
              },
              label = { Text(option.label) },
            )
          }
        }
      }
      item {
        val choices = models(provider)?.models.orEmpty()
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          OutlinedTextField(
            model,
            { model = it.trim().take(200) },
            Modifier.fillMaxWidth(),
            label = { Text("Model") },
            singleLine = true,
            supportingText = {
              if (models(provider)?.hasKey == false) Text("Add a ${provider.label} key in Settings first.")
            },
          )
          if (choices.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              choices.take(3).forEach { choice ->
                FilterChip(selected = model == choice.id, onClick = { model = choice.id }, label = { Text(choice.name, maxLines = 1) })
              }
            }
          }
        }
      }
      item {
        OutlinedTextField(
          budget,
          { value -> budget = value.filter(Char::isDigit).take(7) },
          Modifier.fillMaxWidth(),
          label = { Text("Monthly budget, in thousands of tokens") },
          supportingText = { Text("It stops when it has used this many in a month. 1000 is a million tokens.") },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          singleLine = true,
        )
      }
      item { SectionHeader("Tools", Modifier.padding(top = 8.dp)) }
      item {
        ListItem(
          headlineContent = { Text("Search your chats") },
          supportingContent = { Text("Lets it read your saved and imported chats.") },
          trailingContent = { Switch(checked = searchChats, onCheckedChange = { searchChats = it }) },
        )
      }
      items(state.servers, key = { it.id }) { server ->
        val chosen = server.id in serverIds
        ListItem(
          modifier = Modifier.clickable { serverIds = if (chosen) serverIds - server.id else serverIds + server.id },
          headlineContent = { Text(server.name) },
          supportingContent = { Text("${server.tools.size} tools" + if (server.askFirst) ". Asks you first." else "") },
          trailingContent = {
            Checkbox(checked = chosen, onCheckedChange = { serverIds = if (it) serverIds + server.id else serverIds - server.id })
          },
        )
      }
      item {
        TextButton(onClick = { nav.go(ToolServers) }) {
          Text(if (state.servers.isEmpty()) "Add a tool server" else "Manage tool servers")
        }
      }
      item { SectionHeader("Team", Modifier.padding(top = 8.dp)) }
      item {
        Text(
          if (others.isEmpty()) {
            "Make more agents to give this one a team. It can then hand them parts of a task."
          } else {
            "It can hand parts of a task to the agents you pick. They can't use tools that ask you first."
          },
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      items(others, key = { "member-" + it.id }) { other ->
        val chosen = other.id in memberIds
        ListItem(
          modifier = Modifier.clickable { memberIds = if (chosen) memberIds - other.id else memberIds + other.id },
          leadingContent = { ProviderBadge(other.provider) },
          headlineContent = { Text(other.name) },
          trailingContent = {
            Checkbox(checked = chosen, onCheckedChange = { memberIds = if (it) memberIds + other.id else memberIds - other.id })
          },
        )
      }
      item { Notice(state, controller) }
      item {
        LoadingButton(
          text = if (existing == null) "Create agent" else "Save",
          busyText = "Saving…",
          busy = state.busy,
          enabled = draft.canSave,
          onClick = {
            controller.saveAgent(agentId, draft) { saved ->
              if (existing == null) nav.replace(AgentDetail(saved.id)) else nav.back()
            }
          },
        )
      }
    }
  }
}

@Composable
fun RunDetailScreen(runId: String, state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  // Checks the run every few seconds while it's working and on screen.
  LaunchedEffect(runId, state.run(runId)?.status) { controller.follow(runId) }
  val run = state.run(runId)
  if (run == null) {
    AppScaffold(title = "Run", onBack = nav::back) { padding ->
      Column(Modifier.padding(padding).padding(16.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    }
    return
  }
  val provider = state.agent(run.agentId)?.provider
  var confirmDelete by rememberSaveable { mutableStateOf(false) }

  AppScaffold(
    title = run.agentName,
    onBack = nav::back,
    actions = {
      if (!run.status.active && run.parentRunId == null) {
        IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = "Delete run") }
      }
    },
  ) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
      item {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(run.task, style = MaterialTheme.typography.titleLarge)
          LabelledRow {
            StatusPill(run.status.label, run.status.tone)
            Text(
              "${shortTime(run.createdAt)} · ${tokenCount(run.tokens)} tokens",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          run.parentRunId?.let { lead ->
            TextButton(onClick = { nav.go(RunDetail(lead)) }, contentPadding = PaddingValues(0.dp)) {
              Text("Part of a team. Open the lead's run")
            }
          }
          run.endNote(provider)?.let { InlineMessage(it, MessageTone.INFO) }
          Notice(state, controller)
          if (run.status == RunStatus.WAITING) {
            ApprovalCard(run.pending, state.busy, { controller.answer(runId, true) }, { controller.answer(runId, false) })
          }
          if (run.status.active) {
            OutlinedButton(onClick = { controller.stopRun(runId) }, enabled = !state.busy) { Text("Stop") }
          }
        }
      }
      items(run.steps, key = { it.id }) { step -> StepRow(step) { nav.go(RunDetail(it)) } }
      if (run.status == RunStatus.RUNNING) {
        item {
          LabelledRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text("Working…", style = MaterialTheme.typography.bodyMedium)
          }
        }
      }
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text("Delete this run?") },
      text = { Text("Its steps and answer are deleted. Tokens it used still count towards this month.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = false
            controller.deleteRun(runId) { nav.back() }
          }
        ) {
          Text("Delete")
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun StepRow(step: RunStep, onOpenRun: (String) -> Unit) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Column(Modifier.padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      when (step.status) {
        RunStepStatus.DONE ->
          when (step.kind) {
            RunStepKind.THOUGHT -> Icon(Icons.Outlined.Lightbulb, "Thought", tint = MaterialTheme.colorScheme.primary)
            RunStepKind.ANSWER -> Icon(Icons.Outlined.TaskAlt, "Answer", tint = MaterialTheme.colorScheme.primary)
            RunStepKind.TOOL -> Icon(Icons.Outlined.CheckCircle, "Done", tint = MaterialTheme.colorScheme.primary)
          }
        RunStepStatus.RUNNING -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        RunStepStatus.WAITING ->
          Icon(Icons.Outlined.RadioButtonUnchecked, "Waiting for you", tint = MaterialTheme.colorScheme.tertiary)
        RunStepStatus.DECLINED -> Icon(Icons.Outlined.Cancel, "Not done", tint = MaterialTheme.colorScheme.error)
        RunStepStatus.FAILED -> Icon(Icons.Outlined.ErrorOutline, "Failed", tint = MaterialTheme.colorScheme.error)
      }
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(step.title, style = MaterialTheme.typography.titleSmall)
      if (step.detail.isNotBlank()) {
        Text(
          step.detail,
          style = if (step.kind == RunStepKind.TOOL) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      step.result?.let { result ->
        Card(
          colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(result, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, maxLines = 12, overflow = TextOverflow.Ellipsis)
        }
      }
      if (step.status == RunStepStatus.DECLINED) {
        Text("Not done.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
      }
      step.childRunId?.let { child ->
        TextButton(onClick = { onOpenRun(child) }, contentPadding = PaddingValues(0.dp)) { Text("See its steps") }
      }
    }
  }
}

@Composable
private fun ApprovalCard(calls: List<PendingCall>, busy: Boolean, onApprove: () -> Unit, onDecline: () -> Unit) {
  Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
  ) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(
        if (calls.size == 1) "It wants to use this tool:" else "It wants to use these tools:",
        style = MaterialTheme.typography.titleSmall,
      )
      calls.forEach { call ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(call.title, style = MaterialTheme.typography.bodyMedium)
          Text(call.arguments, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LoadingButton("Approve", "Sending…", busy, onApprove, Modifier.weight(1f))
        OutlinedButton(onClick = onDecline, enabled = !busy, modifier = Modifier.weight(1f).height(52.dp)) {
          Text("Don't do it")
        }
      }
    }
  }
}

@Composable
fun ApprovalsScreen(state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  LaunchedEffect(Unit) { controller.refreshApprovals() }
  val waiting = state.approvals
  AppScaffold(title = "Approvals", onBack = nav::back) { padding ->
    if (waiting.isEmpty()) {
      EmptyState(
        Icons.Outlined.DoneAll,
        "Nothing needs you right now",
        "When an agent wants to use a tool that asks first, it will ask here.",
        Modifier.padding(padding),
      )
    } else {
      LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        item { Notice(state, controller) }
        items(waiting, key = { it.id }) { run ->
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(run.agentName, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(run.task, style = MaterialTheme.typography.titleMedium)
            ApprovalCard(run.pending, state.busy, { controller.answer(run.id, true) }, { controller.answer(run.id, false) })
            TextButton(onClick = { nav.go(RunDetail(run.id)) }, contentPadding = PaddingValues(0.dp)) {
              Text("See all steps")
            }
            HorizontalDivider()
          }
        }
        item { Spacer(Modifier.height(24.dp)) }
      }
    }
  }
}
