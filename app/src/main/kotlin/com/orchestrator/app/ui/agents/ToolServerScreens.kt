package com.orchestrator.app.ui.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AddToolServer
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.data.agent.AgentsController
import com.orchestrator.app.data.agent.AgentsState
import com.orchestrator.app.data.agent.ToolServer
import com.orchestrator.app.data.agent.ToolServerDraft
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.LoadingButton

@Composable
fun ToolServersScreen(state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  LaunchedEffect(Unit) { controller.refresh() }
  var removing by rememberSaveable { mutableStateOf<String?>(null) }
  AppScaffold(
    title = "Tool servers",
    onBack = nav::back,
    floatingActionButton = {
      ExtendedFloatingActionButton(
        onClick = { nav.go(AddToolServer) },
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text("Add server") },
      )
    },
  ) { padding ->
    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 96.dp)) {
      item {
        Text(
          "Tool servers give agents tools, using the Model Context Protocol (MCP). Only add servers you trust.",
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      item { Notice(state, controller, Modifier.padding(16.dp)) }
      if (state.servers.isEmpty() && !state.loading) {
        item {
          EmptyState(
            Icons.Outlined.Build,
            "No tool servers yet",
            "Add an MCP server by its address. Its tools can then be given to any agent.",
          )
        }
      }
      items(state.servers, key = { it.id }) { server ->
        ServerRow(
          server,
          busy = state.busy,
          onAskFirst = { controller.setAskFirst(server.id, it) },
          onRefresh = { controller.refreshServer(server.id) },
          onRemove = { removing = server.id },
        )
        HorizontalDivider()
      }
    }
  }

  val target = removing?.let { state.server(it) }
  if (target != null) {
    AlertDialog(
      onDismissRequest = { removing = null },
      title = { Text("Remove ${target.name}?") },
      text = { Text("Agents that use it lose its tools.") },
      confirmButton = {
        TextButton(
          onClick = {
            removing = null
            controller.deleteServer(target.id)
          }
        ) {
          Text("Remove")
        }
      },
      dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun ServerRow(
  server: ToolServer,
  busy: Boolean,
  onAskFirst: (Boolean) -> Unit,
  onRefresh: () -> Unit,
  onRemove: () -> Unit,
) {
  Column(Modifier.padding(vertical = 8.dp)) {
    ListItem(
      headlineContent = { Text(server.name) },
      supportingContent = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(server.url, style = MaterialTheme.typography.bodySmall)
          Text(
            server.tools.joinToString { it.name }.ifEmpty { "No tools listed" },
            style = MaterialTheme.typography.bodySmall,
          )
        }
      },
    )
    ListItem(
      headlineContent = { Text("Ask me before each tool call") },
      supportingContent = { Text("Recommended for anything that sends, buys, deletes or changes things.") },
      trailingContent = { Switch(checked = server.askFirst, onCheckedChange = onAskFirst, enabled = !busy) },
    )
    Row(Modifier.padding(horizontal = 8.dp)) {
      TextButton(onClick = onRefresh, enabled = !busy) { Text("List tools again") }
      TextButton(onClick = onRemove, enabled = !busy) { Text("Remove") }
    }
  }
}

@Composable
fun AddToolServerScreen(state: AgentsState, controller: AgentsController, nav: AppNavigator) {
  var name by rememberSaveable { mutableStateOf("") }
  var url by rememberSaveable { mutableStateOf("https://") }
  // Not saved across rotation, so the token doesn't sit in saved state.
  var token by androidx.compose.runtime.remember { mutableStateOf("") }
  var askFirst by rememberSaveable { mutableStateOf(true) }
  val ready = name.isNotBlank() && url.trim().length > "https://".length

  AppScaffold(title = "Add tool server", onBack = nav::back) { padding ->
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
          url,
          { url = it.trim().take(500) },
          Modifier.fillMaxWidth(),
          label = { Text("Address") },
          supportingText = { Text("The server's MCP address, starting with https://") },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
          singleLine = true,
        )
      }
      item {
        OutlinedTextField(
          token,
          { token = it.trim() },
          Modifier.fillMaxWidth(),
          label = { Text("Token (optional)") },
          supportingText = { Text("If the server needs one. It's stored encrypted and never shown again.") },
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          singleLine = true,
        )
      }
      item {
        ListItem(
          headlineContent = { Text("Ask me before each tool call") },
          supportingContent = { Text("You'll see exactly what will be sent, and can say no.") },
          trailingContent = { Switch(checked = askFirst, onCheckedChange = { askFirst = it }) },
        )
      }
      item { Notice(state, controller) }
      item {
        LoadingButton(
          text = "Add server",
          busyText = "Checking the server…",
          busy = state.busy,
          enabled = ready,
          onClick = {
            controller.addServer(ToolServerDraft(name, url, token.ifBlank { null }, askFirst)) {
              token = ""
              nav.back()
            }
          },
        )
      }
    }
  }
}
