package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun msg(
  id: String,
  role: Role,
  text: String,
  parent: String? = null,
  status: ReplyStatus = ReplyStatus.COMPLETE,
  siblings: List<String> = listOf(id),
) = ChatMessage(id, parent, role, text, if (role == Role.ASSISTANT) Provider.CLAUDE else null, null, status,
  version = siblings.indexOf(id) + 1, versionCount = siblings.size, siblingIds = siblings)

private val CHAT = ChatSummary("c1", "Hello", Provider.CLAUDE, "claude-x", "2026-11-20T10:00:00Z")

/** A gateway whose answers each test sets. Replies come from [replies], one flow per request. */
private class FakeGateway : ChatGateway {
  var chats = listOf(CHAT)
  var path = listOf<ChatMessage>()
  var messagesResult: ChatResult<List<ChatMessage>>? = null
  val replies = ArrayDeque<Flow<ReplyEvent>>()
  val sent = mutableListOf<Triple<String, String, String>>()
  val deleted = mutableListOf<String>()
  var created = 0

  override suspend fun listChats(before: String?) = ChatResult.Ok(ChatPage(chats, null))

  override suspend fun createChat(provider: Provider, model: String, title: String?): ChatResult<ChatSummary> {
    val chat = ChatSummary("new-${created++}", "New chat", provider, model, "2026-11-20T10:00:00Z")
    chats = listOf(chat) + chats
    return ChatResult.Ok(chat)
  }

  override suspend fun renameChat(chatId: String, title: String) = ChatResult.Ok(CHAT.copy(title = title))

  override suspend fun changeModel(chatId: String, provider: Provider, model: String) =
    ChatResult.Ok(CHAT.copy(provider = provider, model = model))

  override suspend fun deleteChat(chatId: String): ChatResult<Unit> {
    deleted += chatId
    chats = chats.filterNot { it.id == chatId }
    return ChatResult.Ok(Unit)
  }

  override suspend fun messages(chatId: String) = messagesResult ?: ChatResult.Ok(path)

  override suspend fun showVersion(chatId: String, messageId: String) = ChatResult.Ok(path)

  override suspend fun models() =
    ChatResult.Ok(
      listOf(
        ProviderModels(Provider.CLAUDE, true, "claude-x", listOf(ModelChoice("claude-x", "Claude X"))),
        ProviderModels(Provider.CHATGPT, true, "gpt-x", listOf(ModelChoice("gpt-x", "GPT X"))),
        ProviderModels(Provider.GEMINI, false, null, emptyList()),
      )
    )

  override fun send(chatId: String, text: String, messageId: String): Flow<ReplyEvent> {
    sent += Triple(chatId, text, messageId)
    return replies.removeFirst()
  }

  override fun regenerate(chatId: String, replyId: String) = replies.removeFirst()

  val follows = mutableListOf<Pair<String, Int>>()
  val stopped = mutableListOf<String>()
  var stopResult: ChatMessage? = null

  override fun follow(chatId: String, replyId: String, after: Int): Flow<ReplyEvent> {
    follows += replyId to after
    return replies.removeFirst()
  }

  override suspend fun stop(chatId: String, replyId: String): ChatResult<ChatMessage> {
    stopped += replyId
    return ChatResult.Ok(stopResult ?: path.first { it.id == replyId })
  }

  override fun edit(chatId: String, messageId: String, text: String, newMessageId: String): Flow<ReplyEvent> {
    sent += Triple(chatId, text, newMessageId)
    return replies.removeFirst()
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerTest {
  private val gateway = FakeGateway()
  private var ids = 0
  private var sessionEnded = false

  private fun TestScope.controller() =
    ChatController({ gateway }, this, onSessionEnded = { sessionEnded = true }, newId = { "id-${ids++}" }, stopSettleMillis = 10)

  private val question = msg("u1", Role.USER, "Hi")
  private val streaming = msg("r1", Role.ASSISTANT, "", parent = "u1", status = ReplyStatus.STREAMING)

  @Test
  fun streamsAReplyIntoTheOpenChat() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies +=
      flowOf(
        ReplyEvent.Started(question, streaming),
        ReplyEvent.Text("r1", "Hel"),
        ReplyEvent.Text("r1", "lo"),
        ReplyEvent.Finished(streaming.copy(text = "Hello", status = ReplyStatus.COMPLETE)),
      )
    chats.send("c1", "  Hi  ")
    advanceUntilIdle()

    val open = chats.state.value.open.getValue("c1")
    assertEquals(listOf("Hi", "Hello"), open.messages.map { it.text })
    assertFalse(open.replying)
    assertNull(open.pending)
    assertEquals(Triple("c1", "Hi", "id-0"), gateway.sent.single())
  }

  @Test
  fun anUnsentMessageIsRetriedWithTheSameId() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies += flowOf(ReplyEvent.ConnectionLost(null))
    chats.send("c1", "Hi")
    advanceUntilIdle()

    val pending = chats.state.value.open.getValue("c1").pending
    assertNotNull(pending)
    assertEquals("You're offline. Your message wasn't sent.", pending!!.error.message)

    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Finished(streaming.copy(text = "Hey", status = ReplyStatus.COMPLETE)))
    chats.retryPending("c1")
    advanceUntilIdle()

    assertEquals(listOf("id-0", "id-0"), gateway.sent.map { it.third })
    assertNull(chats.state.value.open.getValue("c1").pending)
  }

  @Test
  fun aRefusedMessageCanBeTakenBackForEditing() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies += flowOf(ReplyEvent.Refused(null, "key_missing"))
    chats.send("c1", "Hi")
    advanceUntilIdle()

    val pending = chats.state.value.open.getValue("c1").pending!!
    assertTrue(pending.error.needsKey)
    assertFalse(pending.error.canRetry)
    assertEquals("Hi", chats.discardPending("c1"))
    assertNull(chats.state.value.open.getValue("c1").pending)
  }

  @Test
  fun stoppingKeepsTheTextAndThenShowsTheSavedReply() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    val events = Channel<ReplyEvent>(Channel.UNLIMITED)
    gateway.replies += events.consumeAsFlow()
    events.trySend(ReplyEvent.Started(question, streaming))
    events.trySend(ReplyEvent.Text("r1", "Half"))
    chats.send("c1", "Hi")
    advanceUntilIdle()
    assertTrue(chats.state.value.open.getValue("c1").replying)

    gateway.stopResult = streaming.copy(text = "Half a", status = ReplyStatus.STOPPED)
    chats.stop("c1")
    val right = chats.state.value.open.getValue("c1")
    assertFalse(right.replying)
    assertEquals(ReplyStatus.STOPPED, right.messages.last().status)
    assertEquals("Half", right.messages.last().text)

    advanceUntilIdle()
    assertEquals(listOf("r1"), gateway.stopped)
    assertEquals("Half a", chats.state.value.open.getValue("c1").messages.last().text)
  }

  @Test
  fun aDroppedConnectionFollowsTheReplyFromTheLastEvent() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Text("r1", "Once"), ReplyEvent.ConnectionLost("r1", 2))
    gateway.replies += flowOf(ReplyEvent.Text("r1", " upon"), ReplyEvent.Finished(streaming.copy(text = "Once upon", status = ReplyStatus.COMPLETE)))
    chats.send("c1", "Hi")
    advanceUntilIdle()

    assertEquals(listOf("r1" to 2), gateway.follows)
    val open = chats.state.value.open.getValue("c1")
    assertEquals("Once upon", open.messages.last().text)
    assertEquals(ReplyStatus.COMPLETE, open.messages.last().status)
    assertFalse(open.replying)
    assertNull(open.actionError)
  }

  @Test
  fun followingGivesUpAfterSeveralDrops() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.ConnectionLost("r1", 1))
    repeat(4) { gateway.replies += flowOf(ReplyEvent.ConnectionLost("r1", 0)) }
    gateway.path = listOf(question, streaming.copy(text = "Done", status = ReplyStatus.COMPLETE))
    chats.send("c1", "Hi")
    advanceUntilIdle()

    // Each attempt keeps the last known event number.
    assertEquals(List(4) { "r1" to 1 }, gateway.follows)
    val open = chats.state.value.open.getValue("c1")
    assertFalse(open.replying)
    assertNotNull(open.actionError)
  }

  @Test
  fun openingAChatWithAReplyStillBeingWrittenFollowsIt() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.path = listOf(question, streaming)
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Text("r1", "Hey"), ReplyEvent.Finished(streaming.copy(text = "Hey", status = ReplyStatus.COMPLETE)))
    chats.open("c1")
    advanceUntilIdle()
    assertEquals(listOf("r1" to 0), gateway.follows)
    assertEquals("Hey", chats.state.value.open.getValue("c1").messages.last().text)
  }

  @Test
  fun regeneratingReplacesTheReplyInThePath() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.path = listOf(question, msg("r1", Role.ASSISTANT, "Old", parent = "u1"))
    chats.open("c1")
    advanceUntilIdle()

    val second = msg("r2", Role.ASSISTANT, "", parent = "u1", status = ReplyStatus.STREAMING, siblings = listOf("r1", "r2"))
    gateway.replies += flowOf(ReplyEvent.Started(null, second), ReplyEvent.Finished(second.copy(text = "New", status = ReplyStatus.COMPLETE)))
    chats.regenerate("c1", "r1")
    advanceUntilIdle()

    val shown = chats.state.value.open.getValue("c1").messages
    assertEquals(listOf("Hi", "New"), shown.map { it.text })
    assertEquals("r1", shown.last().neighbour(-1))
    assertNull(shown.last().neighbour(1))
  }

  @Test
  fun editingBranchesFromTheEditedMessagesParent() {
    val one = msg("u1", Role.USER, "One")
    val sure = msg("r1", Role.ASSISTANT, "Sure", parent = "u1")
    val two = msg("u2", Role.USER, "Two", parent = "r1")
    val reply = msg("r2", Role.ASSISTANT, "Ok", parent = "u2")
    val edited = msg("u3", Role.USER, "Two, edited", parent = "r1")
    val newReply = msg("r3", Role.ASSISTANT, "", parent = "u3", status = ReplyStatus.STREAMING)
    val path = pathWith(listOf(one, sure, two, reply), ReplyEvent.Started(edited, newReply))
    assertEquals(listOf("u1", "r1", "u3", "r3"), path.map { it.id })
  }

  @Test
  fun theFirstMessageStartsANewPath() {
    val path = pathWith(emptyList(), ReplyEvent.Started(question, streaming))
    assertEquals(listOf("u1", "r1"), path.map { it.id })
  }

  @Test
  fun aDeletedChatIsForgotten() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    chats.loadChats()
    chats.open("c1")
    advanceUntilIdle()
    assertNull(chats.delete("c1"))
    assertTrue(chats.state.value.list.chats.isEmpty())
    assertFalse(chats.state.value.open.containsKey("c1"))
  }

  @Test
  fun aChatDeletedElsewhereIsForgottenWhenOpened() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    chats.loadChats()
    advanceUntilIdle()
    gateway.messagesResult =
      ChatResult.Failed(ChatFailure(FailReason.REJECTED, "chat_not_found", ChatError.forCode("chat_not_found")))
    chats.open("c1")
    advanceUntilIdle()
    assertTrue(chats.state.value.list.chats.isEmpty())
  }

  @Test
  fun anEndedSessionIsReported() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.messagesResult =
      ChatResult.Failed(ChatFailure(FailReason.SESSION_ENDED, null, ChatError.forCode(ChatError.SESSION_ENDED)))
    chats.open("c1")
    advanceUntilIdle()
    assertTrue(sessionEnded)
  }

  @Test
  fun startingAChatCreatesItThenSends() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Finished(streaming.copy(text = "Yo", status = ReplyStatus.COMPLETE)))
    val id = chats.startChat(Provider.CLAUDE, "claude-x", "Hi").getOrThrow()
    advanceUntilIdle()
    assertEquals("new-0", id)
    assertEquals(listOf("Hi", "Yo"), chats.state.value.open.getValue(id).messages.map { it.text })
  }

  @Test
  fun comparingSendsToEachProviderAndKeepsTheChosenChat() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    chats.loadModels()
    advanceUntilIdle()
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Finished(streaming.copy(text = "A", status = ReplyStatus.COMPLETE)))
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Finished(streaming.copy(text = "B", status = ReplyStatus.COMPLETE)))
    chats.compare("Which?", listOf(Provider.CLAUDE, Provider.CHATGPT))
    advanceUntilIdle()

    val compare = chats.state.value.compare!!
    assertFalse(compare.running)
    assertEquals(setOf("A", "B"), compare.answers.map { it.reply?.text }.toSet())
    val kept = chats.keepComparison(Provider.CHATGPT)
    advanceUntilIdle()
    assertEquals(compare.answers.first { it.provider == Provider.CHATGPT }.chatId, kept)
    assertEquals(listOf(compare.answers.first { it.provider == Provider.CLAUDE }.chatId), gateway.deleted)
    assertNull(chats.state.value.compare)
  }

  @Test
  fun comparingWithoutAKeySaysSo() = runTest(StandardTestDispatcher()) {
    val chats = controller()
    chats.loadModels()
    advanceUntilIdle()
    gateway.replies += flowOf(ReplyEvent.Started(question, streaming), ReplyEvent.Finished(streaming.copy(text = "A", status = ReplyStatus.COMPLETE)))
    chats.compare("Which?", listOf(Provider.CLAUDE, Provider.GEMINI))
    advanceUntilIdle()
    val gemini = chats.state.value.compare!!.answers.first { it.provider == Provider.GEMINI }
    assertTrue(gemini.error!!.needsKey)
  }
}
