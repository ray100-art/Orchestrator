package com.orchestrator.app.ui.chats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AddKey
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.ChatDetail
import com.orchestrator.app.Compare
import com.orchestrator.app.NewAutomation
import com.orchestrator.app.data.mock.Chat
import com.orchestrator.app.data.mock.CompareAnswer
import com.orchestrator.app.data.mock.Message
import com.orchestrator.app.data.mock.MessageRole
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.asDollars
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.StatusPill
import com.orchestrator.app.ui.components.PillTone
import kotlinx.coroutines.delay

@Composable
fun ChatsScreen(state: MockState, store: MockStore, nav: AppNavigator) {
  val chats = state.chats.filter { it.importedFrom == null }
  val defaultProvider = Provider.entries.firstOrNull { state.usableKey(it) != null } ?: Provider.CLAUDE
  AppScaffold(
    title = "Chats",
    actions = {
      IconButton(onClick = { nav.go(Compare()) }) {
        Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = "Compare providers")
      }
      ApprovalsBell(state.pendingApprovals.size) { nav.go(Approvals) }
    },
    floatingActionButton = {
      ExtendedFloatingActionButton(
        onClick = { nav.go(ChatDetail(store.newChat(defaultProvider))) },
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text("New chat") },
      )
    },
  ) { padding ->
    if (chats.isEmpty()) {
      EmptyState(
        Icons.AutoMirrored.Outlined.Chat,
        "No chats yet",
        "Start a chat with Claude, ChatGPT or Gemini.",
        Modifier.padding(padding),
      )
    } else {
      LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 96.dp)) {
        items(chats, key = { it.id }) { chat -> ChatRow(chat) { nav.go(ChatDetail(chat.id)) } }
      }
    }
  }
}

@Composable
fun ChatRow(chat: Chat, snippet: String? = null, onClick: () -> Unit) {
  val preview = snippet ?: chat.messages.lastOrNull { it.role != MessageRole.HANDOFF }?.text.orEmpty()
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(chat.provider) },
    headlineContent = { Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    trailingContent = { Text(chat.updated, style = MaterialTheme.typography.labelSmall) },
  )
}

@Composable
fun ChatDetailScreen(chatId: String, state: MockState, store: MockStore, nav: AppNavigator) {
  val chat = state.chat(chatId)
  if (chat == null) {
    MissingItem("Chat", nav::back)
    return
  }
  var draft by rememberSaveable(chatId) { mutableStateOf("") }
  var editingId by rememberSaveable(chatId) { mutableStateOf<String?>(null) }
  var menuOpen by remember { mutableStateOf(false) }
  var pickerOpen by remember { mutableStateOf(false) }
  val listState = rememberLazyListState()
  val streaming = chat.messages.any { it.streaming }
  val lastMessage = chat.messages.lastOrNull()
  val hasKey = state.usableKey(chat.provider) != null

  LaunchedEffect(chat.messages.size, lastMessage?.text?.length) {
    if (chat.messages.isNotEmpty()) listState.scrollToItem(chat.messages.lastIndex)
  }

  AppScaffold(
    title = chat.title,
    onBack = nav::back,
    titleContent = {
      Box {
        Row(
          modifier = Modifier.clickable { pickerOpen = true }.padding(4.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          ProviderBadge(chat.provider, 28.dp)
          Text(chat.provider.label, maxLines = 1)
          Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Switch provider")
        }
        DropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
          Provider.entries.forEach { provider ->
            DropdownMenuItem(
              text = { Text(provider.label) },
              leadingIcon = { ProviderBadge(provider, 24.dp) },
              onClick = {
                pickerOpen = false
                store.handOff(chatId, provider)
              },
            )
          }
        }
      }
    },
    actions = {
      Box {
        IconButton(onClick = { menuOpen = true }) {
          Icon(Icons.Outlined.MoreVert, contentDescription = "More options")
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
          DropdownMenuItem(
            text = { Text("Turn into an automation") },
            onClick = {
              menuOpen = false
              nav.go(NewAutomation(chat.title))
            },
          )
          DropdownMenuItem(
            text = { Text("Compare providers") },
            onClick = {
              menuOpen = false
              nav.go(Compare(chat.messages.lastOrNull { it.role == MessageRole.USER }?.text.orEmpty()))
            },
          )
        }
      }
    },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
      if (chat.messages.isEmpty()) {
        EmptyState(
          Icons.AutoMirrored.Outlined.Chat,
          "Ask ${chat.provider.label} anything",
          "Replies here are samples. You can change provider at any time from the top of the screen.",
          Modifier.weight(1f),
        )
      } else {
        LazyColumn(
          state = listState,
          modifier = Modifier.weight(1f),
          contentPadding = PaddingValues(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          items(chat.messages, key = { it.id }) { message ->
            MessageView(
              message = message,
              isLastReply = message.id == lastMessage?.id && !message.streaming,
              isLastPrompt = message.id == chat.messages.lastOrNull { it.role == MessageRole.USER }?.id,
              onRetry = { store.retry(chatId, message.id) },
              onRegenerate = { store.regenerate(chatId) },
              onEdit = {
                editingId = message.id
                draft = message.text
              },
            )
          }
        }
      }
      HorizontalDivider()
      if (hasKey) {
        Composer(
          text = draft,
          editing = editingId != null,
          streaming = streaming,
          onTextChange = { draft = it },
          onCancelEdit = {
            editingId = null
            draft = ""
          },
          onStop = { store.stop(chatId) },
          onSend = {
            val id = editingId
            if (id != null) store.editAndResend(chatId, id, draft) else store.send(chatId, draft)
            editingId = null
            draft = ""
          },
        )
      } else {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
          Text(
            "To chat with ${chat.provider.label}, add your API key first.",
            style = MaterialTheme.typography.bodyMedium,
          )
          Button(onClick = { nav.go(AddKey(chat.provider)) }) { Text("Add ${chat.provider.label} key") }
        }
      }
    }
  }
}

@Composable
private fun MessageView(
  message: Message,
  isLastReply: Boolean,
  isLastPrompt: Boolean,
  onRetry: () -> Unit,
  onRegenerate: () -> Unit,
  onEdit: () -> Unit,
) {
  when (message.role) {
    MessageRole.HANDOFF ->
      Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        StatusPill(message.text, PillTone.NEUTRAL)
      }
    MessageRole.USER ->
      Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Surface(
          color = MaterialTheme.colorScheme.primaryContainer,
          contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
          shape = RoundedCornerShape(16.dp),
          modifier = Modifier.widthIn(max = 300.dp),
        ) {
          Text(message.text, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (message.failed) {
          TextButton(onClick = onRetry) {
            Text("Not sent. Tap to retry", color = MaterialTheme.colorScheme.error)
          }
        } else if (isLastPrompt) {
          TextButton(onClick = onEdit) {
            Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
            Text("  Edit")
          }
        }
      }
    MessageRole.ASSISTANT ->
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        message.provider?.let { provider ->
          LabelledRow {
            ProviderBadge(provider, 22.dp)
            Text(provider.label, style = MaterialTheme.typography.labelMedium)
          }
        }
        if (message.text.isEmpty() && message.streaming) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
          Text(message.text, style = MaterialTheme.typography.bodyMedium)
        }
        LabelledRow {
          if (message.stopped) StatusPill("Stopped", PillTone.NEUTRAL)
          if (message.costCents > 0) {
            Text(
              message.costCents.asDollars(),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (isLastReply) {
            TextButton(onClick = onRegenerate) {
              Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
              Text("  Regenerate")
            }
          }
        }
      }
  }
}

@Composable
private fun Composer(
  text: String,
  editing: Boolean,
  streaming: Boolean,
  onTextChange: (String) -> Unit,
  onCancelEdit: () -> Unit,
  onStop: () -> Unit,
  onSend: () -> Unit,
) {
  Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp)) {
    if (editing) {
      TextButton(onClick = onCancelEdit) { Text("Cancel editing") }
    }
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        modifier = Modifier.weight(1f),
        placeholder = { Text("Message") },
        maxLines = 5,
      )
      if (streaming) {
        FilledIconButton(onClick = onStop, modifier = Modifier.size(52.dp)) {
          Icon(Icons.Outlined.Stop, contentDescription = "Stop reply")
        }
      } else {
        FilledIconButton(onClick = onSend, enabled = text.isNotBlank(), modifier = Modifier.size(52.dp)) {
          Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send")
        }
      }
    }
  }
}

@Composable
fun CompareScreen(initialPrompt: String, state: MockState, store: MockStore, nav: AppNavigator) {
  var prompt by rememberSaveable { mutableStateOf(initialPrompt) }
  var submitted by rememberSaveable { mutableStateOf<String?>(null) }
  var answers by remember { mutableStateOf<List<CompareAnswer>?>(null) }
  val usable = Provider.entries.filter { state.usableKey(it) != null }

  LaunchedEffect(submitted) {
    val asked = submitted ?: return@LaunchedEffect
    answers = null
    delay(900)
    answers = store.compareAnswers(asked)
  }

  AppScaffold(title = "Compare providers", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        "Send one question to ${usable.joinToString(" and ") { it.label }}, then carry on with the answer you like.",
        style = MaterialTheme.typography.bodyMedium,
      )
      OutlinedTextField(
        value = prompt,
        onValueChange = { prompt = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Your question") },
        minLines = 2,
      )
      Button(
        onClick = { submitted = prompt },
        enabled = prompt.isNotBlank() && usable.size >= 2,
      ) {
        Text("Compare")
      }
      if (usable.size < 2) {
        SampleNotice("Comparing needs working keys for at least two providers. Add them in Settings.")
      }
      if (submitted != null && answers == null) {
        LabelledRow {
          CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
          Text("Asking ${usable.size} providers…", style = MaterialTheme.typography.bodyMedium)
        }
      }
      answers?.forEach { answer ->
        Card(Modifier.fillMaxWidth()) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LabelledRow {
              ProviderBadge(answer.provider, 28.dp)
              Text(answer.provider.label, style = MaterialTheme.typography.titleSmall)
            }
            Text(answer.text, style = MaterialTheme.typography.bodyMedium)
            Text(
              "${answer.costCents.asDollars()} · ${"%.1f".format(answer.seconds)} seconds",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
              onClick = { nav.replace(ChatDetail(store.newChatFromComparison(submitted.orEmpty(), answer))) }
            ) {
              Text("Continue with ${answer.provider.label}")
            }
          }
        }
      }
    }
  }
}
