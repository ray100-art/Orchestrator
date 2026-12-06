package com.orchestrator.app.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.data.mock.Chat
import com.orchestrator.app.data.mock.MessageRole
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.ui.chats.MarkdownText
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.MissingItem
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SampleNotice

@Composable
fun ImportedChatRow(chat: Chat, snippet: String? = null, onClick: () -> Unit) {
  val preview = snippet ?: chat.messages.lastOrNull { it.role != MessageRole.HANDOFF }?.text.orEmpty()
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(chat.provider) },
    headlineContent = { Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = { Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis) },
    trailingContent = { Text(chat.updated, style = MaterialTheme.typography.labelSmall) },
  )
}

/** An imported chat, read-only: it happened in another app. */
@Composable
fun ImportedChatScreen(chatId: String, state: MockState, nav: AppNavigator) {
  val chat = state.chat(chatId)
  if (chat == null) {
    MissingItem("Chat", nav::back)
    return
  }
  AppScaffold(title = chat.title, onBack = nav::back) { padding ->
    LazyColumn(
      Modifier.fillMaxSize().padding(padding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        SampleNotice("Imported from ${chat.importedFrom?.label ?: chat.provider.label}. Imported chats can be read and searched here.")
      }
      items(chat.messages, key = { it.id }) { message ->
        if (message.role == MessageRole.USER) {
          Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Surface(
              color = MaterialTheme.colorScheme.primaryContainer,
              contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
              shape = RoundedCornerShape(16.dp),
              modifier = Modifier.widthIn(max = 320.dp),
            ) {
              SelectionContainer { Text(message.text, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
            }
          }
        } else {
          SelectionContainer { MarkdownText(message.text) }
        }
      }
    }
  }
}
