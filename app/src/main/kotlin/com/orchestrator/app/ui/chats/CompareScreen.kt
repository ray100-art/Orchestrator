package com.orchestrator.app.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.orchestrator.app.ApiKeys
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.ChatDetail
import com.orchestrator.app.data.chat.ChatController
import com.orchestrator.app.data.chat.ChatsState
import com.orchestrator.app.data.chat.ReplyStatus
import com.orchestrator.app.data.chat.replyNote
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.ProviderBadge
import kotlinx.coroutines.launch

/**
 * Sends one question to several providers at once. Each answer is saved as its own chat; picking
 * one to carry on with deletes the others, and leaving keeps them all.
 */
@Composable
fun CompareScreen(initialPrompt: String, state: ChatsState, controller: ChatController, nav: AppNavigator) {
  val scope = rememberCoroutineScope()
  val models = state.models
  val usable = models.usable.map { it.provider }
  var prompt by rememberSaveable { mutableStateOf(initialPrompt) }
  var chosen by rememberSaveable { mutableStateOf<List<Provider>?>(null) }
  val selected = chosen ?: usable
  val compare = state.compare

  LaunchedEffect(Unit) { controller.loadModels() }

  AppScaffold(
    title = "Compare providers",
    onBack = {
      controller.clearComparison()
      nav.back()
    },
  ) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        "Ask several providers the same question, then carry on with the answer you like. " +
          "Each provider charges your own key.",
        style = MaterialTheme.typography.bodyMedium,
      )
      when {
        models.loading ->
          CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Loading providers" })
        models.error != null ->
          InlineMessage(models.error.message, MessageTone.ERROR) {
            TextButton(onClick = { controller.loadModels(force = true) }) { Text("Retry") }
          }
        usable.size < 2 ->
          InlineMessage(
            "Comparing needs working API keys for at least two providers.",
            MessageTone.INFO,
          ) {
            TextButton(onClick = { nav.go(ApiKeys) }) { Text("Add keys") }
          }
        else ->
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            usable.forEach { provider ->
              val on = provider in selected
              FilterChip(
                selected = on,
                onClick = { chosen = if (on) selected - provider else selected + provider },
                enabled = compare?.running != true,
                label = { Text(provider.label) },
                leadingIcon = { if (on) Icon(Icons.Outlined.Check, contentDescription = null, Modifier.size(18.dp)) },
              )
            }
          }
      }
      OutlinedTextField(
        value = prompt,
        onValueChange = { prompt = it.take(MAX_MESSAGE_CHARACTERS) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Your question") },
        minLines = 2,
        enabled = compare?.running != true,
      )
      if (compare?.running == true) {
        OutlinedButton(onClick = controller::stopCompare, modifier = Modifier.fillMaxWidth()) { Text("Stop all") }
      } else {
        Button(
          onClick = { controller.compare(prompt, selected) },
          enabled = prompt.isNotBlank() && selected.size >= 2,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(if (selected.size >= 2) "Ask ${selected.size} providers" else "Pick at least two providers")
        }
      }
      compare?.answers.orEmpty().forEach { answer ->
        Card(Modifier.fillMaxWidth()) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LabelledRow {
              ProviderBadge(answer.provider, 28.dp)
              Text(
                listOfNotNull(answer.provider.label, answer.reply?.model).joinToString(" · "),
                style = MaterialTheme.typography.titleSmall,
              )
            }
            val reply = answer.reply
            when {
              answer.error != null -> Text(answer.error.message, color = MaterialTheme.colorScheme.error)
              reply == null || (reply.text.isEmpty() && reply.status == ReplyStatus.STREAMING) ->
                CircularProgressIndicator(
                  Modifier.size(18.dp).semantics { contentDescription = "Waiting for ${answer.provider.label}" },
                  strokeWidth = 2.dp,
                )
              else -> SelectionContainer { MarkdownText(reply.text) }
            }
            reply?.let { message ->
              replyNote(message, answer.provider.label)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
            }
            if (answer.done && answer.chatId != null && answer.error == null && compare?.running == false) {
              OutlinedButton(
                onClick = {
                  scope.launch { controller.keepComparison(answer.provider)?.let { nav.replace(ChatDetail(it)) } }
                }
              ) {
                Text("Continue with ${answer.provider.label}")
              }
            }
          }
        }
      }
      if (compare != null && !compare.running) {
        Text(
          "Continuing with one answer deletes the other comparison chats. Leaving keeps them all in Chats.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
