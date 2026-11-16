package com.orchestrator.app.ui.agents

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AgentDetail
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.RunDetail
import com.orchestrator.app.data.mock.Agent
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Run
import com.orchestrator.app.data.mock.RunStatus
import com.orchestrator.app.data.mock.RunStep
import com.orchestrator.app.data.mock.StepStatus
import com.orchestrator.app.data.mock.asDollars
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.PillTone
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SectionHeader
import com.orchestrator.app.ui.components.StatusPill
import com.orchestrator.app.ui.components.StepKindIcon

private val RunStatus.tone: PillTone
  get() =
    when (this) {
      RunStatus.RUNNING -> PillTone.NEUTRAL
      RunStatus.WAITING -> PillTone.WAITING
      RunStatus.DONE -> PillTone.GOOD
      RunStatus.STOPPED -> PillTone.BAD
    }

@Composable
fun AgentsScreen(state: MockState, nav: AppNavigator) {
  AppScaffold(
    title = "Agents",
    actions = { ApprovalsBell(state.pendingApprovals.size) { nav.go(Approvals) } },
  ) { padding ->
    LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 16.dp)) {
      item {
        Text(
          "Agents work on longer tasks and ask you before doing anything important.",
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      items(state.agents, key = { it.id }) { agent -> AgentRow(agent) { nav.go(AgentDetail(agent.id)) } }
      if (state.runs.isNotEmpty()) {
        item { SectionHeader("Recent runs") }
        items(state.runs, key = { it.id }) { run -> RunRow(run) { nav.go(RunDetail(run.id)) } }
      }
    }
  }
}

@Composable
private fun AgentRow(agent: Agent, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(agent.provider) },
    headlineContent = { Text(agent.name) },
    supportingContent = {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(agent.purpose, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (agent.team.isNotEmpty()) {
          LabelledRow {
            Icon(Icons.Outlined.Groups, contentDescription = null, modifier = Modifier.size(16.dp))
            Text("Team of ${agent.team.size}", style = MaterialTheme.typography.labelSmall)
          }
        }
      }
    },
  )
}

@Composable
private fun RunRow(run: Run, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    headlineContent = { Text(run.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    supportingContent = {
      Text("${run.started} · ${run.costCents.asDollars()}", style = MaterialTheme.typography.labelSmall)
    },
    trailingContent = { StatusPill(run.status.label, run.status.tone) },
  )
}

@Composable
fun AgentDetailScreen(agentId: String, state: MockState, store: MockStore, nav: AppNavigator) {
  val agent = state.agent(agentId)
  if (agent == null) {
    MissingItem("Agent", nav::back)
    return
  }
  var task by rememberSaveable { mutableStateOf("") }
  val runs = state.runs.filter { it.agentId == agentId }

  AppScaffold(title = agent.name, onBack = nav::back) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding).imePadding()) {
      item {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text(agent.purpose, style = MaterialTheme.typography.bodyLarge)
          OutlinedTextField(
            value = task,
            onValueChange = { task = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("What should it work on?") },
          )
          Button(
            onClick = {
              val runId = store.startRun(agentId, task)
              task = ""
              if (runId != null) nav.go(RunDetail(runId))
            }
          ) {
            Text("Start")
          }
        }
      }
      if (agent.team.isNotEmpty()) {
        item { SectionHeader("Team") }
        items(agent.team, key = { it.role }) { member ->
          ListItem(
            leadingContent = { ProviderBadge(member.provider, 32.dp) },
            headlineContent = { Text(member.role) },
            supportingContent = { Text(member.provider.label) },
          )
        }
      }
      item { SectionHeader("Tools it can use") }
      items(agent.tools, key = { it }) { tool -> ListItem(headlineContent = { Text(tool) }) }
      item { SectionHeader("Budget this month") }
      item {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          LinearProgressIndicator(
            progress = { agent.spentCents.toFloat() / agent.monthlyBudgetCents },
            modifier = Modifier.fillMaxWidth(),
          )
          Text(
            "${agent.spentCents.asDollars()} of ${agent.monthlyBudgetCents.asDollars()}. It stops and tells you if it reaches the limit.",
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }
      item { SectionHeader("Runs") }
      if (runs.isEmpty()) {
        item {
          Text(
            "No runs yet.",
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
      items(runs, key = { it.id }) { run -> RunRow(run) { nav.go(RunDetail(run.id)) } }
      item { Spacer(Modifier.height(24.dp)) }
    }
  }
}

@Composable
fun RunDetailScreen(runId: String, state: MockState, store: MockStore, nav: AppNavigator) {
  val run = state.run(runId)
  if (run == null) {
    MissingItem("Run", nav::back)
    return
  }
  AppScaffold(title = "Run", onBack = nav::back) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
      item {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(run.title, style = MaterialTheme.typography.titleLarge)
          LabelledRow {
            StatusPill(run.status.label, run.status.tone)
            Text(
              "${run.started} · ${run.costCents.asDollars()}",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
      itemsIndexed(run.steps) { index, step ->
        StepRow(
          step = step,
          canRewind = step.status == StepStatus.DONE && run.status != RunStatus.RUNNING,
          onRewind = { store.rewind(runId, index) },
          onApprove = { store.approve(runId) },
          onReject = { store.reject(runId) },
        )
      }
    }
  }
}

@Composable
private fun StepRow(
  step: RunStep,
  canRewind: Boolean,
  onRewind: () -> Unit,
  onApprove: () -> Unit,
  onReject: () -> Unit,
) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Column(Modifier.padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      when (step.status) {
        StepStatus.DONE ->
          Icon(Icons.Outlined.CheckCircle, "Done", tint = MaterialTheme.colorScheme.primary)
        StepStatus.RUNNING -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        StepStatus.REJECTED ->
          Icon(Icons.Outlined.Cancel, "Rejected", tint = MaterialTheme.colorScheme.error)
        StepStatus.WAITING_FOR_APPROVAL ->
          Icon(Icons.Outlined.RadioButtonUnchecked, "Waiting", tint = MaterialTheme.colorScheme.tertiary)
        StepStatus.PENDING ->
          Icon(Icons.Outlined.RadioButtonUnchecked, "Not started", tint = MaterialTheme.colorScheme.outlineVariant)
      }
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      LabelledRow {
        Text(step.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        StepKindIcon(step.kind)
      }
      step.output?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      if (step.status == StepStatus.WAITING_FOR_APPROVAL) {
        ApprovalCard(step.approvalDetail.orEmpty(), onApprove, onReject)
      }
      if (canRewind) {
        TextButton(onClick = onRewind, contentPadding = PaddingValues(horizontal = 0.dp)) {
          Icon(Icons.Outlined.History, contentDescription = null, modifier = Modifier.size(16.dp))
          Text("  Rewind to here")
        }
      }
    }
  }
}

@Composable
private fun ApprovalCard(detail: String, onApprove: () -> Unit, onReject: () -> Unit) {
  Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
  ) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(detail, style = MaterialTheme.typography.bodyMedium)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onApprove) { Text("Approve") }
        OutlinedButton(onClick = onReject) { Text("Don't do it") }
      }
    }
  }
}

@Composable
fun ApprovalsScreen(state: MockState, store: MockStore, nav: AppNavigator) {
  val waiting = state.pendingApprovals
  AppScaffold(title = "Approvals", onBack = nav::back) { padding ->
    if (waiting.isEmpty()) {
      EmptyState(
        Icons.Outlined.DoneAll,
        "Nothing needs you right now",
        "When an agent or automation wants to do something important, it will ask here first.",
        Modifier.padding(padding),
      )
    } else {
      LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        items(waiting, key = { it.id }) { run ->
          val step = run.steps.first { it.status == StepStatus.WAITING_FOR_APPROVAL }
          val agent = state.agent(run.agentId)
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
              agent?.name.orEmpty(),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
            Text(run.title, style = MaterialTheme.typography.titleMedium)
            ApprovalCard(step.approvalDetail.orEmpty(), { store.approve(run.id) }, { store.reject(run.id) })
            TextButton(onClick = { nav.go(RunDetail(run.id)) }, contentPadding = PaddingValues(0.dp)) {
              Text("See all steps")
            }
            HorizontalDivider()
          }
        }
      }
    }
  }
}
