package com.orchestrator.app.data.agent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

// Shapes copied from backend/src/orchestrator_api/agents_api.py.

@Serializable internal data class ToolInfoResponse(val name: String, val description: String = "")

@Serializable
internal data class ToolServerResponse(
  val id: String,
  val name: String,
  val url: String,
  @SerialName("has_token") val hasToken: Boolean,
  @SerialName("ask_first") val askFirst: Boolean,
  val tools: List<ToolInfoResponse> = emptyList(),
  @SerialName("tools_checked_at") val toolsCheckedAt: String? = null,
  @SerialName("created_at") val createdAt: String,
)

// Holds a token, so it's deliberately not a data class: printing it can't reveal the token.
@Serializable
internal class AddToolServerBody(
  val name: String,
  val url: String,
  val token: String? = null,
  @SerialName("ask_first") val askFirst: Boolean = true,
)

@Serializable
internal data class UpdateToolServerBody(
  val name: String? = null,
  @SerialName("ask_first") val askFirst: Boolean? = null,
)

@Serializable
internal data class AgentResponse(
  val id: String,
  val name: String,
  val instructions: String = "",
  val provider: String,
  val model: String,
  @SerialName("monthly_token_budget") val monthlyTokenBudget: Long,
  @SerialName("tokens_used_this_month") val tokensUsedThisMonth: Long = 0,
  @SerialName("search_chats") val searchChats: Boolean = false,
  @SerialName("tool_server_ids") val toolServerIds: List<String> = emptyList(),
  @SerialName("member_ids") val memberIds: List<String> = emptyList(),
  @SerialName("created_at") val createdAt: String,
  @SerialName("updated_at") val updatedAt: String,
)

@Serializable
internal data class AgentBody(
  val name: String,
  val instructions: String,
  val provider: String,
  val model: String,
  @SerialName("monthly_token_budget") val monthlyTokenBudget: Long,
  @SerialName("search_chats") val searchChats: Boolean,
  @SerialName("tool_server_ids") val toolServerIds: List<String>,
  @SerialName("member_ids") val memberIds: List<String>,
)

@Serializable
internal data class PendingCallResponse(val id: String, val title: String, val arguments: String)

@Serializable
internal data class StepResponse(
  val id: Long,
  val kind: String,
  val status: String,
  val title: String,
  val detail: String = "",
  val result: String? = null,
  @SerialName("child_run_id") val childRunId: String? = null,
  @SerialName("created_at") val createdAt: String,
)

@Serializable
internal data class RunResponse(
  val id: String,
  @SerialName("agent_id") val agentId: String,
  @SerialName("agent_name") val agentName: String,
  val task: String,
  val status: String,
  @SerialName("error_code") val errorCode: String? = null,
  val answer: String? = null,
  @SerialName("pending_approval") val pendingApproval: List<PendingCallResponse> = emptyList(),
  @SerialName("model_calls") val modelCalls: Int = 0,
  @SerialName("input_tokens") val inputTokens: Long = 0,
  @SerialName("output_tokens") val outputTokens: Long = 0,
  @SerialName("created_at") val createdAt: String,
  @SerialName("updated_at") val updatedAt: String,
  @SerialName("finished_at") val finishedAt: String? = null,
  @SerialName("parent_run_id") val parentRunId: String? = null,
  @SerialName("automation_id") val automationId: String? = null,
  /** Only in a single run's details. */
  val steps: List<StepResponse> = emptyList(),
)

@Serializable internal data class StartRunBody(val task: String)

@Serializable internal data class ApprovalBody(val approved: Boolean)

internal interface AgentApi {
  @GET("v1/tool-servers") suspend fun toolServers(): List<ToolServerResponse>

  @POST("v1/tool-servers") suspend fun addToolServer(@Body body: AddToolServerBody): ToolServerResponse

  @PATCH("v1/tool-servers/{id}")
  suspend fun updateToolServer(@Path("id") id: String, @Body body: UpdateToolServerBody): ToolServerResponse

  @POST("v1/tool-servers/{id}/refresh") suspend fun refreshToolServer(@Path("id") id: String): ToolServerResponse

  @DELETE("v1/tool-servers/{id}") suspend fun deleteToolServer(@Path("id") id: String)

  @GET("v1/agents") suspend fun agents(): List<AgentResponse>

  @POST("v1/agents") suspend fun createAgent(@Body body: AgentBody): AgentResponse

  @PATCH("v1/agents/{id}") suspend fun updateAgent(@Path("id") id: String, @Body body: AgentBody): AgentResponse

  @DELETE("v1/agents/{id}") suspend fun deleteAgent(@Path("id") id: String)

  @POST("v1/agents/{id}/runs") suspend fun startRun(@Path("id") agentId: String, @Body body: StartRunBody): RunResponse

  @GET("v1/runs") suspend fun runs(@Query("agent_id") agentId: String? = null): List<RunResponse>

  @GET("v1/runs/{id}") suspend fun run(@Path("id") id: String): RunResponse

  @POST("v1/runs/{id}/approval") suspend fun answer(@Path("id") id: String, @Body body: ApprovalBody): RunResponse

  @POST("v1/runs/{id}/stop") suspend fun stopRun(@Path("id") id: String): RunResponse

  @DELETE("v1/runs/{id}") suspend fun deleteRun(@Path("id") id: String)

  @GET("v1/approvals") suspend fun approvals(): List<RunResponse>
}
