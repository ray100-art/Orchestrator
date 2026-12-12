package com.orchestrator.app.data.mock

/** [keyHelp] says where to get a key and what it costs, as of December 2026. */
enum class Provider(val label: String, val initial: String, val sampleModel: String, val keyHelp: String) {
  CLAUDE("Claude", "C", "Sample Claude model", "Get a key at console.anthropic.com. You pay per use."),
  CHATGPT("ChatGPT", "G", "Sample ChatGPT model", "Get a key at platform.openai.com. You pay per use."),
  GEMINI("Gemini", "Ge", "Sample Gemini model", "Get a key at aistudio.google.com. It has a free tier."),
  GROQ("Groq", "Gq", "Sample Groq model", "Get a key at console.groq.com. It has a free tier with fast open models."),
  OPENROUTER(
    "OpenRouter",
    "OR",
    "Sample OpenRouter model",
    "Get a key at openrouter.ai. One key reaches hundreds of models, and those marked “free” cost nothing.",
  ),
  DEEPSEEK("DeepSeek", "DS", "Sample DeepSeek model", "Get a key at platform.deepseek.com. You pay per use, at low prices."),
  MISTRAL("Mistral", "M", "Sample Mistral model", "Get a key at console.mistral.ai. It has a free tier."),
  XAI("Grok", "X", "Sample Grok model", "Get a key from xAI at console.x.ai. You pay per use."),
}

enum class MessageRole { USER, ASSISTANT, HANDOFF }

data class Message(
  val id: String,
  val role: MessageRole,
  val text: String,
  val provider: Provider? = null,
  val costCents: Int = 0,
  val streaming: Boolean = false,
  val stopped: Boolean = false,
  val failed: Boolean = false,
)

data class Chat(
  val id: String,
  val title: String,
  val provider: Provider,
  val updated: String,
  val messages: List<Message>,
  /** The provider whose data export this chat came from, or null for chats started here. */
  val importedFrom: Provider? = null,
)

/** Saved, valid or not. Holds only what the real API returns: never the full key. */
enum class KeyStatus(val label: String) {
  VALID("Working"),
  UNCHECKED("Not checked yet"),
  INVALID("Rejected by provider"),
}

data class ProviderKey(val provider: Provider, val lastFour: String, val status: KeyStatus, val checked: String)

sealed interface SaveKeyResult {
  data class Saved(val status: KeyStatus) : SaveKeyResult

  data class Rejected(val message: String) : SaveKeyResult

  data class Failed(val message: String) : SaveKeyResult
}

data class CompareAnswer(val provider: Provider, val text: String, val costCents: Int, val seconds: Float)

data class MockState(
  val offline: Boolean,
  val chats: List<Chat>,
  val keys: List<ProviderKey>,
  val monthlyLimitCents: Int,
  val spentByProviderCents: Map<Provider, Int>,
) {
  val totalSpentCents: Int get() = spentByProviderCents.values.sum()

  fun usableKey(provider: Provider): ProviderKey? =
    keys.firstOrNull { it.provider == provider && it.status != KeyStatus.INVALID }

  fun chat(id: String): Chat? = chats.firstOrNull { it.id == id }

}

fun Int.asDollars(): String = "$%d.%02d".format(this / 100, this % 100)
