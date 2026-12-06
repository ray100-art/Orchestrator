package com.orchestrator.app.data.automation

import com.orchestrator.app.data.agent.AgentRun
import com.orchestrator.app.data.agent.agentError
import com.orchestrator.app.data.chat.ChatError
import java.util.TimeZone

enum class AutomationTrigger(val apiName: String, val label: String) {
  SCHEDULE("schedule", "On a schedule"),
  WEBHOOK("webhook", "When a webhook is called");

  companion object {
    fun fromApi(name: String): AutomationTrigger? = entries.firstOrNull { it.apiName == name }
  }
}

/** Days of the week as the server counts them: 0 is Monday, 6 is Sunday. */
val DAY_NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

data class AutomationInfo(
  val id: String,
  val name: String,
  val agentId: String,
  val agentName: String,
  val task: String,
  val enabled: Boolean,
  val trigger: AutomationTrigger,
  val days: Set<Int>,
  /** HH:MM, in [timezone]. */
  val time: String,
  val timezone: String,
  val hasWebhook: Boolean,
  /** ISO times from the server, in UTC. */
  val nextRunAt: String?,
  val lastTriggeredAt: String?,
  /** Why the last trigger didn't start a run, as a fixed code. */
  val lastSkip: String?,
  /** Its latest runs. Only filled in for a single automation's details. */
  val runs: List<AgentRun> = emptyList(),
) {
  fun toDraft() = AutomationDraft(name, agentId, task, trigger, days, time, timezone, enabled)
}

data class AutomationDraft(
  val name: String = "",
  val agentId: String? = null,
  val task: String = "",
  val trigger: AutomationTrigger = AutomationTrigger.SCHEDULE,
  val days: Set<Int> = WEEKDAYS,
  val time: String = "08:00",
  val timezone: String = TimeZone.getDefault().id,
  val enabled: Boolean = true,
) {
  val canSave: Boolean
    get() =
      name.isNotBlank() &&
        agentId != null &&
        task.isNotBlank() &&
        (trigger == AutomationTrigger.WEBHOOK || days.isNotEmpty())

  companion object {
    val WEEKDAYS = setOf(0, 1, 2, 3, 4)
  }
}

/** What drafting from a description gave: a draft to review, or a question back. */
sealed interface DraftOutcome {
  data class Proposed(val draft: AutomationDraft, val explanation: String) : DraftOutcome

  data class Question(val text: String) : DraftOutcome
}

/** A saved automation, with its webhook address when one was just made. It's shown only then. */
data class SavedAutomation(val automation: AutomationInfo, val webhookUrl: String?)

/** When a schedule runs, in a few words, such as "Weekdays at 07:30". */
fun scheduleText(days: Set<Int>, time: String): String {
  val which =
    when (days) {
      (0..6).toSet() -> "Every day"
      AutomationDraft.WEEKDAYS -> "Weekdays"
      setOf(5, 6) -> "Weekends"
      else -> days.sorted().joinToString { DAY_NAMES[it].take(3) }
    }
  return "$which at $time"
}

fun AutomationInfo.triggerText(): String =
  when (trigger) {
    AutomationTrigger.SCHEDULE -> scheduleText(days, time)
    AutomationTrigger.WEBHOOK -> "When its webhook is called"
  }

/** Why the last trigger didn't start a run, in words. */
fun skipText(code: String): String =
  when (code) {
    "still_running" -> "Skipped last time: the run before it was still working or waiting for you."
    "too_many_runs" -> "Skipped last time: three runs were already working."
    "key_missing", "no_key" -> "Skipped last time: there's no API key for the agent's provider."
    "budget_reached" -> "Skipped last time: the agent had used its token budget for the month."
    "agent_gone" -> "Skipped last time: its agent was deleted."
    else -> "Skipped last time."
  }

/** Wording for an automation's codes, falling back to the agent wording. */
fun automationError(code: String?, providerName: String = "The provider"): ChatError =
  when (code) {
    "still_running" -> ChatError("Its last run is still working or waiting for you. Try again when it's done.", canRetry = true)
    "automation_not_found" -> ChatError("This automation was deleted.", canRetry = false)
    "too_many_automations" -> ChatError("You have 20 automations, the most allowed. Delete one first.", canRetry = false)
    "automation_off" -> ChatError("This automation is off.", canRetry = false)
    else -> agentError(code, providerName)
  }
