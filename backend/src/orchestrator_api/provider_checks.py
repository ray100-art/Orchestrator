"""Asks a provider whether an API key works, using a free call that lists its models.

Checked against provider docs on 2026-11-04:
- Anthropic: platform.claude.com/docs/en/api/models/list and /api/errors
- OpenAI: developers.openai.com/api/docs/guides/error-codes
- Google: aistudio.google.com/api-reference/models/list-models and /docs/api-errors
- OpenAI-compatible providers: see compatible_providers.py, checked on 2026-12-12
"""

import logging
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
from enum import StrEnum

import httpx

from orchestrator_api.compatible_providers import COMPATIBLE_APIS
from orchestrator_api.models import Provider

logger = logging.getLogger(__name__)

_TIMEOUT_SECONDS = 10
_ANTHROPIC_VERSION = "2026-10-21"


class KeyCheckResult(StrEnum):
    VALID = "valid"
    INVALID = "invalid"
    # The provider didn't give a clear answer about the key itself, such as during an outage.
    UNKNOWN = "unknown"


KeyChecker = Callable[[Provider, str], Awaitable[KeyCheckResult]]


@dataclass(frozen=True)
class _Check:
    url: str
    headers: Callable[[str], Mapping[str, str]]
    # Only clear statements about the key count. Wrongly refusing a working key is worse than
    # saving one as unchecked.
    is_rejected: Callable[[httpx.Response], bool]


def _rejected_by_google(response: httpx.Response) -> bool:
    # 403 covers leaked keys and denied projects. Google's docs give 401 for a bad key, but it has
    # also used 400 with this reason, so both count.
    if response.status_code in (401, 403):
        return True
    return response.status_code == 400 and "API_KEY_INVALID" in response.text


_CHECKS = {
    Provider.ANTHROPIC: _Check(
        url="https://api.anthropic.com/v1/models?limit=1",
        headers=lambda key: {
            "Authorization": f"Bearer {key}",
            "anthropic-version": _ANTHROPIC_VERSION,
        },
        # 403 only means no permission for this call. 400 can be a spend limit.
        is_rejected=lambda response: response.status_code == 401,
    ),
    Provider.OPENAI: _Check(
        url="https://api.openai.com/v1/models",
        headers=lambda key: {"Authorization": f"Bearer {key}"},
        # 403 is about the server's region. 429 can be exhausted credit on a real key.
        is_rejected=lambda response: response.status_code == 401,
    ),
    Provider.GOOGLE: _Check(
        url="https://generativelanguage.googleapis.com/v1beta/models?pageSize=1",
        # A header, not Google's ?key= example, because URLs end up in logs.
        headers=lambda key: {"x-goog-api-key": key},
        is_rejected=_rejected_by_google,
    ),
    **{
        provider: _Check(
            url=api.key_check_url,
            headers=lambda key: {"Authorization": f"Bearer {key}"},
            # Only 401 clearly means the key is wrong. 402 and 429 can be a real key with no
            # credit or over its free limit.
            is_rejected=lambda response: response.status_code == 401,
        )
        for provider, api in COMPATIBLE_APIS.items()
    },
}


def create_key_checker(transport: httpx.AsyncBaseTransport | None = None) -> KeyChecker:
    async def check(provider: Provider, api_key: str) -> KeyCheckResult:
        details = _CHECKS[provider]
        try:
            # No redirects, so a key can only ever be sent to the address above.
            async with httpx.AsyncClient(
                transport=transport, timeout=_TIMEOUT_SECONDS, follow_redirects=False
            ) as client:
                response = await client.get(details.url, headers=details.headers(api_key))
        except httpx.HTTPError as error:
            # The type only: error text could repeat request details.
            logger.warning("Key check for %s failed: %s", provider.value, type(error).__name__)
            return KeyCheckResult.UNKNOWN

        if response.status_code == 200:
            return KeyCheckResult.VALID
        if details.is_rejected(response):
            return KeyCheckResult.INVALID
        logger.warning("Key check for %s returned %s", provider.value, response.status_code)
        return KeyCheckResult.UNKNOWN

    return check
