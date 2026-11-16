"""The chat models each of a person's saved keys can use, with a default per provider.

Lists are fetched from the providers in parallel and kept for a few minutes per key, so opening
the model picker doesn't call three providers every time. Saving a new key fetches afresh.
"""

import hashlib
import time
import uuid
from dataclasses import dataclass
from enum import StrEnum

import anyio
from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel
from sqlalchemy import select

from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.models import Provider, ProviderKey
from orchestrator_api.provider_models import ModelInfo, default_model
from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode
from orchestrator_api.rate_limit import enforce
from orchestrator_api.vault import EncryptedSecret, SecretContext

router = APIRouter(prefix="/v1/models")

CACHE_SECONDS = 10 * 60
_MAX_CACHED = 10_000


class ModelListStatus(StrEnum):
    OK = "ok"
    KEY_MISSING = "key_missing"
    # The provider couldn't list models. ``error_code`` says why.
    ERROR = "error"


class ModelOption(BaseModel):
    id: str
    name: str


class ProviderModels(BaseModel):
    provider: Provider
    status: ModelListStatus
    error_code: ProviderErrorCode | None = None
    default_model: str | None = None
    models: list[ModelOption] = []


class ModelsResponse(BaseModel):
    providers: list[ProviderModels]


@dataclass(frozen=True)
class _Cached:
    expires_at: float
    models: list[ModelInfo]


class ModelCache:
    """Model lists by person, provider and key. Only successful lists are kept."""

    def __init__(self, clock=time.monotonic) -> None:
        self._clock = clock
        self._entries: dict[tuple[uuid.UUID, Provider, bytes], _Cached] = {}

    @staticmethod
    def _key(user_id: uuid.UUID, provider: Provider, stored: EncryptedSecret) -> tuple:
        # A new key has new ciphertext, so its list is fetched afresh.
        return user_id, provider, hashlib.sha256(stored.ciphertext).digest()

    def get(
        self, user_id: uuid.UUID, provider: Provider, stored: EncryptedSecret
    ) -> list[ModelInfo] | None:
        entry = self._entries.get(self._key(user_id, provider, stored))
        if entry is None or entry.expires_at <= self._clock():
            return None
        return entry.models

    def put(
        self, user_id: uuid.UUID, provider: Provider, stored: EncryptedSecret, models: list
    ) -> None:
        now = self._clock()
        if len(self._entries) >= _MAX_CACHED:
            self._entries = {k: v for k, v in self._entries.items() if v.expires_at > now}
            if len(self._entries) >= _MAX_CACHED:
                self._entries.clear()
        self._entries[self._key(user_id, provider, stored)] = _Cached(now + CACHE_SECONDS, models)


def limit_model_lists(request: Request, session: CurrentSession) -> None:
    """These calls can reach the providers, so limit them per person."""
    enforce(request.app.state.models_rate_limiter, str(session.user_id))


@router.get("", dependencies=[Depends(limit_model_lists)])
async def list_models(request: Request, session: CurrentSession, db: Database) -> ModelsResponse:
    user_id = session.user_id
    rows = await db.scalars(select(ProviderKey).where(ProviderKey.user_id == user_id))
    stored = {
        Provider(row.provider): EncryptedSecret(
            row.encrypted_key, row.wrapped_data_key, row.master_key_version
        )
        for row in rows
    }
    # Don't hold a database transaction open during calls to other services.
    await db.rollback()

    state = request.app.state
    results: dict[Provider, ProviderModels] = {}

    async def fetch(provider: Provider, secret: EncryptedSecret) -> None:
        models = state.model_cache.get(user_id, provider, secret)
        if models is None:
            api_key = state.vault.decrypt(secret, SecretContext(str(user_id), provider.value))
            try:
                models = await state.model_lister(provider, api_key)
            except ProviderError as error:
                results[provider] = ProviderModels(
                    provider=provider, status=ModelListStatus.ERROR, error_code=error.code
                )
                return
            state.model_cache.put(user_id, provider, secret, models)
        results[provider] = ProviderModels(
            provider=provider,
            status=ModelListStatus.OK,
            default_model=default_model(provider, models),
            models=[ModelOption(id=model.id, name=model.name) for model in models],
        )

    async with anyio.create_task_group() as group:
        for provider, secret in stored.items():
            group.start_soon(fetch, provider, secret)

    return ModelsResponse(
        providers=[
            results.get(provider)
            or ProviderModels(provider=provider, status=ModelListStatus.KEY_MISSING)
            for provider in Provider
        ]
    )
