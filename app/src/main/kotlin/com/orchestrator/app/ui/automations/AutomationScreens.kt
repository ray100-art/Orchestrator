package com.orchestrator.app.ui.automations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AgentDetail
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.AutomationDetail
import com.orchestrator.app.EditAgent
import com.orchestrator.app.EditAutomation
import com.orchestrator.app.NewAutomation
import com.orchestrator.app.RunDetail
import com.orchestrator.app.data.agent.AgentInfo
import com.orchestrator.app.data.automation.AutomationDraft
import com.orchestrator.app.data.automation.AutomationInfo
import com.orchestrator.app.data.automation.AutomationTrigger
import com.orchestrator.app.data.automation.AutomationsController
import com.orchestrator.app.data.automation.AutomationsState
import com.orchestrator.app.data.automation.DAY_NAMES
import com.orchestrator.app.data.automation.DraftOutcome
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.automation.skipText
import com.orchestrator.app.data.automation.triggerText
import com.orchestrator.app.ui.chats.shortTime
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LoadingButton
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SectionHeader
import java.util.Locale

@Composable
private fun Notice(state: AutomationsState, controller: AutomationsController, modifier: Modifier = Modifier) {
  val notice = state.notice ?: return
  InlineMessage(
    notice.message,
    MessageTone.ERROR,
    modifier,
    action = { TextButton(onClick = controller::clearNotice) { Text("Dismiss") } },
  )
}

private fun AutomationInfo.summary(): String {
  val status = if (enabled) triggerText() else "Off"
  return "$status · $agentName"
}

@Composable
fun AutomationsScreen(state: AutomationsState, controller: AutomationsController, approvalsWaiting: Int, nav: AppNavigator) {
  LaunchedEffect(Unit) { controller.refresh() }
  AppScaffold(
    title = "Automations",
    actions = { ApprovalsBell(approvalsWaiting) { nav.go(Approvals) } },
    floatingActionButton = {
      ExtendedFloatingActionButton(
        onClick = { nav.go(NewAutomation()) },
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text("New automation") },
      )
    },
  ) { padding ->
    LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 96.dp)) {
      item {
        Text(
          "An automation has an agent do a task on a schedule, or when another service calls its webhook.",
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
      item { Notice(state, controller, Modifier.padding(horizontal = 16.dp)) }
      if (state.loading && state.automations.isEmpty()) {
        item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
      } else if (state.automations.isEmpty() && state.loadError == null) {
        item {
          EmptyState(
            Icons.Outlined.AccountTree,
            "No automations yet",
            "Make one with New automation. You'll pick an agent, its task, and when it runs.",
          )
        }
      }
      items(state.automations, key = { it.id }) { automation ->
        ListItem(
          modifier = Modifier.clickable { nav.go(AutomationDetail(automation.id)) },
          headlineContent = { Text(automation.name) },
          supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(automation.summary())
              automation.lastSkip?.let {
                Text(skipText(it), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
              }
            }
          },
          trailingContent = {
            Switch(
              checked = automation.enabled,
              onCheckedChange = { controller.setEnabled(automation.id, it) },
              enabled = !state.busy,
              modifier = Modifier.semantics { contentDescription = "${automation.name} on or off" },
            )
          },
        )
      }
    }
  }
}

@Composable
fun AutomationDetailScreen(automationId: String, state: AutomationsState, controller: AutomationsController, nav: AppNavigator) {
  LaunchedEffect(automationId) { controller.open(automationId) }
  val automation = state.automation(automationId)
  if (automation == null) {
    if (state.loading) {
      AppScaffold(title = "Automation", onBack = nav::back) { padding ->
        Column(Modifier.padding(padding).padding(16.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
      }
    } else {
      MissingItem("Automation", nav::back)
    }
    return
  }
  var confirmDelete by rememberSaveable { mutableStateOf(false) }
  var confirmNewAddress by rememberSaveable { mutableStateOf(false) }

  AppScaffold(
    title = automation.name,
    onBack = nav::back,
    actions = {
      IconButton(onClick = { nav.go(EditAutomation(automationId)) }) {
        Icon(Icons.Outlined.Edit, contentDescription = "Edit automation")
      }
      IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = "Delete automation") }
    },
  ) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
      item {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text(automation.task, style = MaterialTheme.typography.bodyLarge)
          ListItem(
            modifier = Modifier.clickable { nav.go(AgentDetail(automation.agentId)) },
            headlineContent = { Text(automation.agentName) },
            supportingContent = { Text("The agent that does it") },
          )
          ListItem(
            headlineContent = { Text(automation.triggerText()) },
            supportingContent = {
              val next = automation.nextRunAt?.let { " Next: ${shortTime(it)}." }.orEmpty()
              Text(
                when (automation.trigger) {
                  AutomationTrigger.SCHEDULE -> "Times are in ${automation.timezone}.$next"
                  AutomationTrigger.WEBHOOK -> "Another service starts it by calling its address."
                }
              )
            },
            trailingContent = {
              Switch(
                checked = automation.enabled,
                onCheckedChange = { controller.setEnabled(automationId, it) },
                enabled = !state.busy,
                modifier = Modifier.semantics { contentDescription = "On or off" },
              )
            },
          )
          automation.lastSkip?.let { InlineMessage(skipText(it), MessageTone.INFO) }
          if (automation.trigger == AutomationTrigger.WEBHOOK) {
            WebhookCard(automationId, state, controller) { confirmNewAddress = true }
          }
          Notice(state, controller)
          LoadingButton(
            text = "Run now",
            busyText = "Starting…",
            busy = state.busy,
            onClick = { controller.runNow(automationId) { runId -> nav.go(RunDetail(runId)) } },
          )
        }
      }
      item { SectionHeader("Runs") }
      if (automation.runs.isEmpty()) {
        item {
          Text("No runs yet.", modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
        }
      }
      items(automation.runs, key = { it.id }) { run ->
        ListItem(
          modifier = Modifier.clickable { nav.go(RunDetail(run.id)) },
          headlineContent = { Text(run.status.label) },
          supportingContent = { Text(run.answer ?: run.task, maxLines = 2, overflow = TextOverflow.Ellipsis) },
          trailingContent = { Text(shortTime(run.createdAt), style = MaterialTheme.typography.labelSmall) },
        )
      }
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text("Delete ${automation.name}?") },
      text = { Text("It stops running. Its past runs stay with its agent.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = false
            controller.delete(automationId) { nav.back() }
          }
        ) {
          Text("Delete")
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
  }
  if (confirmNewAddress) {
    AlertDialog(
      onDismissRequest = { confirmNewAddress = false },
      title = { Text("Make a new address?") },
      text = { Text("The old address stops working at once. Anything using it will need the new one.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmNewAddress = false
            controller.newWebhook(automationId)
          }
        ) {
          Text("Make new address")
        }
      },
      dismissButton = { TextButton(onClick = { confirmNewAddress = false }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun WebhookCard(automationId: String, state: AutomationsState, controller: AutomationsController, onNewAddress: () -> Unit) {
  @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
  val shown = state.webhook?.takeIf { it.automationId == automationId }
  Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("Webhook address", style = MaterialTheme.typography.titleSmall)
      if (shown != null) {
        SelectionContainer { Text(shown.url, style = MaterialTheme.typography.bodySmall) }
        Text(
          "Copy it now: it won't be shown again. Keep it secret, since anyone with it can start this automation. " +
            "Whatever is sent to it is passed to the agent as information.",
          style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(onClick = { clipboard.setText(AnnotatedString(shown.url)) }) { Text("Copy address") }
          TextButton(onClick = controller::dismissWebhook) { Text("Done") }
        }
      } else {
        Text(
          "The address was shown when it was made. If it's lost, make a new one.",
          style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = onNewAddress, enabled = !state.busy, contentPadding = PaddingValues(0.dp)) {
          Text("Make a new address")
        }
      }
    }
  }
}

/** Describe the automation in words and have the model fill in the form below. */
@Composable
private fun DescribeCard(
  description: String,
  onDescription: (String) -> Unit,
  drafter: Pair<Provider, String>?,
  drafting: Boolean,
  question: String?,
  explanation: String?,
  onDraft: () -> Unit,
) {
  Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("Describe it", style = MaterialTheme.typography.titleSmall)
      OutlinedTextField(
        description,
        onDescription,
        Modifier.fillMaxWidth(),
        placeholder = { Text("Every weekday at 7, summarise the news on solar power for me") },
        minLines = 2,
      )
      when {
        drafter == null ->
          Text(
            "Add an API key in Settings to draft automations from a description. You can still fill in the form yourself.",
            style = MaterialTheme.typography.bodySmall,
          )
        else ->
          LoadingButton(
            text = "Draft it",
            busyText = "Drafting…",
            busy = drafting,
            enabled = description.isNotBlank(),
            onClick = onDraft,
          )
      }
      drafter?.let { (provider, model) ->
        Text(
          "Uses your ${provider.label} key ($model). Nothing is saved until you save it.",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      question?.let { InlineMessage(it, MessageTone.INFO) }
      if (question == null) explanation?.let { InlineMessage(it, MessageTone.INFO) }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun EditAutomationScreen(
  automationId: String?,
  initialTask: String,
  state: AutomationsState,
  controller: AutomationsController,
  agents: List<AgentInfo>,
  /** The provider and model to draft with, or null when no provider has a key. */
  drafter: Pair<Provider, String>?,
  nav: AppNavigator,
) {
  val existing = automationId?.let { state.automation(it) }
  if (automationId != null && existing == null) {
    MissingItem("Automation", nav::back)
    return
  }
  val start = existing?.toDraft() ?: AutomationDraft(agentId = agents.singleOrNull()?.id)
  var description by rememberSaveable { mutableStateOf(initialTask) }
  var explanation by rememberSaveable { mutableStateOf<String?>(null) }
  var name by rememberSaveable { mutableStateOf(start.name) }
  var agentId by rememberSaveable { mutableStateOf(start.agentId) }
  var task by rememberSaveable { mutableStateOf(start.task) }
  var trigger by rememberSaveable { mutableStateOf(start.trigger) }
  var days by rememberSaveable { mutableStateOf(start.days.sorted()) }
  var time by rememberSaveable { mutableStateOf(start.time) }
  var pickingTime by rememberSaveable { mutableStateOf(false) }
  val draft = start.copy(name = name, agentId = agentId, task = task, trigger = trigger, days = days.toSet(), time = time)
  // A draft from the model fills the form, for the person to check and change before saving.
  val proposal = state.proposal
  LaunchedEffect(proposal) {
    if (proposal is DraftOutcome.Proposed) {
      val drafted = proposal.draft
      name = drafted.name
      task = drafted.task
      drafted.agentId?.let { agentId = it }
      trigger = drafted.trigger
      if (drafted.days.isNotEmpty()) days = drafted.days.sorted()
      time = drafted.time
      explanation = proposal.explanation.ifBlank { "Here's a draft. Check it, then save." }
      controller.takeDraft()
    }
  }

  AppScaffold(title = if (existing == null) "New automation" else "Edit automation", onBack = nav::back) { padding ->
    LazyColumn(
      Modifier.fillMaxSize().padding(padding).imePadding(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (existing == null) {
        item {
          DescribeCard(
            description = description,
            onDescription = { description = it.take(2_000) },
            drafter = drafter,
            drafting = state.drafting,
            question = (proposal as? DraftOutcome.Question)?.text,
            explanation = explanation,
            onDraft = { drafter?.let { (provider, model) -> controller.draft(description, provider, model) } },
          )
        }
        item { SectionHeader("Details", Modifier.padding(top = 4.dp)) }
      }
      item {
        OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
      }
      item {
        OutlinedTextField(
          task,
          { task = it.take(8_000) },
          Modifier.fillMaxWidth(),
          label = { Text("Task") },
          supportingText = { Text("What the agent should do each time, in your words.") },
          minLines = 3,
        )
      }
      item { SectionHeader("Agent", Modifier.padding(top = 4.dp)) }
      if (agents.isEmpty()) {
        item {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("An automation needs an agent to do the work.", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { nav.go(EditAgent()) }, contentPadding = PaddingValues(0.dp)) { Text("Make an agent") }
          }
        }
      }
      items(agents, key = { it.id }) { agent ->
        ListItem(
          modifier = Modifier.clickable { agentId = agent.id },
          leadingContent = { ProviderBadge(agent.provider) },
          headlineContent = { Text(agent.name) },
          trailingContent = { RadioButton(selected = agentId == agent.id, onClick = { agentId = agent.id }) },
        )
      }
      item { SectionHeader("When it runs", Modifier.padding(top = 4.dp)) }
      item {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AutomationTrigger.entries.forEach { option ->
            FilterChip(selected = trigger == option, onClick = { trigger = option }, label = { Text(option.label) })
          }
        }
      }
      if (trigger == AutomationTrigger.SCHEDULE) {
        item {
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DAY_NAMES.forEachIndexed { index, day ->
              val chosen = index in days
              FilterChip(
                selected = chosen,
                onClick = { days = if (chosen) days - index else (days + index).sorted() },
                label = { Text(day.take(3)) },
                modifier = Modifier.semantics { contentDescription = day },
              )
            }
          }
        }
        item {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = { pickingTime = true }) { Text("At $time") }
            Text(
              if (days.isEmpty()) "Pick at least one day." else "Times are in ${draft.timezone}, this phone's timezone.",
              style = MaterialTheme.typography.bodySmall,
              color = if (days.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      } else {
        item {
          Text(
            "After saving you'll get a secret address. When another service calls it, the agent does the task, " +
              "with whatever was sent passed along as information.",
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
      item { Notice(state, controller) }
      item {
        LoadingButton(
          text = if (existing == null) "Create automation" else "Save",
          busyText = "Saving…",
          busy = state.busy,
          enabled = draft.canSave,
          onClick = {
            controller.save(automationId, draft) { saved ->
              if (existing == null) nav.replace(AutomationDetail(saved.id)) else nav.back()
            }
          },
        )
      }
    }
  }

  if (pickingTime) {
    val (hours, minutes) = time.split(":").map { it.toInt() }
    val picker = rememberTimePickerState(initialHour = hours, initialMinute = minutes, is24Hour = true)
    AlertDialog(
      onDismissRequest = { pickingTime = false },
      title = { Text("Time") },
      text = { TimePicker(picker) },
      confirmButton = {
        TextButton(
          onClick = {
            time = String.format(Locale.ROOT, "%02d:%02d", picker.hour, picker.minute)
            pickingTime = false
          }
        ) {
          Text("OK")
        }
      },
      dismissButton = { TextButton(onClick = { pickingTime = false }) { Text("Cancel") } },
    )
  }
}
