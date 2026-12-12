"""Listing a key's models, with a simulated network."""

import logging

import httpx
import pytest

from orchestrator_api.models import Provider
from orchestrator_api.provider_models import (
    DEFAULT_MODELS,
    ModelInfo,
    create_model_lister,
    default_model,
)
from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode

pytestmark = pytest.mark.anyio

KEY = "MARKER-provider-key-1234"


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


async def list_with(provider: Provider, respond) -> list[ModelInfo]:
    return await create_model_lister(httpx.MockTransport(respond))(provider, KEY)


async def test_anthropic_lists_every_page_with_display_names() -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        if "after_id" not in request.url.params:
            return httpx.Response(
                200,
                json={
                    "data": [{"id": "claude-new", "display_name": "Claude New"}],
                    "has_more": True,
                    "last_id": "claude-new",
                },
            )
        return httpx.Response(
            200, json={"data": [{"id": "claude-old", "display_name": ""}], "has_more": False}
        )

    models = await list_with(Provider.ANTHROPIC, respond)
    assert models == [ModelInfo("claude-new", "Claude New"), ModelInfo("claude-old", "claude-old")]
    assert seen[0].url.copy_with(query=None) == "https://api.anthropic.com/v1/models"
    assert seen[0].headers["x-api-key"] == KEY
    assert seen[0].headers["anthropic-version"] == "2026-10-21"
    assert seen[1].url.params["after_id"] == "claude-new"


async def test_openai_keeps_only_chat_models_newest_first() -> None:
    def respond(request: httpx.Request) -> httpx.Response:
        assert request.headers["authorization"] == f"Bearer {KEY}"
        ids_and_times = [
            ("gpt-6.1-sol", 300),
            ("gpt-6-luna", 400),
            ("gpt-image-2", 500),
            ("gpt-realtime-2", 500),
            ("gpt-transcribe", 500),
            ("text-embedding-3-large", 500),
            ("omni-moderation-latest", 500),
            ("tts-1", 500),
            ("dall-e-3", 500),
            ("o4-mini", 100),
        ]
        return httpx.Response(
            200, json={"data": [{"id": i, "created": t} for i, t in ids_and_times]}
        )

    models = await list_with(Provider.OPENAI, respond)
    assert [model.id for model in models] == ["gpt-6-luna", "gpt-6.1-sol", "o4-mini"]


async def test_google_keeps_gemini_chat_models_and_keeps_the_key_out_of_the_url() -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        if "pageToken" not in request.url.params:
            return httpx.Response(
                200,
                json={
                    "models": [
                        {
                            "name": "models/gemini-3.6-flash",
                            "displayName": "Gemini 3.6 Flash",
                            "supportedGenerationMethods": ["generateContent", "countTokens"],
                        },
                        {
                            "name": "models/gemini-embedding-2",
                            "supportedGenerationMethods": ["embedContent"],
                        },
                        {
                            "name": "models/gemini-3-flash-image",
                            "supportedGenerationMethods": ["generateContent"],
                        },
                    ],
                    "nextPageToken": "page-2",
                },
            )
        return httpx.Response(
            200,
            json={
                "models": [
                    {
                        "name": "models/gemini-3.8-flash",
                        "supportedGenerationMethods": ["generateContent"],
                    },
                    {"name": "models/imagen-5", "supportedGenerationMethods": ["predict"]},
                ]
            },
        )

    models = await list_with(Provider.GOOGLE, respond)
    assert models == [
        ModelInfo("gemini-3.6-flash", "Gemini 3.6 Flash"),
        ModelInfo("gemini-3.8-flash", "gemini-3.8-flash"),
    ]
    assert all(KEY not in str(request.url) for request in seen)
    assert seen[0].headers["x-goog-api-key"] == KEY
    assert seen[1].url.params["pageToken"] == "page-2"


async def test_odd_and_repeated_model_ids_are_dropped() -> None:
    def respond(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "data": [
                    {"id": "claude-a"},
                    {"id": "claude-a"},
                    {"id": "../claude"},
                    {"id": "claude b"},
                    {"id": 7},
                    "junk",
                ],
                "has_more": False,
            },
        )

    assert [model.id for model in await list_with(Provider.ANTHROPIC, respond)] == ["claude-a"]


async def test_endless_paging_is_bounded() -> None:
    calls = 0

    def respond(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        return httpx.Response(
            200, json={"data": [{"id": f"m-{calls}"}], "has_more": True, "last_id": f"m-{calls}"}
        )

    models = await list_with(Provider.ANTHROPIC, respond)
    assert calls == 5
    assert len(models) == 5


@pytest.mark.parametrize(
    ("provider", "status", "body", "expected"),
    [
        (Provider.ANTHROPIC, 401, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.OPENAI, 401, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.GOOGLE, 403, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.GOOGLE, 400, "API_KEY_INVALID", ProviderErrorCode.KEY_REJECTED),
        (Provider.OPENAI, 403, "", ProviderErrorCode.PROVIDER_ERROR),
        (Provider.ANTHROPIC, 429, "", ProviderErrorCode.RATE_LIMITED),
        (Provider.GOOGLE, 503, "", ProviderErrorCode.PROVIDER_UNAVAILABLE),
        (Provider.OPENAI, 200, "not json", ProviderErrorCode.PROVIDER_ERROR),
        (Provider.OPENAI, 302, "", ProviderErrorCode.PROVIDER_ERROR),
    ],
)
async def test_failures_become_fixed_codes(
    provider: Provider, status: int, body: str, expected: ProviderErrorCode
) -> None:
    with pytest.raises(ProviderError) as caught:
        await list_with(provider, lambda request: httpx.Response(status, text=body))
    assert caught.value.code is expected


async def test_network_failures_and_logs(caplog: pytest.LogCaptureFixture) -> None:
    def fail(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError(f"failed sending {KEY}")

    with caplog.at_level(logging.DEBUG), pytest.raises(ProviderError) as caught:
        await list_with(Provider.OPENAI, fail)
    assert caught.value.code is ProviderErrorCode.NETWORK_ERROR
    assert "ConnectError" in caplog.text
    assert KEY not in caplog.text


def test_the_default_is_the_chosen_model_when_the_key_can_use_it() -> None:
    models = [ModelInfo("other", "Other"), ModelInfo(DEFAULT_MODELS[Provider.OPENAI], "Sol")]
    assert default_model(Provider.OPENAI, models) == "gpt-6.1-sol"
    assert default_model(Provider.OPENAI, models[:1]) == "other"
    assert default_model(Provider.OPENAI, []) is None


def test_defaults_are_the_mid_priced_models() -> None:
    assert DEFAULT_MODELS == {
        Provider.ANTHROPIC: "claude-sonnet-5-5",
        Provider.OPENAI: "gpt-6.1-sol",
        Provider.GOOGLE: "gemini-3.6-flash",
        Provider.GROQ: "openai/gpt-oss-120b",
        Provider.OPENROUTER: "openai/gpt-oss-120b:free",
        Provider.DEEPSEEK: "deepseek-chat",
        Provider.MISTRAL: "mistral-small-latest",
        Provider.XAI: "grok-4",
    }
