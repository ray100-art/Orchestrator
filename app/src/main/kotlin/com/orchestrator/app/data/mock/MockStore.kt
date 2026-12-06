package com.orchestrator.app.data.mock

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val WORD_DELAY_MS = 45L
private const val KEY_CHECK_DELAY_MS = 900L
private const val MIN_KEY_LENGTH = 12

/**
 * Stands in for the backend while the interface is designed. Everything is in memory and simulated:
 * nothing here uses the network, and a typed API key is reduced to its last four characters at once.
 */
class MockStore(private val scope: CoroutineScope) {
  private val _state = MutableStateFlow(sampleState())
  val state: StateFlow<MockState> = _state

  private val replyJobs = mutableMapOf<String, Job>()
  private var nextId = 0

  private fun newId(prefix: String) = "$prefix-new-${nextId++}"

  fun setOffline(offline: Boolean) = _state.update { it.copy(offline = offline) }

  /** Back to first-launch data, for signing out or deleting the account. */
  fun reset() {
    replyJobs.values.forEach { it.cancel() }
    replyJobs.clear()
    _state.value = sampleState()
  }

  // Chats

  fun newChat(provider: Provider): String {
    val chat = Chat(newId("chat"), "New chat", provider, "Now", emptyList())
    _state.update { it.copy(chats = listOf(chat) + it.chats) }
    return chat.id
  }

  fun newChatFromComparison(prompt: String, answer: CompareAnswer): String {
    val chat =
      Chat(
        newId("chat"),
        prompt.take(40),
        answer.provider,
        "Now",
        listOf(
          Message(newId("m"), MessageRole.USER, prompt),
          Message(newId("m"), MessageRole.ASSISTANT, answer.text, answer.provider, answer.costCents),
        ),
      )
    _state.update { it.copy(chats = listOf(chat) + it.chats) }
    return chat.id
  }

  fun send(chatId: String, text: String) {
    val prompt = text.trim()
    if (prompt.isEmpty()) return
    val message = Message(newId("m"), MessageRole.USER, prompt, failed = _state.value.offline)
    updateChat(chatId) { chat ->
      chat.copy(
        title = if (chat.messages.isEmpty()) prompt.take(40) else chat.title,
        updated = "Now",
        messages = chat.messages + message,
      )
    }
    if (!message.failed) startReply(chatId, prompt)
  }

  fun retry(chatId: String, messageId: String) {
    if (_state.value.offline) return
    val message = _state.value.chat(chatId)?.messages?.firstOrNull { it.id == messageId } ?: return
    updateMessage(chatId, messageId) { it.copy(failed = false) }
    startReply(chatId, message.text)
  }

  fun stop(chatId: String) {
    replyJobs.remove(chatId)?.cancel()
    updateChat(chatId) { chat ->
      chat.copy(
        messages = chat.messages.map { if (it.streaming) it.copy(streaming = false, stopped = true) else it }
      )
    }
  }

  fun regenerate(chatId: String) {
    val chat = _state.value.chat(chatId) ?: return
    if (_state.value.offline || chat.messages.any { it.streaming }) return
    val prompt = chat.messages.lastOrNull { it.role == MessageRole.USER }?.text ?: return
    updateChat(chatId) { current ->
      val last = current.messages.lastOrNull()
      current.copy(
        messages = if (last?.role == MessageRole.ASSISTANT) current.messages.dropLast(1) else current.messages
      )
    }
    startReply(chatId, prompt)
  }

  /** Replaces a sent message, removes everything after it, and asks again. */
  fun editAndResend(chatId: String, messageId: String, text: String) {
    val prompt = text.trim()
    if (prompt.isEmpty() || _state.value.offline) return
    stop(chatId)
    updateChat(chatId) { chat ->
      val index = chat.messages.indexOfFirst { it.id == messageId }
      if (index < 0) {
        chat
      } else {
        chat.copy(messages = chat.messages.take(index) + chat.messages[index].copy(text = prompt, failed = false))
      }
    }
    startReply(chatId, prompt)
  }

  fun handOff(chatId: String, provider: Provider) {
    val chat = _state.value.chat(chatId) ?: return
    if (chat.provider == provider) return
    stop(chatId)
    updateChat(chatId) {
      it.copy(
        provider = provider,
        messages = it.messages + Message(newId("m"), MessageRole.HANDOFF, "Continued with ${provider.label}"),
      )
    }
  }

  private fun startReply(chatId: String, prompt: String) {
    val chat = _state.value.chat(chatId) ?: return
    val provider = chat.provider
    val replyId = newId("m")
    val words = sampleReply(provider, prompt).split(" ")
    updateChat(chatId) {
      it.copy(messages = it.messages + Message(replyId, MessageRole.ASSISTANT, "", provider, streaming = true))
    }
    replyJobs[chatId]?.cancel()
    replyJobs[chatId] =
      scope.launch {
        words.forEachIndexed { index, word ->
          delay(WORD_DELAY_MS)
          updateMessage(chatId, replyId) { message ->
            message.copy(text = if (index == 0) word else "${message.text} $word")
          }
        }
        updateMessage(chatId, replyId) { it.copy(streaming = false, costCents = 2) }
        addSpend(provider, 2)
        replyJobs.remove(chatId)
      }
  }

  private fun updateChat(chatId: String, change: (Chat) -> Chat) =
    _state.update { state -> state.copy(chats = state.chats.map { if (it.id == chatId) change(it) else it }) }

  private fun updateMessage(chatId: String, messageId: String, change: (Message) -> Message) =
    updateChat(chatId) { chat ->
      chat.copy(messages = chat.messages.map { if (it.id == messageId) change(it) else it })
    }

  private fun addSpend(provider: Provider, cents: Int) =
    _state.update { state ->
      state.copy(
        spentByProviderCents =
          state.spentByProviderCents + (provider to (state.spentByProviderCents[provider] ?: 0) + cents)
      )
    }

  // Comparing

  fun compareAnswers(prompt: String): List<CompareAnswer> =
    Provider.entries
      .filter { _state.value.usableKey(it) != null }
      .mapIndexed { index, provider ->
        CompareAnswer(provider, sampleReply(provider, prompt), 2 + index, 1.4f + index * 0.6f)
      }

  // Automations

  fun setAutomationEnabled(id: String, enabled: Boolean) = updateAutomation(id) { it.copy(enabled = enabled) }

  fun runAutomationNow(id: String) {
    val failed = _state.value.offline
    val result =
      if (failed) AutomationRun("Now", "Couldn't start: you're offline", false)
      else AutomationRun("Now", "Finished, 1¢", true)
    updateAutomation(id) { automation ->
      automation.copy(
        history = listOf(result) + automation.history,
        lastRun = if (failed) automation.lastRun else "Just now",
      )
    }
  }

  fun draftAutomation(request: String): Automation {
    val text = request.trim()
    val daily = text.contains("day", ignoreCase = true) || text.contains("morning", ignoreCase = true)
    val trigger = if (daily) "Every day at 8:00" else "Every Monday at 9:00"
    return Automation(
      id = "draft",
      name = text.take(40).ifEmpty { "New automation" },
      trigger = trigger,
      enabled = false,
      lastRun = "Never",
      steps =
        listOf(
          AutomationStep(trigger, StepKind.TRIGGER),
          AutomationStep("Gather what the request needs", StepKind.TOOL),
          AutomationStep("Write the result", StepKind.AI),
          AutomationStep("Ask you before anything goes out", StepKind.APPROVAL),
        ),
      history = emptyList(),
    )
  }

  fun saveAutomation(draft: Automation): String {
    val automation = draft.copy(id = newId("auto"), enabled = true)
    _state.update { it.copy(automations = listOf(automation) + it.automations) }
    return automation.id
  }

  private fun updateAutomation(id: String, change: (Automation) -> Automation) =
    _state.update { state ->
      state.copy(automations = state.automations.map { if (it.id == id) change(it) else it })
    }

  // API keys

  /** Lets the sample chat screens see which providers really have keys. */
  fun setKeys(keys: List<ProviderKey>) = _state.update { it.copy(keys = keys) }

  /**
   * Follows the real endpoint's rules. A rejected key isn't saved, and a key the provider gives no
   * clear answer on is saved as unchecked. Type "bad" or "unclear" in a key to see those outcomes.
   */
  suspend fun saveKey(provider: Provider, key: String): SaveKeyResult {
    val trimmed = key.trim()
    if (trimmed.length < MIN_KEY_LENGTH) {
      return SaveKeyResult.Rejected("That looks too short to be an API key. Check that you copied all of it.")
    }
    delay(KEY_CHECK_DELAY_MS)
    if (_state.value.offline) {
      return SaveKeyResult.Failed("You're offline, so the key couldn't be checked. It hasn't been saved.")
    }
    if (trimmed.contains("bad", ignoreCase = true)) {
      return SaveKeyResult.Rejected("${provider.label} rejected this key, so it wasn't saved.")
    }
    val status = if (trimmed.contains("unclear", ignoreCase = true)) KeyStatus.UNCHECKED else KeyStatus.VALID
    val saved =
      ProviderKey(
        provider,
        trimmed.takeLast(4),
        status,
        if (status == KeyStatus.VALID) "Checked just now" else "${provider.label} didn't give a clear answer",
      )
    _state.update { state -> state.copy(keys = state.keys.filterNot { it.provider == provider } + saved) }
    return SaveKeyResult.Saved(status)
  }

  suspend fun recheckKey(provider: Provider): SaveKeyResult {
    delay(KEY_CHECK_DELAY_MS)
    if (_state.value.offline) return SaveKeyResult.Failed("You're offline, so the key couldn't be checked.")
    _state.update { state ->
      state.copy(
        keys =
          state.keys.map {
            if (it.provider == provider) it.copy(status = KeyStatus.VALID, checked = "Checked just now") else it
          }
      )
    }
    return SaveKeyResult.Saved(KeyStatus.VALID)
  }

  fun deleteKey(provider: Provider) =
    _state.update { state -> state.copy(keys = state.keys.filterNot { it.provider == provider }) }

  // Budget

  fun setMonthlyLimit(cents: Int) = _state.update { it.copy(monthlyLimitCents = cents) }
}

private fun sampleReply(provider: Provider, prompt: String): String {
  val topic = prompt.trim().take(60)
  return when (provider) {
    Provider.CLAUDE ->
      "This is a sample answer, not from Claude. On “$topic”, the real app would stream the reply here word by word, with the option to stop it at any point."
    Provider.CHATGPT ->
      "This is a sample answer, not from ChatGPT. Once chat is connected, your question about “$topic” would go to ChatGPT using your own API key."
    Provider.GEMINI ->
      "This is a sample answer, not from Gemini. In the finished app, Gemini would reply to “$topic” here, and the cost would appear underneath."
  }
}
