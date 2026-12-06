package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.ApiJson
import com.orchestrator.app.data.account.ApiResult
import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.apiName
import com.orchestrator.app.data.account.providerFromApi
import com.orchestrator.app.data.mock.Provider
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import retrofit2.HttpException

data class ChatPage(val chats: List<ChatSummary>, val nextCursor: String?)

/** A failed chat request. [code] is the server's fixed code, when it sent one. */
data class ChatFailure(val reason: FailReason, val code: String?, val error: ChatError)

sealed interface ChatResult<out T> {
  data class Ok<T>(val value: T) : ChatResult<T>

  data class Failed(val failure: ChatFailure) : ChatResult<Nothing>
}

/** Everything the app asks of the chat backend. */
interface ChatGateway {
  suspend fun listChats(before: String? = null): ChatResult<ChatPage>

  suspend fun createChat(provider: Provider, model: String, title: String? = null): ChatResult<ChatSummary>

  suspend fun renameChat(chatId: String, title: String): ChatResult<ChatSummary>

  suspend fun changeModel(chatId: String, provider: Provider, model: String): ChatResult<ChatSummary>

  suspend fun deleteChat(chatId: String): ChatResult<Unit>

  /** The version being shown, from the first message to the last. */
  suspend fun messages(chatId: String): ChatResult<List<ChatMessage>>

  /** Shows the version containing [messageId], and returns the new path. */
  suspend fun showVersion(chatId: String, messageId: String): ChatResult<List<ChatMessage>>

  suspend fun models(): ChatResult<List<ProviderModels>>

  /** [messageId] is made by the app, so a resend after a dropped connection isn't saved twice. */
  fun send(chatId: String, text: String, messageId: String): Flow<ReplyEvent>

  fun regenerate(chatId: String, replyId: String): Flow<ReplyEvent>

  fun edit(chatId: String, messageId: String, text: String, newMessageId: String): Flow<ReplyEvent>

  /** The reply's events after number [after], then each new one until it ends. */
  fun follow(chatId: String, replyId: String, after: Int): Flow<ReplyEvent>

  /** Stops a reply, keeping the text so far. Returns the reply as saved. */
  suspend fun stop(chatId: String, replyId: String): ChatResult<ChatMessage>
}

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_TOO_MANY = 429

internal class ApiChatGateway(
  private val api: ChatApi,
  private val streamer: ReplyStreamer,
  private val tokens: TokenStore,
) : ChatGateway {
  override suspend fun listChats(before: String?): ChatResult<ChatPage> = call {
    val page = api.listChats(before)
    ChatPage(page.chats.mapNotNull { it.toSummary() }, page.nextCursor)
  }

  override suspend fun createChat(provider: Provider, model: String, title: String?): ChatResult<ChatSummary> =
    call { api.createChat(CreateChatBody(provider.apiName, model, title)).toSummary() ?: unknownProvider() }

  override suspend fun renameChat(chatId: String, title: String): ChatResult<ChatSummary> = call {
    api.updateChat(chatId, UpdateChatBody(title = title)).toSummary() ?: unknownProvider()
  }

  override suspend fun changeModel(chatId: String, provider: Provider, model: String): ChatResult<ChatSummary> =
    call {
      api.updateChat(chatId, UpdateChatBody(provider = provider.apiName, model = model)).toSummary()
        ?: unknownProvider()
    }

  override suspend fun deleteChat(chatId: String): ChatResult<Unit> = call { api.deleteChat(chatId) }

  override suspend fun messages(chatId: String): ChatResult<List<ChatMessage>> = call {
    api.messages(chatId).map { it.toMessage() }
  }

  override suspend fun showVersion(chatId: String, messageId: String): ChatResult<List<ChatMessage>> = call {
    api.showVersion(chatId, messageId).map { it.toMessage() }
  }

  override suspend fun models(): ChatResult<List<ProviderModels>> = call {
    api.models().providers.mapNotNull { it.toProviderModels() }
  }

  override fun send(chatId: String, text: String, messageId: String): Flow<ReplyEvent> =
    streamer.stream("v1/chats/$chatId/messages", sendBody(text, messageId))

  override fun regenerate(chatId: String, replyId: String): Flow<ReplyEvent> =
    streamer.stream("v1/chats/$chatId/messages/$replyId/regenerate", "{}")

  override fun edit(chatId: String, messageId: String, text: String, newMessageId: String): Flow<ReplyEvent> =
    streamer.stream("v1/chats/$chatId/messages/$messageId/edit", sendBody(text, newMessageId))

  override fun follow(chatId: String, replyId: String, after: Int): Flow<ReplyEvent> =
    streamer.stream("v1/chats/$chatId/replies/$replyId/events?after=$after", null)

  override suspend fun stop(chatId: String, replyId: String): ChatResult<ChatMessage> = call {
    api.stopReply(chatId, replyId).toMessage()
  }

  private fun sendBody(text: String, messageId: String) =
    ApiJson.encodeToString(SendBody.serializer(), SendBody(text, messageId))

  private fun unknownProvider(): Nothing = throw SerializationException("Unknown provider")

  private suspend fun <T> call(block: suspend () -> T): ChatResult<T> =
    try {
      ChatResult.Ok(block())
    } catch (error: HttpException) {
      ChatResult.Failed(failureFrom(error))
    } catch (_: IOException) {
      ChatResult.Failed(ChatFailure(FailReason.OFFLINE, null, ChatError.forCode(ChatError.OFFLINE)))
    } catch (_: SerializationException) {
      ChatResult.Failed(ChatFailure(FailReason.UNAVAILABLE, null, ChatError.forCode("server_error")))
    }

  private fun failureFrom(error: HttpException): ChatFailure {
    if (error.code() == HTTP_UNAUTHORIZED) {
      tokens.clear()
      return ChatFailure(FailReason.SESSION_ENDED, null, ChatError.forCode(ChatError.SESSION_ENDED))
    }
    val code = readCode(error) ?: if (error.code() == HTTP_TOO_MANY) "too_fast" else null
    val reason = if (error.code() >= 500) FailReason.UNAVAILABLE else FailReason.REJECTED
    return ChatFailure(reason, code, ChatError.forCode(code))
  }

  private fun readCode(error: HttpException): String? =
    try {
      val body = error.response()?.errorBody()?.string() ?: return null
      val detail = ApiJson.parseToJsonElement(body).jsonObject["detail"] as? JsonObject
      (detail?.get("code") as? JsonPrimitive)?.contentOrNull
    } catch (_: IOException) {
      null
    } catch (_: IllegalArgumentException) {
      null
    }
}

internal fun ChatResponse.toSummary(): ChatSummary? {
  val known = providerFromApi(provider) ?: return null
  return ChatSummary(id, title, known, model, updatedAt)
}

internal fun MessageResponse.toMessage(): ChatMessage =
  ChatMessage(
    id = id,
    parentId = parentId,
    role = if (role == "user") Role.USER else Role.ASSISTANT,
    text = content,
    provider = provider?.let { providerFromApi(it) },
    model = model,
    status =
      when (status) {
        "streaming" -> ReplyStatus.STREAMING
        "stopped" -> ReplyStatus.STOPPED
        "failed" -> ReplyStatus.FAILED
        else -> ReplyStatus.COMPLETE
      },
    errorCode = errorCode,
    version = version,
    versionCount = versionCount,
    siblingIds = siblingIds.ifEmpty { listOf(id) },
  )

internal fun ProviderModelsResponse.toProviderModels(): ProviderModels? {
  val known = providerFromApi(provider) ?: return null
  val problem =
    when (status) {
      "ok", "key_missing" -> null
      else -> "Couldn't load ${known.label} models. ${ChatError.forCode(errorCode, known.label).message}"
    }
  return ProviderModels(
    provider = known,
    hasKey = status != "key_missing",
    defaultModel = defaultModel,
    models = models.map { ModelChoice(it.id, it.name) },
    problem = problem,
  )
}
