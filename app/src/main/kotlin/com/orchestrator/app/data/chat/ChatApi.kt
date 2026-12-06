package com.orchestrator.app.data.chat

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.RequestBody
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

// Shapes copied from backend/src/orchestrator_api/chats.py and models_api.py.

@Serializable
internal data class ChatResponse(
  val id: String,
  val title: String,
  val provider: String,
  val model: String,
  @SerialName("created_at") val createdAt: String,
  @SerialName("updated_at") val updatedAt: String,
  @SerialName("imported_from") val importedFrom: String? = null,
)

@Serializable
internal data class ChatPageResponse(
  val chats: List<ChatResponse>,
  @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
internal data class MessageResponse(
  val id: String,
  @SerialName("parent_id") val parentId: String? = null,
  val role: String,
  val content: String,
  val provider: String? = null,
  val model: String? = null,
  val status: String,
  @SerialName("error_code") val errorCode: String? = null,
  @SerialName("input_tokens") val inputTokens: Int? = null,
  @SerialName("output_tokens") val outputTokens: Int? = null,
  @SerialName("created_at") val createdAt: String,
  val version: Int = 1,
  @SerialName("version_count") val versionCount: Int = 1,
  @SerialName("sibling_ids") val siblingIds: List<String> = emptyList(),
)

@Serializable
internal data class CreateChatBody(val provider: String, val model: String, val title: String? = null)

@Serializable
internal data class UpdateChatBody(val title: String? = null, val provider: String? = null, val model: String? = null)

@Serializable
internal data class SendBody(val text: String, @SerialName("message_id") val messageId: String? = null)

@Serializable internal data class ModelOptionResponse(val id: String, val name: String)

@Serializable
internal data class ProviderModelsResponse(
  val provider: String,
  val status: String,
  @SerialName("error_code") val errorCode: String? = null,
  @SerialName("default_model") val defaultModel: String? = null,
  val models: List<ModelOptionResponse> = emptyList(),
)

@Serializable internal data class ModelsResponse(val providers: List<ProviderModelsResponse>)

// Shapes copied from backend/src/orchestrator_api/search.py and imports.py.

@Serializable internal data class SnippetResponse(val text: String, val highlights: List<List<Int>> = emptyList())

@Serializable
internal data class SearchHitResponse(
  @SerialName("chat_id") val chatId: String,
  val title: String,
  val provider: String,
  val model: String,
  @SerialName("imported_from") val importedFrom: String? = null,
  @SerialName("updated_at") val updatedAt: String,
  @SerialName("message_id") val messageId: String? = null,
  val role: String? = null,
  val snippet: SnippetResponse? = null,
  @SerialName("title_highlights") val titleHighlights: List<List<Int>> = emptyList(),
)

@Serializable internal data class SearchResponse(val hits: List<SearchHitResponse>)

@Serializable
internal data class ImportResponse(
  @SerialName("chats_added") val chatsAdded: Int,
  @SerialName("chats_skipped") val chatsSkipped: Int,
  @SerialName("messages_added") val messagesAdded: Int,
)

/** The parts of the chat API that answer at once. Replies stream, see [ReplyStreamer]. */
internal interface ChatApi {
  /** [origin] is "here" or "imported", or null for every chat. */
  @GET("v1/chats")
  suspend fun listChats(@Query("before") before: String? = null, @Query("origin") origin: String? = null): ChatPageResponse

  @POST("v1/chats") suspend fun createChat(@Body body: CreateChatBody): ChatResponse

  @PATCH("v1/chats/{id}") suspend fun updateChat(@Path("id") id: String, @Body body: UpdateChatBody): ChatResponse

  @DELETE("v1/chats/{id}") suspend fun deleteChat(@Path("id") id: String)

  @GET("v1/chats/{id}/messages") suspend fun messages(@Path("id") id: String): List<MessageResponse>

  @PUT("v1/chats/{id}/active/{messageId}")
  suspend fun showVersion(@Path("id") id: String, @Path("messageId") messageId: String): List<MessageResponse>

  @POST("v1/chats/{id}/replies/{replyId}/stop")
  suspend fun stopReply(@Path("id") id: String, @Path("replyId") replyId: String): MessageResponse

  @GET("v1/models") suspend fun models(): ModelsResponse

  @GET("v1/search") suspend fun search(@Query("q") query: String): SearchResponse

  /** The export is the raw body, so a large file streams from disk instead of sitting in memory. */
  @POST("v1/imports")
  suspend fun importExport(@Query("source") source: String, @Body body: RequestBody): ImportResponse
}
