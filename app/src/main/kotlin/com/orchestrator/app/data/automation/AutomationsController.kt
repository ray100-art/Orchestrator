package com.orchestrator.app.data.automation

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.chat.ChatError
import com.orchestrator.app.data.chat.ChatFailure
import com.orchestrator.app.data.chat.ChatResult
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A webhook address that was just made. It can't be fetched again, so it's kept until dismissed. */
data class WebhookAddress(val automationId: String, val url: String)

data class AutomationsState(
  val automations: List<AutomationInfo> = emptyList(),
  /** True until the first load has finished or failed. */
  val loading: Boolean = true,
  val loadError: ChatError? = null,
  /** Automations opened on screen, with their runs, by ID. */
  val details: Map<String, AutomationInfo> = emptyMap(),
  val busy: Boolean = false,
  val notice: ChatError? = null,
  val webhook: WebhookAddress? = null,
  /** A description is being turned into a draft. */
  val drafting: Boolean = false,
  /** The latest draft or question, until the edit screen takes it. */
  val proposal: DraftOutcome? = null,
) {
  /** The automation with its runs when it has been opened, else its summary. */
  fun automation(id: String): AutomationInfo? = details[id] ?: automations.firstOrNull { it.id == id }
}

class AutomationsController(
  private val gateway: () -> AutomationGateway,
  private val scope: CoroutineScope,
  private val onSessionEnded: () -> Unit,
) {
  private val _state = MutableStateFlow(AutomationsState())
  val state: StateFlow<AutomationsState> = _state.asStateFlow()

  fun reset() {
    _state.value = AutomationsState()
  }

  fun clearNotice() = _state.update { it.copy(notice = null) }

  fun dismissWebhook() = _state.update { it.copy(webhook = null) }

  /** Asks the model to draft an automation. The result arrives as [AutomationsState.proposal]. */
  fun draft(description: String, provider: Provider, model: String) {
    if (description.isBlank() || _state.value.drafting) return
    _state.update { it.copy(drafting = true, notice = null, proposal = null) }
    scope.launch {
      val result = gateway().draft(description, provider, model)
      _state.update { it.copy(drafting = false) }
      when (result) {
        is ChatResult.Ok -> _state.update { it.copy(proposal = result.value) }
        is ChatResult.Failed ->
          if (!ended(result.failure)) _state.update { it.copy(notice = actionError(result.failure, provider.label)) }
      }
    }
  }

  /** The edit screen has put a draft into its fields. A question stays until the next draft. */
  fun takeDraft() = _state.update { state -> if (state.proposal is DraftOutcome.Proposed) state.copy(proposal = null) else state }

  fun refresh() {
    scope.launch {
      when (val result = gateway().automations()) {
        is ChatResult.Ok -> _state.update { it.copy(automations = result.value, loading = false, loadError = null) }
        is ChatResult.Failed ->
          if (!ended(result.failure)) _state.update { it.copy(loading = false, loadError = loadError(result.failure)) }
      }
    }
  }

  /** Loads one automation with its latest runs. */
  fun open(id: String) {
    scope.launch {
      when (val result = gateway().automation(id)) {
        is ChatResult.Ok -> remember(result.value)
        is ChatResult.Failed ->
          if (!ended(result.failure)) {
            if (result.failure.code == "automation_not_found") forget(id)
            _state.update { it.copy(notice = automationError(result.failure.code)) }
          }
      }
    }
  }

  fun save(id: String?, draft: AutomationDraft, onSaved: (AutomationInfo) -> Unit) =
    act({ gateway().save(id, draft) }) { saved ->
      remember(saved.automation, keepRuns = true)
      saved.webhookUrl?.let { url -> _state.update { it.copy(webhook = WebhookAddress(saved.automation.id, url)) } }
      onSaved(saved.automation)
    }

  fun setEnabled(id: String, enabled: Boolean) =
    act({ gateway().setEnabled(id, enabled) }) { remember(it, keepRuns = true) }

  fun runNow(id: String, onStarted: (String) -> Unit) =
    act({ gateway().runNow(id) }) { run ->
      _state.update { state ->
        val shown = state.details[id] ?: return@update state
        state.copy(details = state.details + (id to shown.copy(runs = listOf(run) + shown.runs)))
      }
      onStarted(run.id)
    }

  fun newWebhook(id: String) =
    act({ gateway().newWebhook(id) }) { saved ->
      saved.webhookUrl?.let { url -> _state.update { it.copy(webhook = WebhookAddress(id, url)) } }
    }

  fun delete(id: String, onDeleted: () -> Unit) =
    act({ gateway().delete(id) }) {
      forget(id)
      onDeleted()
    }

  private fun remember(automation: AutomationInfo, keepRuns: Boolean = false) =
    _state.update { state ->
      val runs = if (keepRuns) state.details[automation.id]?.runs.orEmpty() else automation.runs
      val summary = automation.copy(runs = emptyList())
      val known = state.automations.any { it.id == automation.id }
      state.copy(
        automations = if (known) state.automations.map { if (it.id == automation.id) summary else it } else state.automations + summary,
        details = state.details + (automation.id to automation.copy(runs = runs)),
      )
    }

  private fun forget(id: String) =
    _state.update { state ->
      state.copy(
        automations = state.automations.filterNot { it.id == id },
        details = state.details - id,
        webhook = state.webhook?.takeIf { it.automationId != id },
      )
    }

  private fun <T> act(request: suspend () -> ChatResult<T>, onOk: (T) -> Unit) {
    if (_state.value.busy) return
    _state.update { it.copy(busy = true, notice = null) }
    scope.launch {
      val result = request()
      _state.update { it.copy(busy = false) }
      when (result) {
        is ChatResult.Ok -> onOk(result.value)
        is ChatResult.Failed -> if (!ended(result.failure)) _state.update { it.copy(notice = actionError(result.failure)) }
      }
    }
  }

  private fun ended(failure: ChatFailure): Boolean {
    if (failure.reason != FailReason.SESSION_ENDED) return false
    reset()
    onSessionEnded()
    return true
  }

  private fun loadError(failure: ChatFailure): ChatError =
    if (failure.reason == FailReason.OFFLINE) {
      ChatError("You're offline. Automations will load when you're back online.", canRetry = true)
    } else {
      automationError(failure.code)
    }

  private fun actionError(failure: ChatFailure, providerName: String = "The provider"): ChatError =
    when {
      failure.reason == FailReason.OFFLINE -> ChatError("You're offline. Try again when you're back online.", canRetry = true)
      failure.code == "too_fast" -> ChatError("That was a lot of requests at once. Wait a moment, then try again.", canRetry = true)
      else -> automationError(failure.code, providerName)
    }
}
