package com.orchestrator.app.data.automation

import com.orchestrator.app.data.agent.RunResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path

// Shapes from backend/src/orchestrator_api/automations_api.py.

@Serializable
internal data class AutomationResponse(
  val id: String,
  val name: String,
  @SerialName("agent_id") val agentId: String,
  @SerialName("agent_name") val agentName: String,
  val task: String,
  val enabled: Boolean,
  val trigger: String,
  @SerialName("schedule_days") val scheduleDays: List<Int> = emptyList(),
  @SerialName("schedule_time") val scheduleTime: String = "08:00",
  val timezone: String = "UTC",
  @SerialName("has_webhook") val hasWebhook: Boolean = false,
  @SerialName("next_run_at") val nextRunAt: String? = null,
  @SerialName("last_triggered_at") val lastTriggeredAt: String? = null,
  @SerialName("last_skip") val lastSkip: String? = null,
  @SerialName("webhook_path") val webhookPath: String? = null,
  val runs: List<RunResponse> = emptyList(),
)

@Serializable
internal data class AutomationBody(
  val name: String,
  @SerialName("agent_id") val agentId: String,
  val task: String,
  val enabled: Boolean,
  val trigger: String,
  @SerialName("schedule_days") val scheduleDays: List<Int>,
  @SerialName("schedule_time") val scheduleTime: String,
  val timezone: String,
)

@Serializable internal data class EnabledBody(val enabled: Boolean)

@Serializable internal data class DraftRequestBody(val description: String, val provider: String, val model: String)

@Serializable
internal data class DraftBody(
  val name: String,
  val task: String,
  @SerialName("agent_id") val agentId: String? = null,
  val trigger: String,
  @SerialName("schedule_days") val scheduleDays: List<Int> = emptyList(),
  @SerialName("schedule_time") val scheduleTime: String = "08:00",
  val explanation: String = "",
)

@Serializable internal data class DraftResponseBody(val draft: DraftBody? = null, val question: String? = null)

internal interface AutomationApi {
  @GET("v1/automations") suspend fun automations(): List<AutomationResponse>

  @GET("v1/automations/{id}") suspend fun automation(@Path("id") id: String): AutomationResponse

  @POST("v1/automations") suspend fun create(@Body body: AutomationBody): AutomationResponse

  @PATCH("v1/automations/{id}") suspend fun update(@Path("id") id: String, @Body body: AutomationBody): AutomationResponse

  @PATCH("v1/automations/{id}") suspend fun setEnabled(@Path("id") id: String, @Body body: EnabledBody): AutomationResponse

  @POST("v1/automations/{id}/run") suspend fun runNow(@Path("id") id: String): RunResponse

  @POST("v1/automations/{id}/webhook") suspend fun newWebhook(@Path("id") id: String): AutomationResponse

  @DELETE("v1/automations/{id}") suspend fun delete(@Path("id") id: String)

  @POST("v1/automations/draft") suspend fun draft(@Body body: DraftRequestBody): DraftResponseBody
}
