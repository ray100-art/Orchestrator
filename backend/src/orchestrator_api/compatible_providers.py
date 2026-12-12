"""Providers that speak OpenAI's Chat Completions format, and where each one lives.

Each address is fixed here, never taken from a request, so a key can only ever go to its own
provider. Several have free tiers, which makes them a way to use the app without paying.

Checked against provider docs on 2026-12-12:
- Groq: console.groq.com/docs/openai, /docs/tool-use, /docs/models
- OpenRouter: openrouter.ai/docs/api-reference/overview, /docs/api-reference/limits (GET /key)
- DeepSeek: api-docs.deepseek.com (OpenAI format, /models, function calling)
- Mistral: docs.mistral.ai/api (chat completions, function calling, /models)
- xAI: docs.x.ai/docs/api-reference (OpenAI format, function calling, /models)
"""

from dataclasses import dataclass

from orchestrator_api.models import Provider


@dataclass(frozen=True)
class CompatibleApi:
    base_url: str
    # The address that answers 200 only for a working key. Most use the model list, but
    # OpenRouter's model list is public, so it has its own key endpoint.
    key_check_url: str
    # Whether to ask for token counts at the end of a stream with stream_options. Mistral sends
    # them without asking and refuses fields it doesn't know.
    asks_for_stream_usage: bool = True
    # Mistral wants the tool's name on each tool result as well as the call ID.
    names_tool_results: bool = False


COMPATIBLE_APIS: dict[Provider, CompatibleApi] = {
    Provider.GROQ: CompatibleApi(
        base_url="https://api.groq.com/openai/v1",
        key_check_url="https://api.groq.com/openai/v1/models",
    ),
    Provider.OPENROUTER: CompatibleApi(
        base_url="https://openrouter.ai/api/v1",
        key_check_url="https://openrouter.ai/api/v1/key",
    ),
    Provider.DEEPSEEK: CompatibleApi(
        base_url="https://api.deepseek.com",
        key_check_url="https://api.deepseek.com/models",
    ),
    Provider.MISTRAL: CompatibleApi(
        base_url="https://api.mistral.ai/v1",
        key_check_url="https://api.mistral.ai/v1/models",
        asks_for_stream_usage=False,
        names_tool_results=True,
    ),
    Provider.XAI: CompatibleApi(
        base_url="https://api.x.ai/v1",
        key_check_url="https://api.x.ai/v1/models",
    ),
}


def is_compatible(provider: Provider) -> bool:
    return provider in COMPATIBLE_APIS
