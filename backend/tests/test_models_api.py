"""The models endpoint, against a real database and a simulated provider."""

import asyncio
import base64
import logging
from collections.abc import Iterator

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import text
from sqlalchemy.ext.asyncio import create_async_engine
from sqlalchemy.pool import NullPool

from orchestrator_api.config import Settings
from orchestrator_api.google_auth import GoogleIdentity
from orchestrator_api.main import create_app
from orchestrator_api.models import Provider
from orchestrator_api.models_api import ModelCache
from orchestrator_api.provider_checks import KeyCheckResult
from orchestrator_api.provider_models import ModelInfo
from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode
from orchestrator_api.rate_limit import RateLimiter

KEY = "MARKER-models-key-1234"
OTHER_KEY = "MARKER-models-key-5678"


async def fake_google(token: str) -> GoogleIdentity:
    return GoogleIdentity(subject=token, email=f"{token}@example.com", name=None)


async def accept_any_key(provider: Provider, api_key: str) -> KeyCheckResult:
    return KeyCheckResult.VALID


class FakeLister:
    def __init__(self) -> None:
        self.calls: list[tuple[Provider, str]] = []
        self.failures: dict[Provider, ProviderErrorCode] = {}

    async def __call__(self, provider: Provider, api_key: str) -> list[ModelInfo]:
        self.calls.append((provider, api_key))
        if provider in self.failures:
            raise ProviderError(self.failures[provider])
        return {
            Provider.ANTHROPIC: [
                ModelInfo("claude-opus-5-5", "Claude Opus 5.5"),
                ModelInfo("claude-sonnet-5-5", "Claude Sonnet 5.5"),
            ],
            Provider.OPENAI: [ModelInfo("gpt-6-luna", "gpt-6-luna")],
            Provider.GOOGLE: [ModelInfo("gemini-3.6-flash", "Gemini 3.6 Flash")],
        }[provider]


class Clock:
    def __init__(self) -> None:
        self.now = 0.0

    def __call__(self) -> float:
        return self.now


def run_sql(url: str, statement) -> None:
    async def go():
        engine = create_async_engine(url, poolclass=NullPool)
        try:
            async with engine.begin() as connection:
                await connection.execute(statement)
        finally:
            await engine.dispose()

    asyncio.run(go())


@pytest.fixture
def lister() -> FakeLister:
    return FakeLister()


@pytest.fixture
def clock() -> Clock:
    return Clock()


@pytest.fixture
def client(test_database_url: str, lister: FakeLister, clock: Clock) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    settings = Settings(
        _env_file=None,
        environment="test",
        database_url=test_database_url,
        master_keys=f"1:{base64.b64encode(bytes(32)).decode()}",
        active_master_key_version=1,
        access_token_secret="test-access-token-secret-at-least-32-bytes",
    )
    app = create_app(
        settings, google_verifier=fake_google, key_checker=accept_any_key, model_lister=lister
    )
    app.state.model_cache = ModelCache(clock=clock)
    with TestClient(app) as test_client:
        yield test_client


def sign_in(client: TestClient, person: str = "person") -> dict[str, str]:
    response = client.post("/v1/auth/google", json={"id_token": person})
    return {"Authorization": f"Bearer {response.json()['access_token']}"}


def save(client: TestClient, headers: dict[str, str], provider: str, key: str = KEY) -> None:
    response = client.put(f"/v1/provider-keys/{provider}", headers=headers, json={"api_key": key})
    assert response.status_code == 200


def providers(client: TestClient, headers: dict[str, str]) -> dict[str, dict]:
    response = client.get("/v1/models", headers=headers)
    assert response.status_code == 200, response.text
    return {item["provider"]: item for item in response.json()["providers"]}


def test_lists_models_for_each_saved_key(client: TestClient, lister: FakeLister) -> None:
    headers = sign_in(client)
    save(client, headers, "anthropic")
    save(client, headers, "openai")

    result = providers(client, headers)
    # Every provider is listed, with or without a key.
    assert list(result) == [provider.value for provider in Provider]
    assert result["groq"]["status"] == "key_missing"
    assert result["anthropic"] == {
        "provider": "anthropic",
        "status": "ok",
        "error_code": None,
        "default_model": "claude-sonnet-5-5",
        "models": [
            {"id": "claude-opus-5-5", "name": "Claude Opus 5.5"},
            {"id": "claude-sonnet-5-5", "name": "Claude Sonnet 5.5"},
        ],
    }
    # The chosen default isn't available to this key, so the first listed model is used.
    assert result["openai"]["default_model"] == "gpt-6-luna"
    assert result["google"] == {
        "provider": "google",
        "status": "key_missing",
        "error_code": None,
        "default_model": None,
        "models": [],
    }
    assert sorted(lister.calls) == [(Provider.ANTHROPIC, KEY), (Provider.OPENAI, KEY)]


def test_lists_are_reused_for_a_while(client: TestClient, lister: FakeLister, clock: Clock) -> None:
    headers = sign_in(client)
    save(client, headers, "google")
    providers(client, headers)
    providers(client, headers)
    assert len(lister.calls) == 1

    clock.now += 10 * 60 + 1
    providers(client, headers)
    assert len(lister.calls) == 2


def test_a_new_key_is_listed_afresh(client: TestClient, lister: FakeLister) -> None:
    headers = sign_in(client)
    save(client, headers, "google")
    providers(client, headers)
    save(client, headers, "google", OTHER_KEY)
    providers(client, headers)
    assert lister.calls == [(Provider.GOOGLE, KEY), (Provider.GOOGLE, OTHER_KEY)]


def test_one_provider_failing_doesnt_hide_the_others(
    client: TestClient, lister: FakeLister
) -> None:
    headers = sign_in(client)
    save(client, headers, "anthropic")
    save(client, headers, "google")
    lister.failures[Provider.ANTHROPIC] = ProviderErrorCode.KEY_REJECTED

    result = providers(client, headers)
    assert result["anthropic"] == {
        "provider": "anthropic",
        "status": "error",
        "error_code": "key_rejected",
        "default_model": None,
        "models": [],
    }
    assert result["google"]["status"] == "ok"

    # Failures aren't kept, so fixing the problem shows up straight away.
    del lister.failures[Provider.ANTHROPIC]
    assert providers(client, headers)["anthropic"]["status"] == "ok"


def test_only_your_own_keys_are_used(client: TestClient, lister: FakeLister) -> None:
    owner = sign_in(client, "owner")
    save(client, owner, "anthropic")
    other = sign_in(client, "other")
    result = providers(client, other)
    assert {item["status"] for item in result.values()} == {"key_missing"}
    assert lister.calls == []


def test_signed_out_requests_are_refused(client: TestClient) -> None:
    assert client.get("/v1/models").status_code == 401


def test_listing_is_rate_limited(client: TestClient) -> None:
    # A frozen clock, so a slow machine can't let early requests drop out of the window.
    client.app.state.models_rate_limiter = RateLimiter(
        limit=30, window_seconds=60, clock=lambda: 0.0
    )
    headers = sign_in(client)
    statuses = [client.get("/v1/models", headers=headers).status_code for _ in range(31)]
    assert statuses[:30] == [200] * 30
    assert statuses[30] == 429


def test_keys_stay_out_of_responses_and_logs(
    client: TestClient, caplog: pytest.LogCaptureFixture
) -> None:
    with caplog.at_level(logging.DEBUG):
        headers = sign_in(client)
        save(client, headers, "openai")
        response = client.get("/v1/models", headers=headers)
    assert KEY not in response.text
    assert KEY not in caplog.text
