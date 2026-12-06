package com.orchestrator.app.data.chat

/** What went wrong, in the app's own words. The provider's text is never shown. */
data class ChatError(
  val message: String,
  /** Whether trying the same thing again could work. */
  val canRetry: Boolean,
  /** The person must fix their key in Settings before this can work. */
  val needsKey: Boolean = false,
) {
  companion object {
    /** Wording for every code the backend sends, from `ChatErrorCode` and `ProviderErrorCode`. */
    fun forCode(code: String?, providerName: String = "The provider"): ChatError =
      when (code) {
        "key_missing" -> ChatError("Add your $providerName API key in Settings to chat.", canRetry = false, needsKey = true)
        "key_rejected" ->
          ChatError("$providerName didn't accept your API key. Check it in Settings.", canRetry = false, needsKey = true)
        "out_of_credit" ->
          ChatError(
            "Your $providerName account is out of credit. Add credit with $providerName, then try again.",
            canRetry = true,
          )
        "rate_limited" -> ChatError("$providerName is busy or you've hit its rate limit. Wait a moment, then try again.", canRetry = true)
        "model_unavailable" ->
          ChatError("This model isn't available to your key any more. Pick another model.", canRetry = false)
        "chat_too_long" ->
          ChatError(
            "This chat is now too long for the model. Start a new chat, or pick a model that takes longer chats.",
            canRetry = false,
          )
        "request_rejected" -> ChatError("$providerName refused this request. Try rewording your message.", canRetry = true)
        "provider_unavailable" -> ChatError("$providerName isn't responding right now. Try again shortly.", canRetry = true)
        "network_error" -> ChatError("The connection to $providerName dropped before the reply finished.", canRetry = true)
        "provider_error" -> ChatError("$providerName sent a reply this app couldn't read. Try again.", canRetry = true)
        "blocked" -> ChatError("$providerName blocked this reply under its safety rules.", canRetry = false)
        "time_limit" -> ChatError("The reply took more than 10 minutes, so it was stopped.", canRetry = true)
        "interrupted" -> ChatError("The server restarted while writing this reply.", canRetry = true)
        "reply_in_progress" -> ChatError("A reply is still being written in this chat. Wait for it to finish.", canRetry = true)
        "too_many_replies" -> ChatError("Three replies are already being written. Wait for one to finish.", canRetry = true)
        "chat_not_found" -> ChatError("This chat was deleted.", canRetry = false)
        "message_not_found" -> ChatError("That message no longer exists. Reload the chat.", canRetry = false)
        "message_id_in_use" -> ChatError("This message couldn't be sent. Try again.", canRetry = true)
        "too_fast" -> ChatError("You're sending messages very quickly. Wait a moment, then try again.", canRetry = true)
        "export_too_large" ->
          ChatError("This export is larger than 100 MB, so it can't be imported.", canRetry = false)
        "not_an_export" ->
          ChatError(
            "This file isn't a chat export from that app. Choose the zip file from its data export email.",
            canRetry = false,
          )
        "export_damaged" -> ChatError("This file is damaged. Download the export again.", canRetry = false)
        "import_in_progress" -> ChatError("This export is already being imported. Wait a moment.", canRetry = true)
        "file_unreadable" -> ChatError("This file couldn't be opened on your phone.", canRetry = false)
        OFFLINE -> ChatError("You're offline. Your message wasn't sent.", canRetry = true)
        SESSION_ENDED -> ChatError("You've been signed out. Sign in again to continue.", canRetry = false)
        else -> ChatError("Something went wrong on the server. Try again shortly.", canRetry = true)
      }

    /** App-side codes, for failures that never reached the server. */
    const val OFFLINE = "app_offline"
    const val SESSION_ENDED = "app_session_ended"
  }
}

/** A short note under a reply that finished, or null if there's nothing to say. */
fun replyNote(message: ChatMessage, providerName: String): String? =
  when {
    message.role != Role.ASSISTANT -> null
    message.status == ReplyStatus.STOPPED && message.errorCode == "time_limit" ->
      ChatError.forCode("time_limit").message
    message.status == ReplyStatus.STOPPED -> "Stopped"
    message.status == ReplyStatus.COMPLETE && message.errorCode == "cut_short" ->
      "Cut short: the reply reached the model's length limit."
    message.status == ReplyStatus.FAILED -> ChatError.forCode(message.errorCode, providerName).message
    else -> null
  }
