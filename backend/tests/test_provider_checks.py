"""The real key checker, with a simulated network."""

import logging

import httpx
import pytest

from orchestrator_api.models import Provider
from orchestrator_api.provider_checks import KeyCheckResult, create_key_checker

pytestmark = pytest.mark.anyio

KEY = "MARKER-provider-key-1234"


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def responding(status: int, body: str = "") -> httpx.MockTransport:
    return httpx.MockTransport(lambda request: httpx.Response(status, text=body))


async def check(provider: Provider, transport: httpx.AsyncBaseTransport) -> KeyCheckResult:
    return await create_key_checker(transport)(provider, KEY)


@pytest.mark.parametrize(
    ("provider", "url", "headers"),
    [
        (
            Provider.ANTHROPIC,
            "https://api.anthropic.com/v1/models?limit=1",
            {"authorization": f"Bearer {KEY}", "anthropic-version": "2026-10-21"},
        ),
        (
            Provider.OPENAI,
            "https://api.openai.com/v1/models",
            {"authorization": f"Bearer {KEY}"},
        ),
        (
            Provider.GOOGLE,
            "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1",
            {"x-goog-api-key": KEY},
        ),
    ],
)
async def test_sends_a_read_only_call_with_the_key_only_in_a_header(
    provider: Provider, url: str, headers: dict[str, str]
) -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200)

    assert await check(provider, httpx.MockTransport(respond)) is KeyCheckResult.VALID
    assert len(seen) == 1
    assert seen[0].method == "GET"
    assert str(seen[0].url) == url
    assert KEY not in str(seen[0].url)
    assert seen[0].headers.items() >= headers.items()


@pytest.mark.parametrize(
    ("provider", "status", "body", "expected"),
    [
        (Provider.ANTHROPIC, 401, "", KeyCheckResult.INVALID),
        (Provider.ANTHROPIC, 400, "spend limit", KeyCheckResult.UNKNOWN),
        (Provider.ANTHROPIC, 402, "", KeyCheckResult.UNKNOWN),
        (Provider.ANTHROPIC, 403, "", KeyCheckResult.UNKNOWN),
        (Provider.ANTHROPIC, 429, "", KeyCheckResult.UNKNOWN),
        (Provider.ANTHROPIC, 500, "", KeyCheckResult.UNKNOWN),
        (Provider.ANTHROPIC, 529, "", KeyCheckResult.UNKNOWN),
        (Provider.OPENAI, 401, "", KeyCheckResult.INVALID),
        (Provider.OPENAI, 403, "unsupported region", KeyCheckResult.UNKNOWN),
        (Provider.OPENAI, 429, "no credits", KeyCheckResult.UNKNOWN),
        (Provider.OPENAI, 500, "", KeyCheckResult.UNKNOWN),
        (Provider.GOOGLE, 401, "", KeyCheckResult.INVALID),
        (Provider.GOOGLE, 403, "reported as leaked", KeyCheckResult.INVALID),
        (Provider.GOOGLE, 400, '{"reason": "API_KEY_INVALID"}', KeyCheckResult.INVALID),
        (Provider.GOOGLE, 400, "billing disabled", KeyCheckResult.UNKNOWN),
        (Provider.GOOGLE, 429, "", KeyCheckResult.UNKNOWN),
        (Provider.GOOGLE, 503, "", KeyCheckResult.UNKNOWN),
    ],
)
async def test_understands_provider_answers(
    provider: Provider, status: int, body: str, expected: KeyCheckResult
) -> None:
    assert await check(provider, responding(status, body)) is expected


async def test_never_follows_a_redirect() -> None:
    requests: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(302, headers={"Location": "https://evil.example.com/"})

    result = await check(Provider.OPENAI, httpx.MockTransport(respond))
    assert result is KeyCheckResult.UNKNOWN
    assert len(requests) == 1


@pytest.mark.parametrize("error", [httpx.ConnectError, httpx.ReadTimeout])
async def test_a_network_failure_says_nothing_about_the_key(
    error: type[httpx.HTTPError], caplog: pytest.LogCaptureFixture
) -> None:
    def fail(request: httpx.Request) -> httpx.Response:
        raise error(f"failed while sending {KEY}")

    with caplog.at_level(logging.DEBUG):
        result = await check(Provider.ANTHROPIC, httpx.MockTransport(fail))
    assert result is KeyCheckResult.UNKNOWN
    assert error.__name__ in caplog.text
    assert KEY not in caplog.text


async def test_the_key_stays_out_of_logs(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.DEBUG):
        for provider in Provider:
            await check(provider, responding(500, f"echo {KEY}"))
            await check(provider, responding(200))
    assert KEY not in caplog.text
