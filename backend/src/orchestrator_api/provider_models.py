"""Asks a provider which chat models a key can use, and names a default for each provider.

Checked against provider docs on 2026-11-16:
- Anthropic: platform.claude.com/docs/en/about-claude/models/overview and /api/models/list
- OpenAI: developers.openai.com/api/docs/models
- Google: aistudio.google.com/docs/models and /api-reference/models/list-models
- OpenAI-compatible providers: see compatible_providers.py, checked on 2026-12-12
"""

import logging
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any

import httpx

from orchestrator_api.compatible_providers import COMPATIBLE_APIS, CompatibleApi
from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode, is_model_name

logger = logging.getLogger(__name__)

_ANTHROPIC_VERSION = "2026-10-21"
_TIMEOUT_SECONDS = 15
# Enough for every provider's catalogue, while bounding a misbehaving one.
_MAX_PAGES = 5

# The newest mid-priced model of each provider, as decided on 2026-11-11. When a key can't use
# it, the first model the provider lists is the default instead.
DEFAULT_MODELS = {
    Provider.ANTHROPIC: "claude-sonnet-5-5",
    Provider.OPENAI: "gpt-6.1-sol",
    Provider.GOOGLE: "gemini-3.6-flash",
    # Free or low-cost choices, decided on 2026-12-12. OpenRouter lists free models first, so
    # its first model is a free one when the preferred one isn't offered.
    Provider.GROQ: "openai/gpt-oss-120b",
    Provider.OPENROUTER: "openai/gpt-oss-120b:free",
    Provider.DEEPSEEK: "deepseek-chat",
    Provider.MISTRAL: "mistral-small-latest",
    Provider.XAI: "grok-4",
}

# OpenAI lists every model, including ones that can't chat. Their IDs give them away.
_OPENAI_CHAT_PREFIXES = ("gpt-", "chatgpt-", "o1", "o3", "o4")
_NOT_CHAT_WORDS = (
    "audio",
    "embedding",
    "image",
    "instruct",
    "live",
    "moderation",
    "realtime",
    "search",
    "transcribe",
    "tts",
    "whisper",
)


# Words in the IDs of models that can't chat, on the OpenAI-compatible providers. Unlike OpenAI's
# list, "instruct" stays allowed: there it marks chat-tuned open models.
_COMPATIBLE_NOT_CHAT_WORDS = (
    "audio",
    "embed",
    "guard",
    "image",
    "imagine",
    "moderation",
    "ocr",
    "realtime",
    "transcribe",
    "tts",
    "video",
    "whisper",
)


@dataclass(frozen=True)
class ModelInfo:
    id: str
    name: str


ModelLister = Callable[[Provider, str], Awaitable[list[ModelInfo]]]


def _text(value: object, fallback: str) -> str:
    return value if isinstance(value, str) and value.strip() else fallback


def _code_for_status(provider: Provider, response: httpx.Response) -> ProviderErrorCode:
    status = response.status_code
    if status == 401 or (
        provider is Provider.GOOGLE
        and (status == 403 or (status == 400 and "API_KEY_INVALID" in response.text))
    ):
        return ProviderErrorCode.KEY_REJECTED
    if status == 429:
        return ProviderErrorCode.RATE_LIMITED
    if status >= 500:
        return ProviderErrorCode.PROVIDER_UNAVAILABLE
    return ProviderErrorCode.PROVIDER_ERROR


async def _get(
    client: httpx.AsyncClient,
    provider: Provider,
    url: str,
    headers: dict[str, str],
    params: dict[str, Any],
) -> dict[str, Any]:
    response = await client.get(url, headers=headers, params=params)
    if response.status_code != 200:
        raise ProviderError(_code_for_status(provider, response))
    try:
        body = response.json()
    except ValueError:
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR) from None
    if not isinstance(body, dict):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    return body


async def _list_anthropic(client: httpx.AsyncClient, api_key: str) -> list[ModelInfo]:
    headers = {"x-api-key": api_key, "anthropic-version": _ANTHROPIC_VERSION}
    params: dict[str, Any] = {"limit": 1000}
    found: list[ModelInfo] = []
    for _ in range(_MAX_PAGES):
        body = await _get(
            client, Provider.ANTHROPIC, "https://api.anthropic.com/v1/models", headers, params
        )
        for item in body.get("data") or []:
            if isinstance(item, dict) and isinstance(item.get("id"), str):
                found.append(ModelInfo(item["id"], _text(item.get("display_name"), item["id"])))
        if not body.get("has_more") or not isinstance(body.get("last_id"), str):
            break
        params = {"limit": 1000, "after_id": body["last_id"]}
    # Newest first, as Anthropic lists them.
    return found


def _is_openai_chat_model(model_id: str) -> bool:
    return model_id.startswith(_OPENAI_CHAT_PREFIXES) and not any(
        word in model_id for word in _NOT_CHAT_WORDS
    )


async def _list_openai(client: httpx.AsyncClient, api_key: str) -> list[ModelInfo]:
    body = await _get(
        client,
        Provider.OPENAI,
        "https://api.openai.com/v1/models",
        {"Authorization": f"Bearer {api_key}"},
        {},
    )
    items = [
        item
        for item in body.get("data") or []
        if isinstance(item, dict)
        and isinstance(item.get("id"), str)
        and _is_openai_chat_model(item["id"])
    ]
    newest_first = sorted(
        items,
        key=lambda item: item.get("created") if isinstance(item.get("created"), int) else 0,
        reverse=True,
    )
    return [ModelInfo(item["id"], item["id"]) for item in newest_first]


async def _list_google(client: httpx.AsyncClient, api_key: str) -> list[ModelInfo]:
    # A header, not Google's ?key= example, because URLs end up in logs.
    headers = {"x-goog-api-key": api_key}
    params: dict[str, Any] = {"pageSize": 1000}
    found: list[ModelInfo] = []
    for _ in range(_MAX_PAGES):
        body = await _get(
            client,
            Provider.GOOGLE,
            "https://generativelanguage.googleapis.com/v1beta/models",
            headers,
            params,
        )
        for item in body.get("models") or []:
            if not isinstance(item, dict) or not isinstance(item.get("name"), str):
                continue
            model_id = item["name"].removeprefix("models/")
            methods = item.get("supportedGenerationMethods") or []
            if (
                model_id.startswith("gemini-")
                and "generateContent" in methods
                and not any(word in model_id for word in _NOT_CHAT_WORDS)
            ):
                found.append(ModelInfo(model_id, _text(item.get("displayName"), model_id)))
        token = body.get("nextPageToken")
        if not isinstance(token, str) or not token:
            break
        params = {"pageSize": 1000, "pageToken": token}
    return found


def _can_chat(item: dict[str, Any]) -> bool:
    model_id = item["id"].lower()
    if any(word in model_id for word in _COMPATIBLE_NOT_CHAT_WORDS):
        return False
    # Mistral says what each model can do.
    capabilities = item.get("capabilities")
    if isinstance(capabilities, dict) and capabilities.get("completion_chat") is False:
        return False
    # OpenRouter says what each model returns.
    architecture = item.get("architecture")
    if isinstance(architecture, dict):
        outputs = architecture.get("output_modalities")
        if isinstance(outputs, list) and "text" not in outputs:
            return False
    # Groq marks models that are switched off.
    return item.get("active") is not False


def _compatible_lister(provider: Provider, api: CompatibleApi):
    async def list_models(client: httpx.AsyncClient, api_key: str) -> list[ModelInfo]:
        body = await _get(
            client, provider, f"{api.base_url}/models", {"Authorization": f"Bearer {api_key}"}, {}
        )
        items = [
            item
            for item in body.get("data") or []
            if isinstance(item, dict) and isinstance(item.get("id"), str) and _can_chat(item)
        ]

        def order(item: dict[str, Any]) -> tuple[bool, int]:
            created = item.get("created") if isinstance(item.get("created"), int) else 0
            # Free models first, which matters on OpenRouter, then newest first.
            return (not item["id"].endswith(":free"), -created)

        return [
            ModelInfo(item["id"], _text(item.get("name"), item["id"]))
            for item in sorted(items, key=order)
        ]

    return list_models


_LISTERS = {
    Provider.ANTHROPIC: _list_anthropic,
    Provider.OPENAI: _list_openai,
    Provider.GOOGLE: _list_google,
    **{provider: _compatible_lister(provider, api) for provider, api in COMPATIBLE_APIS.items()},
}


def create_model_lister(transport: httpx.AsyncBaseTransport | None = None) -> ModelLister:
    async def list_models(provider: Provider, api_key: str) -> list[ModelInfo]:
        try:
            # No redirects, so a key can only ever be sent to the addresses above.
            async with httpx.AsyncClient(
                transport=transport, timeout=_TIMEOUT_SECONDS, follow_redirects=False
            ) as client:
                models = await _LISTERS[provider](client, api_key)
        except httpx.HTTPError as error:
            # The type only: error text could repeat request details.
            logger.warning("Model list for %s failed: %s", provider.value, type(error).__name__)
            raise ProviderError(ProviderErrorCode.NETWORK_ERROR) from None
        except ProviderError as error:
            logger.warning("Model list for %s failed with %s", provider.value, error.code.value)
            raise
        seen: set[str] = set()
        unique = []
        for model in models:
            if is_model_name(model.id) and model.id not in seen:
                seen.add(model.id)
                unique.append(model)
        return unique

    return list_models


def default_model(provider: Provider, models: list[ModelInfo]) -> str | None:
    ids = [model.id for model in models]
    preferred = DEFAULT_MODELS[provider]
    if preferred in ids:
        return preferred
    return ids[0] if ids else None
