package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.mock.Provider
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatListState(
  val chats: List<ChatSummary> = emptyList(),
  /** True until the first page has loaded or failed. */
  val loading: Boolean = true,
  val loadingMore: Boolean = false,
  val nextCursor: String? = null,
  val error: ChatError? = null,
)

/** A message that didn't reach the server, kept so it can be sent again with the same ID. */
data class UnsentMessage(
  val id: String,
  val text: String,
  /** Set when this was an edit of an earlier message. */
  val editOf: String?,
  val error: ChatError,
)

data class OpenChat(
  val messages: List<ChatMessage> = emptyList(),
  val loading: Boolean = true,
  val loadError: ChatError? = null,
  /** Why the last action failed, such as switching version. Cleared by the next action. */
  val actionError: ChatError? = null,
  /** True from sending until the reply ends. */
  val replying: Boolean = false,
  /** Shown as a pending bubble while sending, and with Retry if it didn't arrive. */
  val pending: UnsentMessage? = null,
  val sendingPending: Boolean = false,
)

data class ModelsState(
  val providers: List<ProviderModels> = emptyList(),
  val loading: Boolean = false,
  val error: ChatError? = null,
) {
  fun forProvider(provider: Provider): ProviderModels? = providers.firstOrNull { it.provider == provider }

  val usable: List<ProviderModels>
    get() = providers.filter { it.hasKey && it.defaultModel != null }
}

data class CompareAnswer(
  val provider: Provider,
  val chatId: String? = null,
  val reply: ChatMessage? = null,
  val error: ChatError? = null,
  val done: Boolean = false,
)

data class CompareState(
  val prompt: String,
  val answers: List<CompareAnswer>,
) {
  val running: Boolean
    get() = answers.any { !it.done }
}

data class ChatsState(
  val list: ChatListState = ChatListState(),
  val open: Map<String, OpenChat> = emptyMap(),
  val models: ModelsState = ModelsState(),
  val compare: CompareState? = null,
  /** Chats opened from elsewhere, such as imported chats found in the Library. */
  val elsewhere: Map<String, ChatSummary> = emptyMap(),
) {
  fun summary(chatId: String): ChatSummary? = list.chats.firstOrNull { it.id == chatId } ?: elsewhere[chatId]
}

/**
 * The chats list, open chats, model choices and comparisons, backed by the server.
 *
 * Replies stream into [state] as they arrive, and carry on on the server if the connection drops.
 * Stopping a reply asks the server to stop it, keeping the text so far. A message that may not
 * have arrived keeps its ID, so sending it again can't save it twice.
 */
class ChatController(
  private val gateway: () -> ChatGateway,
  private val scope: CoroutineScope,
  private val onSessionEnded: () -> Unit = {},
  private val newId: () -> String = { UUID.randomUUID().toString() },
  private val stopSettleMillis: Long = 800,
) {
  private val _state = MutableStateFlow(ChatsState())
  val state: StateFlow<ChatsState> = _state

  private val replyJobs = mutableMapOf<String, Job>()
  private val compareJobs = mutableListOf<Job>()

  /** Forgets everything, for signing out. */
  fun reset() {
    replyJobs.values.forEach { it.cancel() }
    replyJobs.clear()
    compareJobs.forEach { it.cancel() }
    compareJobs.clear()
    _state.value = ChatsState()
  }

  // ----- The list -----

  fun loadChats() {
    scope.launch {
      updateList { it.copy(loading = it.chats.isEmpty(), error = null) }
      when (val result = gateway().listChats()) {
        is ChatResult.Ok ->
          updateList { ChatListState(result.value.chats, loading = false, nextCursor = result.value.nextCursor) }
        is ChatResult.Failed -> {
          if (ended(result.failure)) return@launch
          updateList { it.copy(loading = false, error = result.failure.error) }
        }
      }
    }
  }

  fun loadMoreChats() {
    val list = _state.value.list
    val cursor = list.nextCursor ?: return
    if (list.loadingMore) return
    scope.launch {
      updateList { it.copy(loadingMore = true) }
      when (val result = gateway().listChats(cursor)) {
        is ChatResult.Ok ->
          updateList { current ->
            val known = current.chats.map { it.id }.toSet()
            current.copy(
              chats = current.chats + result.value.chats.filterNot { it.id in known },
              nextCursor = result.value.nextCursor,
              loadingMore = false,
            )
          }
        is ChatResult.Failed -> {
          if (ended(result.failure)) return@launch
          updateList { it.copy(loadingMore = false, error = result.failure.error) }
        }
      }
    }
  }

  fun chat(chatId: String): ChatSummary? = _state.value.summary(chatId)

  /** Keeps the details of a chat that isn't in the Chats list, so it can be opened. */
  fun remember(summary: ChatSummary) {
    if (_state.value.list.chats.none { it.id == summary.id }) {
      _state.update { it.copy(elsewhere = it.elsewhere + (summary.id to summary)) }
    }
  }

  /** Returns a message to show, or null when renamed. */
  suspend fun rename(chatId: String, title: String): String? =
    when (val result = gateway().renameChat(chatId, title.trim())) {
      is ChatResult.Ok -> {
        replaceSummary(result.value)
        null
      }
      is ChatResult.Failed -> if (ended(result.failure)) null else result.failure.error.message
    }

  /** Returns a message to show, or null when deleted. */
  suspend fun delete(chatId: String): String? {
    replyJobs.remove(chatId)?.cancel()
    return when (val result = gateway().deleteChat(chatId)) {
      is ChatResult.Ok -> {
        forget(chatId)
        null
      }
      is ChatResult.Failed ->
        when {
          ended(result.failure) -> null
          result.failure.code == "chat_not_found" -> {
            forget(chatId)
            null
          }
          else -> result.failure.error.message
        }
    }
  }

  /** Returns a message to show, or null when changed. */
  suspend fun changeModel(chatId: String, provider: Provider, model: String): String? =
    when (val result = gateway().changeModel(chatId, provider, model)) {
      is ChatResult.Ok -> {
        replaceSummary(result.value)
        null
      }
      is ChatResult.Failed -> if (ended(result.failure)) null else result.failure.error.message
    }

  // ----- Models -----

  fun loadModels(force: Boolean = false) {
    val current = _state.value.models
    if (current.loading || (!force && current.providers.isNotEmpty())) return
    scope.launch {
      _state.update { it.copy(models = it.models.copy(loading = true, error = null)) }
      when (val result = gateway().models()) {
        is ChatResult.Ok -> _state.update { it.copy(models = ModelsState(result.value)) }
        is ChatResult.Failed -> {
          if (ended(result.failure)) return@launch
          _state.update { it.copy(models = it.models.copy(loading = false, error = result.failure.error)) }
        }
      }
    }
  }

  // ----- One chat -----

  fun open(chatId: String) {
    if (chatId in replyJobs) return
    scope.launch { reload(chatId) }
  }

  /**
   * Creates a chat and sends its first message. Returns the new chat's ID, or an error to show.
   * Creating first means a failed send still leaves the chat, with its message ready to retry.
   */
  suspend fun startChat(provider: Provider, model: String, text: String): Result<String> =
    when (val result = gateway().createChat(provider, model)) {
      is ChatResult.Ok -> {
        val chat = result.value
        updateList { it.copy(chats = listOf(chat) + it.chats.filterNot { old -> old.id == chat.id }) }
        _state.update { it.copy(open = it.open + (chat.id to OpenChat(loading = false))) }
        send(chat.id, text)
        Result.success(chat.id)
      }
      is ChatResult.Failed -> {
        ended(result.failure)
        Result.failure(ChatException(result.failure.error))
      }
    }

  fun send(chatId: String, text: String) {
    val prompt = text.trim()
    if (prompt.isEmpty() || chatId in replyJobs) return
    deliver(chatId, UnsentMessage(newId(), prompt, editOf = null, error = ChatError.forCode(null)))
  }

  fun edit(chatId: String, messageId: String, text: String) {
    val prompt = text.trim()
    if (prompt.isEmpty() || chatId in replyJobs) return
    deliver(chatId, UnsentMessage(newId(), prompt, editOf = messageId, error = ChatError.forCode(null)))
  }

  /** Sends the unsent message again, with the same ID. */
  fun retryPending(chatId: String) {
    val pending = openChat(chatId)?.pending ?: return
    if (chatId in replyJobs) return
    deliver(chatId, pending)
  }

  /** Removes the unsent message and returns its text, to put back in the composer. */
  fun discardPending(chatId: String): String? {
    val pending = openChat(chatId)?.pending ?: return null
    updateOpen(chatId) { it.copy(pending = null) }
    return pending.text
  }

  fun regenerate(chatId: String, replyId: String) {
    if (chatId in replyJobs) return
    stream(chatId, gateway().regenerate(chatId, replyId), pending = null)
  }

  /** Stops the reply being written. The server keeps the text so far, marked as stopped. */
  fun stop(chatId: String) {
    val open = openChat(chatId) ?: return
    val replyId = open.messages.lastOrNull { it.status == ReplyStatus.STREAMING }?.id
    // Closing the connection alone doesn't stop the reply: it carries on at the server.
    replyJobs.remove(chatId)?.cancel()
    updateOpen(chatId) { current ->
      current.copy(
        replying = false,
        sendingPending = false,
        messages =
          current.messages.map { if (it.status == ReplyStatus.STREAMING) it.copy(status = ReplyStatus.STOPPED) else it },
      )
    }
    scope.launch {
      if (replyId != null) {
        stopOnServer(chatId, replyId)
      } else {
        // Stopped before the reply was announced. If it started anyway, stop it now.
        delay(stopSettleMillis)
        val result = gateway().messages(chatId)
        if (result is ChatResult.Ok) {
          updateOpen(chatId) { it.copy(messages = result.value, pending = null) }
          result.value.lastOrNull { it.status == ReplyStatus.STREAMING }?.let { stopOnServer(chatId, it.id) }
        }
      }
    }
  }

  private suspend fun stopOnServer(chatId: String, replyId: String) {
    when (val result = gateway().stop(chatId, replyId)) {
      is ChatResult.Ok -> {
        updateOpen(chatId) { open -> open.copy(messages = open.messages.map { if (it.id == replyId) result.value else it }) }
        touch(chatId)
      }
      is ChatResult.Failed -> {
        if (ended(result.failure)) return
        updateOpen(chatId) {
          it.copy(actionError = ChatError("Couldn't reach the server to stop the reply, so it may carry on.", canRetry = true))
        }
        settle(chatId)
      }
    }
  }

  fun showVersion(chatId: String, messageId: String) {
    if (chatId in replyJobs) return
    scope.launch {
      updateOpen(chatId) { it.copy(actionError = null) }
      when (val result = gateway().showVersion(chatId, messageId)) {
        is ChatResult.Ok -> updateOpen(chatId) { it.copy(messages = result.value) }
        is ChatResult.Failed -> {
          if (ended(result.failure)) return@launch
          updateOpen(chatId) { it.copy(actionError = result.failure.error) }
        }
      }
    }
  }

  fun dismissError(chatId: String) = updateOpen(chatId) { it.copy(actionError = null) }

  private fun deliver(chatId: String, message: UnsentMessage) {
    val flow =
      if (message.editOf == null) {
        gateway().send(chatId, message.text, message.id)
      } else {
        gateway().edit(chatId, message.editOf, message.text, message.id)
      }
    stream(chatId, flow, pending = message)
  }

  /** Follows a reply again from event number [after], after waiting longer on each [attempt]. */
  private fun resume(chatId: String, replyId: String, after: Int, attempt: Int) {
    val events = flow {
      if (attempt > 0) delay(stopSettleMillis * (1L shl (attempt - 1)))
      emitAll(gateway().follow(chatId, replyId, after))
    }
    stream(chatId, events, pending = null, after = after, attempt = attempt)
  }

  private fun stream(
    chatId: String,
    events: Flow<ReplyEvent>,
    pending: UnsentMessage?,
    after: Int = 0,
    attempt: Int = 0,
  ) {
    updateOpen(chatId) {
      it.copy(replying = true, actionError = null, pending = pending, sendingPending = pending != null)
    }
    // Started only once it's recorded, so a reply that ends at once still clears its entry.
    val job =
      scope.launch(start = CoroutineStart.LAZY) {
        var started = false
        try {
          events.collect { event ->
            when (event) {
              is ReplyEvent.Started -> {
                started = true
                updateOpen(chatId) { it.copy(pending = null, sendingPending = false, messages = pathWith(it.messages, event)) }
              }
              is ReplyEvent.Text ->
                updateOpen(chatId) { open ->
                  open.copy(messages = open.messages.map { if (it.id == event.replyId) it.copy(text = it.text + event.text) else it })
                }
              is ReplyEvent.Finished -> {
                updateOpen(chatId) { open ->
                  open.copy(replying = false, messages = open.messages.map { if (it.id == event.reply.id) event.reply else it })
                }
                touch(chatId)
              }
              is ReplyEvent.Refused -> refused(chatId, event, pending, started)
              is ReplyEvent.ConnectionLost -> lost(chatId, event, pending, started, after, attempt)
            }
          }
        } finally {
          // A follow-up started by lost() has taken over the entry, and the reply goes on.
          if (replyJobs[chatId] == coroutineContext[Job]) {
            replyJobs.remove(chatId)
            updateOpen(chatId) { it.copy(replying = false, sendingPending = false) }
          }
        }
      }
    replyJobs[chatId] = job
    job.start()
  }

  private fun refused(chatId: String, event: ReplyEvent.Refused, pending: UnsentMessage?, started: Boolean) {
    val error = ChatError.forCode(event.code, providerName(chatId))
    if (event.code == ChatError.SESSION_ENDED) {
      onSessionEnded()
      return
    }
    if (event.code == "chat_not_found") {
      forget(chatId)
      return
    }
    if (started || pending == null) {
      updateOpen(chatId) { it.copy(replying = false, actionError = error) }
      if (started) scope.launch { reload(chatId) }
    } else {
      updateOpen(chatId) { it.copy(replying = false, sendingPending = false, pending = pending.copy(error = error)) }
    }
  }

  private fun lost(
    chatId: String,
    event: ReplyEvent.ConnectionLost,
    pending: UnsentMessage?,
    started: Boolean,
    after: Int,
    attempt: Int,
  ) {
    val replyId = event.replyId
    when {
      replyId != null && attempt < MAX_FOLLOW_ATTEMPTS ->
        // The reply carries on at the server. Pick it up from the last event that arrived.
        resume(chatId, replyId, maxOf(event.lastSeq, after), attempt + 1)
      replyId != null || started -> {
        updateOpen(chatId) {
          it.copy(
            replying = false,
            actionError =
              ChatError("Lost the connection. The reply carries on at the server; open the chat again to see it.", canRetry = true),
          )
        }
        scope.launch { settle(chatId) }
      }
      pending != null ->
        updateOpen(chatId) {
          it.copy(replying = false, sendingPending = false, pending = pending.copy(error = ChatError.forCode(ChatError.OFFLINE)))
        }
      else -> updateOpen(chatId) { it.copy(replying = false, actionError = ChatError.forCode(ChatError.OFFLINE)) }
    }
  }

  /** After a stop, waits for the server to save the reply, then shows the saved version. */
  private suspend fun settle(chatId: String) {
    repeat(3) { attempt ->
      delay(stopSettleMillis * (attempt + 1))
      if (chatId in replyJobs) return
      val result = gateway().messages(chatId)
      if (result is ChatResult.Ok && result.value.none { it.status == ReplyStatus.STREAMING }) {
        updateOpen(chatId) { it.copy(messages = result.value) }
        touch(chatId)
        return
      }
    }
  }

  private suspend fun reload(chatId: String) {
    updateOpen(chatId) { it.copy(loading = it.messages.isEmpty(), loadError = null) }
    when (val result = gateway().messages(chatId)) {
      is ChatResult.Ok -> {
        updateOpen(chatId) { it.copy(loading = false, messages = result.value) }
        // A reply still being written, such as one started before the app was closed.
        val writing = result.value.lastOrNull { it.status == ReplyStatus.STREAMING }
        if (writing != null && chatId !in replyJobs) resume(chatId, writing.id, after = 0, attempt = 0)
      }
      is ChatResult.Failed -> {
        if (ended(result.failure)) return
        if (result.failure.code == "chat_not_found") {
          forget(chatId)
          return
        }
        updateOpen(chatId) { it.copy(loading = false, loadError = result.failure.error) }
      }
    }
  }

  /** Moves the chat to the top of the list and picks up a new title, after a reply. */
  private fun touch(chatId: String) {
    scope.launch {
      val result = gateway().listChats()
      if (result is ChatResult.Ok) {
        updateList { current ->
          val fresh = result.value.chats
          val freshIds = fresh.map { it.id }.toSet()
          current.copy(chats = fresh + current.chats.filterNot { it.id in freshIds }, loading = false)
        }
      }
    }
  }

  // ----- Compare -----

  /** Sends one prompt to each provider, each in a new chat, side by side. */
  fun compare(prompt: String, providers: List<Provider>) {
    val text = prompt.trim()
    if (text.isEmpty() || providers.isEmpty()) return
    compareJobs.forEach { it.cancel() }
    compareJobs.clear()
    _state.update { it.copy(compare = CompareState(text, providers.map { provider -> CompareAnswer(provider) })) }
    providers.forEach { provider ->
      compareJobs += scope.launch { compareOne(text, provider) }
    }
  }

  private suspend fun compareOne(prompt: String, provider: Provider) {
    val model = _state.value.models.forProvider(provider)?.defaultModel
    if (model == null) {
      updateAnswer(provider) { it.copy(error = ChatError.forCode("key_missing", provider.label), done = true) }
      return
    }
    val created = gateway().createChat(provider, model)
    if (created is ChatResult.Failed) {
      ended(created.failure)
      updateAnswer(provider) { it.copy(error = created.failure.error, done = true) }
      return
    }
    val chat = (created as ChatResult.Ok).value
    updateList { it.copy(chats = listOf(chat) + it.chats) }
    updateAnswer(provider) { it.copy(chatId = chat.id) }
    gateway().send(chat.id, prompt, newId()).collect { event ->
      when (event) {
        is ReplyEvent.Started -> updateAnswer(provider) { it.copy(reply = event.reply) }
        is ReplyEvent.Text -> updateAnswer(provider) { it.copy(reply = it.reply?.copy(text = it.reply.text + event.text)) }
        is ReplyEvent.Finished -> updateAnswer(provider) { it.copy(reply = event.reply, done = true) }
        is ReplyEvent.Refused -> {
          if (event.code == ChatError.SESSION_ENDED) onSessionEnded()
          updateAnswer(provider) { it.copy(error = ChatError.forCode(event.code, provider.label), done = true) }
        }
        is ReplyEvent.ConnectionLost ->
          updateAnswer(provider) {
            it.copy(
              error =
                if (event.replyId == null) {
                  ChatError.forCode(ChatError.OFFLINE)
                } else {
                  ChatError("Lost the connection. The answer carries on; find it in Chats.", canRetry = false)
                },
              done = true,
            )
          }
      }
    }
    updateAnswer(provider) { it.copy(done = true) }
    touch(chat.id)
  }

  /** Stops every answer still being written. */
  fun stopCompare() {
    compareJobs.forEach { it.cancel() }
    compareJobs.clear()
    // Closing the connections isn't enough: the replies carry on at the server.
    _state.value.compare?.answers?.forEach { answer ->
      val chatId = answer.chatId
      val reply = answer.reply
      if (!answer.done && chatId != null && reply != null) scope.launch { gateway().stop(chatId, reply.id) }
    }
    _state.update { state ->
      val compare = state.compare ?: return@update state
      state.copy(
        compare =
          compare.copy(
            answers =
              compare.answers.map {
                if (it.done) it else it.copy(done = true, reply = it.reply?.copy(status = ReplyStatus.STOPPED))
              }
          )
      )
    }
  }

  /** Keeps the chosen answer's chat and deletes the other comparison chats. Returns its ID. */
  suspend fun keepComparison(provider: Provider): String? {
    val compare = _state.value.compare ?: return null
    val kept = compare.answers.firstOrNull { it.provider == provider }?.chatId ?: return null
    compare.answers.mapNotNull { it.chatId }.filter { it != kept }.forEach { delete(it) }
    _state.update { it.copy(compare = null) }
    open(kept)
    return kept
  }

  fun clearComparison() {
    stopCompare()
    _state.update { it.copy(compare = null) }
  }

  private fun updateAnswer(provider: Provider, change: (CompareAnswer) -> CompareAnswer) =
    _state.update { state ->
      val compare = state.compare ?: return@update state
      state.copy(compare = compare.copy(answers = compare.answers.map { if (it.provider == provider) change(it) else it }))
    }

  // ----- Helpers -----

  private fun providerName(chatId: String) = chat(chatId)?.provider?.label ?: "The provider"

  private fun openChat(chatId: String) = _state.value.open[chatId]

  private fun updateList(change: (ChatListState) -> ChatListState) = _state.update { it.copy(list = change(it.list)) }

  private fun updateOpen(chatId: String, change: (OpenChat) -> OpenChat) =
    _state.update { it.copy(open = it.open + (chatId to change(it.open[chatId] ?: OpenChat()))) }

  private fun replaceSummary(summary: ChatSummary) =
    _state.update { state ->
      state.copy(
        list = state.list.copy(chats = state.list.chats.map { if (it.id == summary.id) summary else it }),
        elsewhere = if (summary.id in state.elsewhere) state.elsewhere + (summary.id to summary) else state.elsewhere,
      )
    }

  private fun forget(chatId: String) {
    replyJobs.remove(chatId)?.cancel()
    _state.update { state ->
      state.copy(
        list = state.list.copy(chats = state.list.chats.filterNot { it.id == chatId }),
        open = state.open - chatId,
        elsewhere = state.elsewhere - chatId,
      )
    }
  }

  private fun ended(failure: ChatFailure): Boolean {
    if (failure.reason != FailReason.SESSION_ENDED) return false
    onSessionEnded()
    return true
  }
}

private const val MAX_FOLLOW_ATTEMPTS = 4

class ChatException(val error: ChatError) : Exception(error.message)

/** The shown path with a new reply in place: everything up to its parent, then the new messages. */
internal fun pathWith(messages: List<ChatMessage>, event: ReplyEvent.Started): List<ChatMessage> {
  val anchor = event.userMessage?.parentId ?: event.reply.parentId.takeIf { event.userMessage == null }
  val keep =
    if (anchor == null) {
      emptyList()
    } else {
      val index = messages.indexOfFirst { it.id == anchor }
      if (index < 0) messages else messages.subList(0, index + 1)
    }
  return keep + listOfNotNull(event.userMessage) + event.reply
}
