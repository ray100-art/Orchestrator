package com.orchestrator.app.ui.automations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.AutomationDetail
import com.orchestrator.app.NewAutomation
import com.orchestrator.app.data.mock.Automation
import com.orchestrator.app.data.mock.AutomationStep
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.SectionHeader
import com.orchestrator.app.ui.components.StepKindIcon
import kotlinx.coroutines.delay

@Composable
fun AutomationsScreen(state: MockState, store: MockStore, approvalsWaiting: Int, nav: AppNavigator) {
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
      items(state.automations, key = { it.id }) { automation ->
        ListItem(
          modifier = Modifier.clickable { nav.go(AutomationDetail(automation.id)) },
          headlineContent = { Text(automation.name) },
          supportingContent = { Text("${automation.trigger}\nLast run: ${automation.lastRun}") },
          trailingContent = {
            Switch(
              checked = automation.enabled,
              onCheckedChange = { store.setAutomationEnabled(automation.id, it) },
              modifier = Modifier.semantics { contentDescription = "${automation.name} on or off" },
            )
          },
        )
      }
    }
  }
}

@Composable
private fun StepListRow(number: Int, step: AutomationStep) {
  ListItem(
    leadingContent = { Text("$number", style = MaterialTheme.typography.titleMedium) },
    headlineContent = { Text(step.title) },
    supportingContent = { Text(step.kind.label) },
    trailingContent = { StepKindIcon(step.kind) },
  )
}

@Composable
fun AutomationDetailScreen(automationId: String, state: MockState, store: MockStore, nav: AppNavigator) {
  val automation = state.automation(automationId)
  if (automation == null) {
    MissingItem("Automation", nav::back)
    return
  }
  AppScaffold(title = automation.name, onBack = nav::back) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
      item {
        ListItem(
          headlineContent = { Text(if (automation.enabled) "On" else "Off") },
          supportingContent = { Text(automation.trigger) },
          trailingContent = {
            Switch(
              checked = automation.enabled,
              onCheckedChange = { store.setAutomationEnabled(automationId, it) },
              modifier = Modifier.semantics { contentDescription = "Turn ${automation.name} on or off" },
            )
          },
        )
      }
      item {
        OutlinedButton(
          onClick = { store.runAutomationNow(automationId) },
          modifier = Modifier.padding(horizontal = 16.dp),
        ) {
          Text("Run now")
        }
      }
      item { SectionHeader("Steps") }
      itemsIndexed(automation.steps) { index, step -> StepListRow(index + 1, step) }
      item { SectionHeader("Recent runs") }
      if (automation.history.isEmpty()) {
        item {
          Text(
            "It hasn't run yet.",
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
      items(automation.history) { run ->
        ListItem(
          leadingContent = {
            Icon(
              if (run.succeeded) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
              contentDescription = if (run.succeeded) "Succeeded" else "Failed",
              tint = if (run.succeeded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
          },
          headlineContent = { Text(run.whenLabel) },
          supportingContent = { Text(run.result) },
        )
      }
    }
  }
}

/** Automations are described in words and reviewed as a list of steps, since canvases suit phones badly. */
@Composable
fun NewAutomationScreen(initialRequest: String, store: MockStore, nav: AppNavigator) {
  var request by rememberSaveable { mutableStateOf(initialRequest) }
  var submitted by rememberSaveable { mutableStateOf<String?>(null) }
  var draft by remember { mutableStateOf<Automation?>(null) }

  LaunchedEffect(submitted) {
    val asked = submitted ?: return@LaunchedEffect
    draft = null
    delay(900)
    draft = store.draftAutomation(asked)
  }

  AppScaffold(title = "New automation", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text("Describe what you want to happen", style = MaterialTheme.typography.titleMedium)
      OutlinedTextField(
        value = request,
        onValueChange = { request = it },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("Every morning, summarise my calendar and send it to a chat") },
        minLines = 3,
      )
      Button(onClick = { submitted = request }, enabled = request.isNotBlank()) { Text("Draft the steps") }

      if (submitted != null && draft == null) {
        LabelledRow {
          CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
          Text("Working out the steps…", style = MaterialTheme.typography.bodyMedium)
        }
      }
      draft?.let { current ->
        SampleNotice("Sample draft: the finished app would build these steps from what you wrote.")
        Card(Modifier.fillMaxWidth()) {
          Column(Modifier.padding(vertical = 8.dp)) {
            Text(
              "Review before turning it on",
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
              style = MaterialTheme.typography.titleSmall,
            )
            current.steps.forEachIndexed { index, step -> StepListRow(index + 1, step) }
          }
        }
        LabelledRow {
          Button(onClick = { nav.replace(AutomationDetail(store.saveAutomation(current))) }) { Text("Turn it on") }
          TextButton(onClick = { submitted = null; draft = null }) { Text("Change it") }
        }
      }
    }
  }
}
