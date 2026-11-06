package com.orchestrator.app.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.ChatDetail
import com.orchestrator.app.ImportChats
import com.orchestrator.app.data.mock.ImportStage
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.ui.chats.ChatRow
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.SectionHeader

@Composable
fun LibraryScreen(state: MockState, store: MockStore, nav: AppNavigator) {
  var query by rememberSaveable { mutableStateOf("") }
  val hits = store.search(query)
  val imported = state.chats.filter { it.importedFrom != null }

  AppScaffold(
    title = "Library",
    actions = {
      IconButton(onClick = { nav.go(ImportChats) }) {
        Icon(Icons.Outlined.UploadFile, contentDescription = "Import chats")
      }
      ApprovalsBell(state.pendingApprovals.size) { nav.go(Approvals) }
    },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
      OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        placeholder = { Text("Search all your chats") },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        singleLine = true,
      )
      when {
        query.isNotBlank() && hits.isEmpty() ->
          EmptyState(Icons.Outlined.Search, "Nothing found", "Try different words, such as “garden”.")
        query.isNotBlank() ->
          LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            items(hits, key = { it.chat.id }) { hit ->
              ChatRow(hit.chat, hit.snippet) { nav.go(ChatDetail(hit.chat.id)) }
            }
          }
        else ->
          LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item { SectionHeader("Imported chats") }
            items(imported, key = { it.id }) { chat -> ChatRow(chat) { nav.go(ChatDetail(chat.id)) } }
          }
      }
    }
  }
}

@Composable
fun ImportScreen(state: MockState, store: MockStore, nav: AppNavigator) {
  var provider by rememberSaveable { mutableStateOf(Provider.CHATGPT) }
  val job = state.importJob

  DisposableEffect(Unit) { onDispose { if (store.state.value.importJob?.stage == ImportStage.DONE) store.clearImport() } }

  AppScaffold(title = "Import chats", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Text("Bring your history with you", style = MaterialTheme.typography.titleLarge)
      Text(
        "Request a data export from the provider, then choose the file here. This copies your chats once. It doesn't keep them in sync with the provider's app.",
        style = MaterialTheme.typography.bodyMedium,
      )
      LabelledRow {
        Provider.entries.forEach { option ->
          FilterChip(
            selected = provider == option,
            onClick = { provider = option },
            label = { Text(option.label) },
          )
        }
      }
      if (state.offline) {
        Text(
          "You can import when you're back online.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
        )
      }
      Button(
        onClick = { store.startImport(provider) },
        enabled = !state.offline && job?.stage != ImportStage.READING,
      ) {
        Text("Choose export file")
      }
      when (job?.stage) {
        ImportStage.READING -> {
          LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
          Text("Reading your ${job.provider.label} export…", style = MaterialTheme.typography.bodyMedium)
        }
        ImportStage.DONE ->
          Text(
            "Added ${job.chatsAdded} chat to your Library.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
          )
        else -> Unit
      }
      SampleNotice("In this preview, no file is opened. The button adds one sample chat.")
    }
  }
}
