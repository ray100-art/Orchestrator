"""Saving, listing, checking and deleting a person's provider API keys.

No response ever includes a full key. Every query is limited to the signed-in person's rows.
"""

import uuid
from datetime import UTC, datetime

from fastapi import APIRouter, Depends, HTTPException, Request, status
from pydantic import BaseModel, SecretStr, field_validator
from sqlalchemy import delete, func, select, update
from sqlalchemy.dialects.postgresql import insert

from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.models import Provider, ProviderKey, ProviderKeyStatus
from orchestrator_api.provider_checks import KeyCheckResult
from orchestrator_api.rate_limit import enforce
from orchestrator_api.vault import EncryptedSecret, SecretContext

router = APIRouter(prefix="/v1/provider-keys")

_MIN_KEY_LENGTH = 8
_MAX_KEY_LENGTH = 512


class SaveKeyRequest(BaseModel):
    api_key: SecretStr

    @field_validator("api_key")
    @classmethod
    def _check_format(cls, value: SecretStr) -> SecretStr:
        # Keys travel in HTTP headers, so this also blocks header injection.
        key = value.get_secret_value().strip()
        if not _MIN_KEY_LENGTH <= len(key) <= _MAX_KEY_LENGTH:
            raise ValueError("API key has an invalid length")
        if not all("!" <= character <= "~" for character in key):
            raise ValueError("API key contains invalid characters")
        return SecretStr(key)


class ProviderKeyResponse(BaseModel):
    provider: Provider
    last_four: str
    status: ProviderKeyStatus
    last_checked_at: datetime | None


def _to_response(row: ProviderKey) -> ProviderKeyResponse:
    return ProviderKeyResponse(
        provider=row.provider,
        last_four=row.last_four,
        status=row.status,
        last_checked_at=row.last_checked_at,
    )


def _not_found() -> HTTPException:
    return HTTPException(status.HTTP_404_NOT_FOUND, "No saved key for this provider")


def limit_key_checks(request: Request, session: CurrentSession) -> None:
    """These calls reach the provider, so limit them per person."""
    enforce(request.app.state.key_rate_limiter, str(session.user_id))


@router.get("")
async def list_keys(session: CurrentSession, db: Database) -> list[ProviderKeyResponse]:
    rows = await db.scalars(
        select(ProviderKey)
        .where(ProviderKey.user_id == session.user_id)
        .order_by(ProviderKey.provider)
    )
    return [_to_response(row) for row in rows]


@router.put("/{provider}", dependencies=[Depends(limit_key_checks)])
async def save_key(
    provider: Provider,
    body: SaveKeyRequest,
    request: Request,
    session: CurrentSession,
    db: Database,
) -> ProviderKeyResponse:
    user_id = session.user_id
    api_key = body.api_key.get_secret_value()
    # Don't hold a database transaction open during a call to another service.
    await db.rollback()

    result = await request.app.state.key_checker(provider, api_key)
    if result is KeyCheckResult.INVALID:
        # Raised before writing, so a mistake can't replace a working saved key.
        raise HTTPException(
            status.HTTP_422_UNPROCESSABLE_CONTENT,
            "The provider rejected this key. Check it and try again.",
        )

    checked = result is KeyCheckResult.VALID
    secret = request.app.state.vault.encrypt(api_key, SecretContext(str(user_id), provider.value))
    values = {
        "encrypted_key": secret.ciphertext,
        "wrapped_data_key": secret.wrapped_data_key,
        "master_key_version": secret.master_key_version,
        "last_four": api_key[-4:],
        "status": ProviderKeyStatus.VALID.value if checked else ProviderKeyStatus.UNCHECKED.value,
        "last_checked_at": datetime.now(UTC) if checked else None,
    }
    row = await db.scalar(
        insert(ProviderKey)
        .values(id=uuid.uuid4(), user_id=user_id, provider=provider.value, **values)
        .on_conflict_do_update(
            constraint="uq_provider_keys_user_id_provider",
            set_=values | {"updated_at": func.now()},
        )
        .returning(ProviderKey)
    )
    await db.commit()
    return _to_response(row)


@router.post("/{provider}/test", dependencies=[Depends(limit_key_checks)])
async def test_key(
    provider: Provider,
    request: Request,
    session: CurrentSession,
    db: Database,
) -> ProviderKeyResponse:
    user_id = session.user_id
    row = await db.scalar(
        select(ProviderKey).where(
            ProviderKey.user_id == user_id, ProviderKey.provider == provider.value
        )
    )
    if row is None:
        raise _not_found()
    stored = EncryptedSecret(row.encrypted_key, row.wrapped_data_key, row.master_key_version)
    await db.rollback()

    api_key = request.app.state.vault.decrypt(stored, SecretContext(str(user_id), provider.value))
    result = await request.app.state.key_checker(provider, api_key)
    if result is KeyCheckResult.UNKNOWN:
        raise HTTPException(
            status.HTTP_503_SERVICE_UNAVAILABLE,
            "The provider couldn't confirm this key right now. Try again later.",
        )

    updated = await db.scalar(
        update(ProviderKey)
        .where(
            ProviderKey.user_id == user_id,
            ProviderKey.provider == provider.value,
            # The result only describes the key that was checked.
            ProviderKey.encrypted_key == stored.ciphertext,
        )
        .values(status=result.value, last_checked_at=datetime.now(UTC))
        .returning(ProviderKey)
    )
    if updated is None:
        raise HTTPException(status.HTTP_409_CONFLICT, "This key changed while it was being checked")
    await db.commit()
    return _to_response(updated)


@router.delete("/{provider}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_key(provider: Provider, session: CurrentSession, db: Database) -> None:
    deleted = await db.scalar(
        delete(ProviderKey)
        .where(ProviderKey.user_id == session.user_id, ProviderKey.provider == provider.value)
        .returning(ProviderKey.id)
    )
    if deleted is None:
        raise _not_found()
    await db.commit()
