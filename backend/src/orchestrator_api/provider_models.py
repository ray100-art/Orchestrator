"""Asks a provider which chat models a key can use, and names a default for each provider.

Checked against provider docs on 2026-11-16:
- Anthropic: platform.claude.com/docs/en/about-claude/models/overview and /api/models/list
- OpenAI: developers.openai.com/api/docs/models
- Google: aistudio.google.com/docs/models and /api-reference/models/list-models
"""

import logging
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any

import httpx

from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode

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


@dataclass(frozen=True)
class ModelInfo:
    id: str
    name: str


ModelLister = Callable[[Provider, str], Awaitable[list[ModelInfo]]]


def _is_plain_model_name(model: str) -> bool:
    # The same rule chats apply, so every listed model can actually be chosen.
    return 0 < len(model) <= 200 and all(c.isalnum() or c in "-._" for c in model)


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


_LISTERS = {
    Provider.ANTHROPIC: _list_anthropic,
    Provider.OPENAI: _list_openai,
    Provider.GOOGLE: _list_google,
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
            if _is_plain_model_name(model.id) and model.id not in seen:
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
