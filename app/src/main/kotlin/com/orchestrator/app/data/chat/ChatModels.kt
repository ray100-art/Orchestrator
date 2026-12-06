package com.orchestrator.app.data.chat

import com.orchestrator.app.data.mock.Provider

data class ChatSummary(
  val id: String,
  val title: String,
  val provider: Provider,
  val model: String,
  /** ISO time from the server, in UTC. */
  val updatedAt: String,
)

enum class Role { USER, ASSISTANT }

enum class ReplyStatus { STREAMING, COMPLETE, STOPPED, FAILED }

data class ChatMessage(
  val id: String,
  val parentId: String?,
  val role: Role,
  val text: String,
  val provider: Provider?,
  val model: String?,
  val status: ReplyStatus,
  /** A fixed code from the server. [ChatError.forCode] turns it into words. */
  val errorCode: String? = null,
  val version: Int = 1,
  val versionCount: Int = 1,
  /** Every version at this place, oldest first. */
  val siblingIds: List<String> = listOf(id),
) {
  /** The version before or after this one, or null at either end. */
  fun neighbour(step: Int): String? = siblingIds.getOrNull(siblingIds.indexOf(id) + step)
}

data class ModelChoice(val id: String, val name: String)

/** What one provider offers the signed-in person. */
data class ProviderModels(
  val provider: Provider,
  val hasKey: Boolean,
  val defaultModel: String?,
  val models: List<ModelChoice>,
  /** Why the list couldn't be loaded, in words, or null. */
  val problem: String? = null,
)

/** One event of a streamed reply. */
sealed interface ReplyEvent {
  /** The saved user message (null when regenerating) and the empty reply now being written. */
  data class Started(val userMessage: ChatMessage?, val reply: ChatMessage) : ReplyEvent

  data class Text(val replyId: String, val text: String) : ReplyEvent

  /** The reply as saved. A reply that failed part-way also ends here, with its status FAILED. */
  data class Finished(val reply: ChatMessage) : ReplyEvent

  /** Nothing was saved, or the reply ID is unknown, such as when the chat was deleted. */
  data class Refused(val replyId: String?, val code: String) : ReplyEvent

  /**
   * The connection broke. With [replyId] set, the reply carries on at the server, and can be
   * followed again from event number [lastSeq]. Without it, the message may or may not have
   * reached the server, so sending it again with the same message ID is safe.
   */
  data class ConnectionLost(val replyId: String?, val lastSeq: Int = 0) : ReplyEvent
}
