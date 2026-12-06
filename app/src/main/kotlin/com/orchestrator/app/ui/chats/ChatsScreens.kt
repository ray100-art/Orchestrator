package com.orchestrator.app.ui.chats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.ApiKeys
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.ChatDetail
import com.orchestrator.app.Compare
import com.orchestrator.app.NewAutomation
import com.orchestrator.app.NewChat
import com.orchestrator.app.data.chat.ChatController
import com.orchestrator.app.data.chat.ChatMessage
import com.orchestrator.app.data.chat.ChatSummary
import com.orchestrator.app.data.chat.ChatsState
import com.orchestrator.app.data.chat.ModelsState
import com.orchestrator.app.data.chat.OpenChat
import com.orchestrator.app.data.chat.ReplyStatus
import com.orchestrator.app.data.chat.Role
import com.orchestrator.app.data.chat.UnsentMessage
import com.orchestrator.app.data.chat.replyNote
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.ProviderBadge
import kotlinx.coroutines.launch

/** Longer messages are refused by the server. */
const val MAX_MESSAGE_CHARACTERS = 32_000

@Composable
fun ChatsScreen(state: ChatsState, controller: ChatController, approvalsWaiting: Int, nav: AppNavigator) {
  val list = state.list
  val listState = rememberLazyListState()
  LaunchedEffect(Unit) { controller.loadChats() }
  val nearEnd by remember {
    derivedStateOf {
      val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
      last >= listState.layoutInfo.totalItemsCount - 5
    }
  }
  LaunchedEffect(nearEnd, list.nextCursor) { if (nearEnd && list.nextCursor != null) controller.loadMoreChats() }

  AppScaffold(
    title = "Chats",
    actions = {
      IconButton(onClick = { nav.go(Compare()) }) {
        Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = "Compare providers")
      }
      ApprovalsBell(approvalsWaiting) { nav.go(Approvals) }
    },
    floatingActionButton = {
      ExtendedFloatingActionButton(
        onClick = { nav.go(NewChat) },
        icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
        text = { Text("New chat") },
      )
    },
  ) { padding ->
    when {
      list.loading ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
          CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading chats" })
        }
      list.chats.isEmpty() && list.error != null ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), Arrangement.spacedBy(12.dp)) {
          InlineMessage(list.error.message, MessageTone.ERROR) {
            TextButton(onClick = controller::loadChats) { Text("Retry") }
          }
        }
      list.chats.isEmpty() ->
        EmptyState(
          Icons.AutoMirrored.Outlined.Chat,
          "No chats yet",
          "Start a chat with Claude, ChatGPT or Gemini, using your own API key.",
          Modifier.padding(padding),
        )
      else ->
        LazyColumn(
          state = listState,
          contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 96.dp),
        ) {
          list.error?.let { error ->
            item(key = "error") {
              InlineMessage(error.message, MessageTone.ERROR, Modifier.padding(16.dp)) {
                TextButton(onClick = controller::loadChats) { Text("Retry") }
              }
            }
          }
          items(list.chats, key = { it.id }) { chat -> ChatSummaryRow(chat) { nav.go(ChatDetail(chat.id)) } }
          if (list.loadingMore) {
            item(key = "more") {
              Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading more chats" })
              }
            }
          }
        }
    }
  }
}

@Composable
private fun ChatSummaryRow(chat: ChatSummary, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(chat.provider) },
    headlineContent = { Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text("${chat.provider.label} · ${chat.model}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
    trailingContent = { Text(shortTime(chat.updatedAt), style = MaterialTheme.typography.labelSmall) },
  )
}

/**
 * One chat, or a new one when [chatId] is null. A new chat is saved with its first message, so
 * opening and leaving doesn't fill the list with empty chats.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDetailScreen(chatId: String?, state: ChatsState, controller: ChatController, nav: AppNavigator) {
  val scope = rememberCoroutineScope()
  val summary = chatId?.let { id -> state.list.chats.firstOrNull { it.id == id } }
  val open = chatId?.let { state.open[it] } ?: OpenChat(loading = false)
  val models = state.models

  LaunchedEffect(chatId) { if (chatId != null) controller.open(chatId) }
  LaunchedEffect(Unit) { controller.loadModels() }

  // A new chat starts with the first provider that has a key.
  val firstUsable = models.usable.firstOrNull()
  var newProvider by rememberSaveable { mutableStateOf<Provider?>(null) }
  var newModel by rememberSaveable { mutableStateOf<String?>(null) }
  val provider = summary?.provider ?: newProvider ?: firstUsable?.provider
  val model = summary?.model ?: newModel ?: firstUsable?.defaultModel

  var draft by rememberSaveable(chatId) { mutableStateOf("") }
  var editingId by rememberSaveable(chatId) { mutableStateOf<String?>(null) }
  var menuOpen by remember { mutableStateOf(false) }
  var pickerOpen by remember { mutableStateOf(false) }
  var renaming by remember { mutableStateOf(false) }
  var confirmDelete by remember { mutableStateOf(false) }
  var screenError by remember { mutableStateOf<String?>(null) }
  var starting by remember { mutableStateOf(false) }
  val listState = rememberLazyListState()
  val messages = open.messages
  val itemCount = messages.size + (if (open.pending != null) 1 else 0)
  val hasKey = provider != null && models.forProvider(provider)?.hasKey != false

  // A chat that was deleted, here or on another device, closes.
  val known = chatId == null || summary != null || state.open.containsKey(chatId)
  LaunchedEffect(known, state.list.loading) { if (!known && !state.list.loading) nav.back() }
  LaunchedEffect(itemCount, messages.lastOrNull()?.text?.length) {
    if (itemCount > 0) listState.scrollToItem(itemCount - 1)
  }

  AppScaffold(
    title = summary?.title ?: "New chat",
    onBack = nav::back,
    titleContent = {
      Column {
        Text(
          summary?.title ?: "New chat",
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          style = MaterialTheme.typography.titleMedium,
        )
        if (provider != null) {
          Row(
            Modifier.clickable(enabled = !open.replying) { pickerOpen = true }.heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            ProviderBadge(provider, 20.dp)
            Text(
              "${provider.label} · ${modelName(models, provider, model)}",
              style = MaterialTheme.typography.labelMedium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Change provider or model")
          }
        }
      }
    },
    actions = {
      if (chatId != null) {
        Box {
          IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More options") }
          DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
              text = { Text("Rename") },
              onClick = {
                menuOpen = false
                renaming = true
              },
            )
            DropdownMenuItem(
              text = { Text("Compare providers") },
              onClick = {
                menuOpen = false
                nav.go(Compare(messages.lastOrNull { it.role == Role.USER }?.text.orEmpty()))
              },
            )
            DropdownMenuItem(
              text = { Text("Turn into an automation") },
              onClick = {
                menuOpen = false
                nav.go(NewAutomation(summary?.title.orEmpty()))
              },
            )
            DropdownMenuItem(
              text = { Text("Delete chat", color = MaterialTheme.colorScheme.error) },
              onClick = {
                menuOpen = false
                confirmDelete = true
              },
            )
          }
        }
      }
    },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
      val errorText = screenError ?: open.actionError?.message
      if (errorText != null) {
        InlineMessage(errorText, MessageTone.ERROR, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
          TextButton(
            onClick = {
              screenError = null
              chatId?.let(controller::dismissError)
            }
          ) {
            Text("Dismiss")
          }
        }
      }
      Box(Modifier.weight(1f)) {
        when {
          open.loading ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading messages" })
            }
          open.loadError != null && messages.isEmpty() ->
            Column(Modifier.padding(16.dp)) {
              InlineMessage(open.loadError.message, MessageTone.ERROR) {
                TextButton(onClick = { chatId?.let(controller::open) }) { Text("Retry") }
              }
            }
          itemCount == 0 ->
            EmptyState(
              Icons.AutoMirrored.Outlined.Chat,
              if (provider == null) "Start a chat" else "Ask ${provider.label} anything",
              "Replies use your own API key. You can change the provider or model from the top of the screen.",
            )
          else ->
            LazyColumn(
              state = listState,
              contentPadding = PaddingValues(16.dp),
              verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
              items(messages, key = { it.id }) { message ->
                MessageView(
                  message = message,
                  busy = open.replying,
                  onEdit = {
                    editingId = message.id
                    draft = message.text
                  },
                  onRegenerate = { chatId?.let { controller.regenerate(it, message.id) } },
                  onVersion = { step ->
                    val target = message.neighbour(step)
                    if (chatId != null && target != null) controller.showVersion(chatId, target)
                  },
                )
              }
              open.pending?.let { pending ->
                item(key = "pending-${pending.id}") {
                  PendingView(
                    pending = pending,
                    sending = open.sendingPending,
                    onRetry = { chatId?.let(controller::retryPending) },
                    onEdit = { chatId?.let(controller::discardPending)?.let { draft = it } },
                  )
                }
              }
            }
        }
      }
      HorizontalDivider()
      when {
        models.loading && provider == null ->
          Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading models" })
          }
        provider == null || !hasKey ->
          Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Text(
              if (provider == null) {
                "To start chatting, add an API key for Claude, ChatGPT or Gemini."
              } else {
                "To chat with ${provider.label}, add your API key first."
              },
              style = MaterialTheme.typography.bodyMedium,
            )
            models.error?.let {
              Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Button(onClick = { nav.go(ApiKeys) }) { Text("Add an API key") }
              if (models.error != null) TextButton(onClick = { controller.loadModels(force = true) }) { Text("Retry") }
            }
          }
        else ->
          Composer(
            text = draft,
            editing = editingId != null,
            replying = open.replying || starting,
            onTextChange = { draft = it.take(MAX_MESSAGE_CHARACTERS) },
            onCancelEdit = {
              editingId = null
              draft = ""
            },
            onStop = { chatId?.let(controller::stop) },
            onSend = {
              val text = draft
              val editing = editingId
              screenError = null
              if (chatId == null) {
                if (model != null) {
                  starting = true
                  scope.launch {
                    controller
                      .startChat(provider, model, text)
                      .onSuccess { id ->
                        draft = ""
                        nav.replace(ChatDetail(id))
                      }
                      .onFailure { screenError = it.message }
                    starting = false
                  }
                }
              } else {
                if (editing != null) controller.edit(chatId, editing, text) else controller.send(chatId, text)
                editingId = null
                draft = ""
              }
            },
          )
      }
    }
  }

  if (pickerOpen) {
    ModalBottomSheet(onDismissRequest = { pickerOpen = false }) {
      ModelPicker(models, provider, model, onRetry = { controller.loadModels(force = true) }) { pickedProvider, pickedModel ->
        pickerOpen = false
        if (chatId == null) {
          newProvider = pickedProvider
          newModel = pickedModel
        } else {
          scope.launch { screenError = controller.changeModel(chatId, pickedProvider, pickedModel) }
        }
      }
    }
  }

  if (renaming && chatId != null) {
    RenameDialog(
      current = summary?.title.orEmpty(),
      onDismiss = { renaming = false },
      onRename = { title ->
        renaming = false
        scope.launch { screenError = controller.rename(chatId, title) }
      },
    )
  }

  if (confirmDelete && chatId != null) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text("Delete this chat?") },
      text = { Text("The chat and all its messages will be deleted. This can't be undone.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = false
            scope.launch {
              // Once deleted, the chat leaves the state and this screen closes itself.
              screenError = controller.delete(chatId)
            }
          }
        ) {
          Text("Delete", color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
  var title by rememberSaveable { mutableStateOf(current) }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Rename chat") },
    text = {
      OutlinedTextField(
        value = title,
        onValueChange = { title = it.take(MAX_TITLE_CHARACTERS) },
        singleLine = true,
        label = { Text("Name") },
        supportingText = { Text("${title.length} / $MAX_TITLE_CHARACTERS") },
      )
    },
    confirmButton = { TextButton(onClick = { onRename(title) }, enabled = title.isNotBlank()) { Text("Save") } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
  )
}

private const val MAX_TITLE_CHARACTERS = 200

@Composable
private fun ModelPicker(
  models: ModelsState,
  provider: Provider?,
  model: String?,
  onRetry: () -> Unit,
  onPick: (Provider, String) -> Unit,
) {
  LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 16.dp)) {
    item { Text("Provider and model", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp)) }
    if (models.loading) {
      item {
        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
          CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading models" })
        }
      }
    }
    models.error?.let { error ->
      item {
        InlineMessage(error.message, MessageTone.ERROR, Modifier.padding(16.dp)) { TextButton(onClick = onRetry) { Text("Retry") } }
      }
    }
    models.providers.filter { it.hasKey }.forEach { group ->
      item(key = group.provider.name) {
        LabelledRow(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)) {
          ProviderBadge(group.provider, 24.dp)
          Text(group.provider.label, style = MaterialTheme.typography.titleSmall)
        }
      }
      group.problem?.let { problem ->
        item(key = "${group.provider.name}-problem") {
          Text(problem, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
        }
      }
      items(group.models, key = { "${group.provider.name}/${it.id}" }) { option ->
        val selected = group.provider == provider && option.id == model
        ListItem(
          modifier = Modifier.clickable { onPick(group.provider, option.id) },
          headlineContent = { Text(option.name) },
          supportingContent = {
            Text(
              if (option.id == group.defaultModel) "${option.id} · Recommended" else option.id,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          },
          trailingContent = { if (selected) Text("Selected", color = MaterialTheme.colorScheme.primary) },
        )
      }
    }
    if (!models.loading && models.usable.isEmpty() && models.error == null) {
      item { Text("No provider has a working API key yet. Add one in Settings.", modifier = Modifier.padding(16.dp)) }
    }
  }
}

private fun modelName(models: ModelsState, provider: Provider, model: String?): String =
  models.forProvider(provider)?.models?.firstOrNull { it.id == model }?.name ?: model ?: "Choose a model"

@Composable
private fun MessageView(
  message: ChatMessage,
  busy: Boolean,
  onEdit: () -> Unit,
  onRegenerate: () -> Unit,
  onVersion: (Int) -> Unit,
) {
  @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
  when (message.role) {
    Role.USER ->
      Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        UserBubble(message.text)
        LabelledRow {
          VersionArrows(message, busy, onVersion)
          IconButton(onClick = onEdit, enabled = !busy) {
            Icon(Icons.Outlined.Edit, contentDescription = "Edit message", modifier = Modifier.size(20.dp))
          }
        }
      }
    Role.ASSISTANT ->
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        message.provider?.let { provider ->
          LabelledRow {
            ProviderBadge(provider, 22.dp)
            Text(
              listOfNotNull(provider.label, message.model).joinToString(" · "),
              style = MaterialTheme.typography.labelMedium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        if (message.text.isEmpty() && message.status == ReplyStatus.STREAMING) {
          CircularProgressIndicator(
            Modifier.size(18.dp).semantics { contentDescription = "Writing a reply" },
            strokeWidth = 2.dp,
          )
        } else if (message.text.isNotEmpty()) {
          SelectionContainer { MarkdownText(message.text) }
        }
        replyNote(message, message.provider?.label ?: "The provider")?.let { note ->
          Text(
            note,
            style = MaterialTheme.typography.bodySmall,
            color =
              if (message.status == ReplyStatus.FAILED) {
                MaterialTheme.colorScheme.error
              } else {
                MaterialTheme.colorScheme.onSurfaceVariant
              },
          )
        }
        if (message.status != ReplyStatus.STREAMING) {
          LabelledRow {
            if (message.text.isNotEmpty()) {
              IconButton(onClick = { clipboard.setText(AnnotatedString(message.text)) }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy reply", modifier = Modifier.size(20.dp))
              }
            }
            IconButton(onClick = onRegenerate, enabled = !busy) {
              Icon(Icons.Outlined.Refresh, contentDescription = "Regenerate reply", modifier = Modifier.size(20.dp))
            }
            VersionArrows(message, busy, onVersion)
          }
        }
      }
  }
}

@Composable
private fun UserBubble(text: String) {
  Surface(
    color = MaterialTheme.colorScheme.primaryContainer,
    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier.widthIn(max = 320.dp),
  ) {
    SelectionContainer { Text(text, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
  }
}

@Composable
private fun VersionArrows(message: ChatMessage, busy: Boolean, onVersion: (Int) -> Unit) {
  if (message.versionCount < 2) return
  Row(verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClick = { onVersion(-1) }, enabled = !busy && message.version > 1) {
      Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "Previous version")
    }
    Text(
      "${message.version} / ${message.versionCount}",
      style = MaterialTheme.typography.labelMedium,
      modifier = Modifier.semantics { contentDescription = "Version ${message.version} of ${message.versionCount}" },
    )
    IconButton(onClick = { onVersion(1) }, enabled = !busy && message.version < message.versionCount) {
      Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = "Next version")
    }
  }
}

@Composable
private fun PendingView(pending: UnsentMessage, sending: Boolean, onRetry: () -> Unit, onEdit: () -> Unit) {
  Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
    UserBubble(pending.text)
    if (sending) {
      Text("Sending…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
      Text(
        pending.error.message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(top = 4.dp),
      )
      Row {
        TextButton(onClick = onEdit) { Text("Edit") }
        if (pending.error.canRetry) TextButton(onClick = onRetry) { Text("Retry") }
      }
    }
  }
}

@Composable
private fun Composer(
  text: String,
  editing: Boolean,
  replying: Boolean,
  onTextChange: (String) -> Unit,
  onCancelEdit: () -> Unit,
  onStop: () -> Unit,
  onSend: () -> Unit,
) {
  Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp)) {
    if (editing) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          "Editing sends a new version. The original is kept.",
          style = MaterialTheme.typography.labelMedium,
          modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        TextButton(onClick = onCancelEdit) { Text("Cancel") }
      }
    }
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        modifier = Modifier.weight(1f),
        placeholder = { Text("Message") },
        maxLines = 6,
        supportingText =
          if (text.length > MAX_MESSAGE_CHARACTERS - 2_000) {
            { Text("${text.length} / $MAX_MESSAGE_CHARACTERS characters") }
          } else {
            null
          },
      )
      if (replying) {
        FilledIconButton(onClick = onStop, modifier = Modifier.size(52.dp)) {
          Icon(Icons.Outlined.Stop, contentDescription = "Stop reply")
        }
      } else {
        FilledIconButton(onClick = onSend, enabled = text.isNotBlank(), modifier = Modifier.size(52.dp)) {
          Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = if (editing) "Send edited message" else "Send")
        }
      }
    }
  }
}
