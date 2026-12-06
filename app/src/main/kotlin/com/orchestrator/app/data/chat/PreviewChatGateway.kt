package com.orchestrator.app.data.chat

import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val WORD_DELAY_MS = 40L
private const val IMPORT_DELAY_MS = 800L
private val WORD = Regex("[\\p{L}\\p{N}]+")

/**
 * Debug builds only: chats on this phone, with sample replies, for trying the screens without a
 * server. Works like the real API, including versions, so the screens behave the same.
 */
internal class PreviewChatGateway(private val hasKey: (Provider) -> Boolean) : ChatGateway, LibraryGateway {
  private class Stored(var summary: ChatSummary, var activeLeaf: String? = null)

  private val chats = mutableListOf<Stored>()
  private val messages = mutableMapOf<String, MutableList<ChatMessage>>()
  private var nextId = 0
  private var clock = 0

  private fun id(prefix: String) = "$prefix-preview-${nextId++}"

  private fun now(): String = "2026-01-01T00:%02d:%02dZ".format((clock / 60) % 60, clock++ % 60)

  private fun stored(chatId: String) = chats.firstOrNull { it.summary.id == chatId }

  private fun notFound(): ChatResult.Failed =
    ChatResult.Failed(ChatFailure(com.orchestrator.app.data.account.FailReason.REJECTED, "chat_not_found", ChatError.forCode("chat_not_found")))

  override suspend fun listChats(before: String?): ChatResult<ChatPage> = page { it.importedFrom == null }

  override suspend fun importedChats(before: String?): ChatResult<ChatPage> = page { it.importedFrom != null }

  private fun page(keep: (ChatSummary) -> Boolean): ChatResult<ChatPage> =
    ChatResult.Ok(ChatPage(chats.map { it.summary }.filter(keep).sortedByDescending { it.updatedAt }, null))

  /** Every word must start a word in the title or in one message, as on the server. */
  override suspend fun search(query: String): ChatResult<List<SearchHit>> {
    val words = WORD.findAll(query.lowercase()).map { it.value }.take(8).toList()
    if (words.isEmpty()) return ChatResult.Ok(emptyList())
    val hits =
      chats.mapNotNull { chat ->
        val title = chat.summary.title
        val titleMarks = marks(title, words)
        val message = all(chat.summary.id).firstOrNull { marks(it.text, words).size >= words.size }
        val titleMatches = words.all { word -> WORD.findAll(title.lowercase()).any { it.value.startsWith(word) } }
        if (!titleMatches && message == null) return@mapNotNull null
        SearchHit(
          chatId = chat.summary.id,
          title = title,
          provider = chat.summary.provider,
          model = chat.summary.model,
          importedFrom = chat.summary.importedFrom,
          updatedAt = chat.summary.updatedAt,
          titleHighlights = titleMarks,
          snippet = message?.text?.replace('\n', ' '),
          snippetHighlights = message?.let { marks(it.text, words) }.orEmpty(),
          snippetRole = message?.role,
        )
      }
    return ChatResult.Ok(hits.sortedByDescending { it.titleHighlights.isNotEmpty() })
  }

  private fun marks(text: String, words: List<String>): List<IntRange> =
    WORD.findAll(text.lowercase()).filter { found -> words.any { found.value.startsWith(it) } }.map { it.range }.toList()

  /** No file is read here: each import adds one sample chat, as if from the chosen app. */
  override suspend fun importExport(source: ExportSource, file: ExportFile): ChatResult<ImportSummary> {
    delay(IMPORT_DELAY_MS)
    val summary =
      ChatSummary(id("chat"), "Sourdough starter help", source.provider, source.provider.sampleModel, now(), source)
    chats += Stored(summary)
    val question = ChatMessage(id("m"), null, Role.USER, "My sourdough starter smells like nail polish. Is it ruined?", null, null, ReplyStatus.COMPLETE)
    val answer =
      ChatMessage(
        id("m"),
        question.id,
        Role.ASSISTANT,
        "Not ruined, just **hungry**. Feed it twice a day for a few days and the smell will fade.",
        source.provider,
        "imported",
        ReplyStatus.COMPLETE,
      )
    messages[summary.id] = mutableListOf(question, answer)
    chats.last().activeLeaf = answer.id
    return ChatResult.Ok(ImportSummary(chatsAdded = 1, chatsSkipped = 0, messagesAdded = 2))
  }

  override suspend fun createChat(provider: Provider, model: String, title: String?): ChatResult<ChatSummary> {
    val summary = ChatSummary(id("chat"), title ?: "New chat", provider, model, now())
    chats += Stored(summary)
    messages[summary.id] = mutableListOf()
    return ChatResult.Ok(summary)
  }

  override suspend fun renameChat(chatId: String, title: String): ChatResult<ChatSummary> {
    val chat = stored(chatId) ?: return notFound()
    chat.summary = chat.summary.copy(title = title)
    return ChatResult.Ok(chat.summary)
  }

  override suspend fun changeModel(chatId: String, provider: Provider, model: String): ChatResult<ChatSummary> {
    val chat = stored(chatId) ?: return notFound()
    chat.summary = chat.summary.copy(provider = provider, model = model)
    return ChatResult.Ok(chat.summary)
  }

  override suspend fun deleteChat(chatId: String): ChatResult<Unit> {
    chats.removeAll { it.summary.id == chatId }
    messages.remove(chatId)
    return ChatResult.Ok(Unit)
  }

  override suspend fun messages(chatId: String): ChatResult<List<ChatMessage>> {
    val chat = stored(chatId) ?: return notFound()
    return ChatResult.Ok(path(chatId, chat.activeLeaf))
  }

  override suspend fun showVersion(chatId: String, messageId: String): ChatResult<List<ChatMessage>> {
    val chat = stored(chatId) ?: return notFound()
    var leaf = messageId
    while (true) leaf = children(chatId, leaf).lastOrNull()?.id ?: break
    chat.activeLeaf = leaf
    return ChatResult.Ok(path(chatId, leaf))
  }

  override suspend fun models(): ChatResult<List<ProviderModels>> =
    ChatResult.Ok(
      Provider.entries.map { provider ->
        val model = ModelChoice("sample-${provider.name.lowercase()}", provider.sampleModel)
        ProviderModels(provider, hasKey(provider), model.id.takeIf { hasKey(provider) }, if (hasKey(provider)) listOf(model) else emptyList())
      }
    )

  override fun send(chatId: String, text: String, messageId: String): Flow<ReplyEvent> =
    reply(chatId, parentOfNew = stored(chatId)?.activeLeaf, text = text, newId = messageId)

  override fun regenerate(chatId: String, replyId: String): Flow<ReplyEvent> {
    val parent = all(chatId).firstOrNull { it.id == replyId }?.parentId
    return reply(chatId, parentOfNew = parent, text = null, newId = null)
  }

  override fun edit(chatId: String, messageId: String, text: String, newMessageId: String): Flow<ReplyEvent> {
    val parent = all(chatId).firstOrNull { it.id == messageId }?.parentId
    return reply(chatId, parentOfNew = parent, text = text, newId = newMessageId)
  }

  override fun follow(chatId: String, replyId: String, after: Int): Flow<ReplyEvent> = flow {
    val reply = all(chatId).firstOrNull { it.id == replyId }
    if (reply == null) emit(ReplyEvent.Refused(replyId, "message_not_found")) else emit(ReplyEvent.Finished(numbered(chatId, reply)))
  }

  /** Here a reply lives in the flow that writes it, so closing that flow has already stopped it. */
  override suspend fun stop(chatId: String, replyId: String): ChatResult<ChatMessage> {
    val reply = all(chatId).firstOrNull { it.id == replyId } ?: return notFound()
    return ChatResult.Ok(numbered(chatId, reply))
  }

  private fun reply(chatId: String, parentOfNew: String?, text: String?, newId: String?): Flow<ReplyEvent> = flow {
    val chat = stored(chatId)
    if (chat == null) {
      emit(ReplyEvent.Refused(null, "chat_not_found"))
      return@flow
    }
    val provider = chat.summary.provider
    if (!hasKey(provider)) {
      emit(ReplyEvent.Refused(null, "key_missing"))
      return@flow
    }
    val list = messages.getValue(chatId)
    var user: ChatMessage? = null
    if (text != null) {
      user = ChatMessage(newId ?: id("m"), parentOfNew, Role.USER, text, null, null, ReplyStatus.COMPLETE)
      list += user
      if (chat.summary.title == "New chat") chat.summary = chat.summary.copy(title = text.lines().first().take(60))
    }
    val replyParent = user?.id ?: parentOfNew
    var reply = ChatMessage(id("m"), replyParent, Role.ASSISTANT, "", provider, chat.summary.model, ReplyStatus.STREAMING)
    list += reply
    chat.activeLeaf = reply.id
    chat.summary = chat.summary.copy(updatedAt = now())
    emit(ReplyEvent.Started(user?.let { numbered(chatId, it) }, numbered(chatId, reply)))
    val answer = sampleAnswer(provider, text ?: list.firstOrNull { it.id == replyParent }?.text.orEmpty())
    try {
      for (word in answer.split(" ")) {
        delay(WORD_DELAY_MS)
        val piece = if (reply.text.isEmpty()) word else " $word"
        reply = reply.copy(text = reply.text + piece)
        save(chatId, reply)
        emit(ReplyEvent.Text(reply.id, piece))
      }
      reply = reply.copy(status = ReplyStatus.COMPLETE)
      save(chatId, reply)
      emit(ReplyEvent.Finished(numbered(chatId, reply)))
    } finally {
      if (reply.status == ReplyStatus.STREAMING) save(chatId, reply.copy(status = ReplyStatus.STOPPED))
    }
  }

  private fun save(chatId: String, message: ChatMessage) {
    val list = messages[chatId] ?: return
    val index = list.indexOfFirst { it.id == message.id }
    if (index >= 0) list[index] = message
  }

  private fun all(chatId: String): List<ChatMessage> = messages[chatId].orEmpty()

  private fun children(chatId: String, parentId: String?) = all(chatId).filter { it.parentId == parentId }

  private fun numbered(chatId: String, message: ChatMessage): ChatMessage {
    val siblings = children(chatId, message.parentId)
    return message.copy(
      version = siblings.indexOfFirst { it.id == message.id } + 1,
      versionCount = siblings.size,
      siblingIds = siblings.map { it.id },
    )
  }

  private fun path(chatId: String, leaf: String?): List<ChatMessage> {
    val byId = all(chatId).associateBy { it.id }
    val path = mutableListOf<ChatMessage>()
    var current = leaf?.let { byId[it] }
    while (current != null) {
      path += numbered(chatId, current)
      current = current.parentId?.let { byId[it] }
    }
    return path.reversed()
  }

  private fun sampleAnswer(provider: Provider, prompt: String): String =
    "This is a **sample reply** from ${provider.label}, because you're trying the app without a server. " +
      "You asked: \"${prompt.take(80)}\".\n\n" +
      "- Replies stream in word by word\n- Stop keeps what was written\n- Regenerate and edit keep every version\n\n" +
      "`Sign in` to chat for real."
}
