package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.ApiJson
import com.orchestrator.app.data.account.ApiResult
import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.account.TokenStore
import com.orchestrator.app.data.account.apiName
import com.orchestrator.app.data.account.providerFromApi
import com.orchestrator.app.data.mock.Provider
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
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

/** A chosen export file. It can be opened more than once, so a refused upload can be repeated. */
interface ExportFile {
  /** The size in bytes, when the phone knows it. */
  val size: Long?

  fun open(): InputStream
}

/** Searching every chat, and bringing in chats from other apps' exports. */
interface LibraryGateway {
  /** Chats imported from other apps, newest first. */
  suspend fun importedChats(before: String? = null): ChatResult<ChatPage>

  suspend fun search(query: String): ChatResult<List<SearchHit>>

  suspend fun importExport(source: ExportSource, file: ExportFile): ChatResult<ImportSummary>
}

/** The largest export the server takes, so a larger one is refused before uploading. */
const val MAX_EXPORT_BYTES = 100L * 1024 * 1024

private val EXPORT_TYPE = "application/octet-stream".toMediaType()

/** Streams the file as it uploads, so a large export never sits whole in memory. */
private class ExportBody(private val file: ExportFile) : RequestBody() {
  override fun contentType() = EXPORT_TYPE

  override fun contentLength() = file.size ?: -1L

  override fun writeTo(sink: BufferedSink) {
    val stream =
      try {
        file.open()
      } catch (error: SecurityException) {
        // The app lost permission to read the file.
        throw IOException("Can't read the export", error)
      }
    stream.source().use { sink.writeAll(it) }
  }
}

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_TOO_MANY = 429
private const val ORIGIN_HERE = "here"
private const val ORIGIN_IMPORTED = "imported"
private const val EXPORT_TOO_LARGE = "export_too_large"

internal class ApiChatGateway(
  private val api: ChatApi,
  private val streamer: ReplyStreamer,
  private val tokens: TokenStore,
  /** The same API with longer time limits, for uploading exports. */
  private val uploads: ChatApi = api,
) : ChatGateway, LibraryGateway {
  // Imported chats live in the Library, so the Chats tab lists the ones started here.
  override suspend fun listChats(before: String?): ChatResult<ChatPage> = page(before, ORIGIN_HERE)

  override suspend fun importedChats(before: String?): ChatResult<ChatPage> = page(before, ORIGIN_IMPORTED)

  private suspend fun page(before: String?, origin: String): ChatResult<ChatPage> = call {
    val page = api.listChats(before, origin)
    ChatPage(page.chats.mapNotNull { it.toSummary() }, page.nextCursor)
  }

  override suspend fun search(query: String): ChatResult<List<SearchHit>> = call {
    api.search(query).hits.mapNotNull { it.toHit() }
  }

  override suspend fun importExport(source: ExportSource, file: ExportFile): ChatResult<ImportSummary> {
    val size = file.size
    if (size != null && size > MAX_EXPORT_BYTES) {
      return ChatResult.Failed(
        ChatFailure(FailReason.REJECTED, EXPORT_TOO_LARGE, ChatError.forCode(EXPORT_TOO_LARGE))
      )
    }
    return call {
      val result = uploads.importExport(source.apiName, ExportBody(file))
      ImportSummary(result.chatsAdded, result.chatsSkipped, result.messagesAdded)
    }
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

  private suspend fun <T> call(block: suspend () -> T): ChatResult<T> = apiCall(tokens, block)
}

/**
 * Runs one request and turns failures into a [ChatResult]: offline, signed out, or the server's
 * fixed code. Shared by every gateway that talks to the backend.
 */
internal suspend fun <T> apiCall(tokens: TokenStore, block: suspend () -> T): ChatResult<T> =
  try {
    ChatResult.Ok(block())
  } catch (error: HttpException) {
    ChatResult.Failed(failureFrom(tokens, error))
  } catch (_: IOException) {
    ChatResult.Failed(ChatFailure(FailReason.OFFLINE, null, ChatError.forCode(ChatError.OFFLINE)))
  } catch (_: SerializationException) {
    ChatResult.Failed(ChatFailure(FailReason.UNAVAILABLE, null, ChatError.forCode("server_error")))
  }

private fun failureFrom(tokens: TokenStore, error: HttpException): ChatFailure {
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

internal fun ChatResponse.toSummary(): ChatSummary? {
  val known = providerFromApi(provider) ?: return null
  return ChatSummary(id, title, known, model, updatedAt, ExportSource.fromApi(importedFrom))
}

internal fun SearchHitResponse.toHit(): SearchHit? {
  val known = providerFromApi(provider) ?: return null
  return SearchHit(
    chatId = chatId,
    title = title,
    provider = known,
    model = model,
    importedFrom = ExportSource.fromApi(importedFrom),
    updatedAt = updatedAt,
    titleHighlights = ranges(titleHighlights, title.length),
    snippet = snippet?.text,
    snippetHighlights = snippet?.let { ranges(it.highlights, it.text.length) }.orEmpty(),
    snippetRole =
      when (role) {
        "user" -> Role.USER
        "assistant" -> Role.ASSISTANT
        else -> null
      },
  )
}

/** The server's [start, end) pairs as ranges, dropping any that don't fit the text. */
private fun ranges(pairs: List<List<Int>>, length: Int): List<IntRange> =
  pairs.mapNotNull { pair ->
    val start = pair.getOrNull(0) ?: return@mapNotNull null
    val end = pair.getOrNull(1) ?: return@mapNotNull null
    if (start in 0 until end && end <= length) start until end else null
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
