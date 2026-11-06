"""Sign-in, token refresh, sign-out, the current user and account deletion."""

import hmac
import logging
import uuid
from collections.abc import AsyncIterator
from datetime import UTC, datetime, timedelta
from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field
from sqlalchemy import delete, func, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.google_auth import GoogleUnavailable, InvalidGoogleToken
from orchestrator_api.models import Session as AuthSession
from orchestrator_api.models import User
from orchestrator_api.rate_limit import limit_auth_attempts
from orchestrator_api.tokens import (
    ACCESS_TOKEN_LIFETIME,
    REFRESH_TOKEN_LIFETIME,
    InvalidToken,
    create_access_token,
    hash_refresh_token,
    new_refresh_token,
    read_access_token,
    session_id_from_refresh_token,
)

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/v1")
_bearer = HTTPBearer(auto_error=False)


class GoogleSignInRequest(BaseModel):
    id_token: str = Field(min_length=1, max_length=8192)


class RefreshRequest(BaseModel):
    refresh_token: str = Field(min_length=1, max_length=256)


class DeleteAccountRequest(BaseModel):
    # A fresh Google ID token for the same account, as confirmation.
    id_token: str = Field(min_length=1, max_length=8192)


# How recent the confirming Google sign-in must be, and how far ahead a clock may run.
DELETION_SIGN_IN_MAX_AGE = timedelta(minutes=10)
_CLOCK_LEEWAY = timedelta(seconds=60)


class TokenResponse(BaseModel):
    access_token: str
    refresh_token: str
    expires_in: int


class UserResponse(BaseModel):
    id: uuid.UUID
    email: str
    name: str | None


def _unauthorized() -> HTTPException:
    # One message for every failure, so callers can't learn why a token was refused.
    return HTTPException(
        status.HTTP_401_UNAUTHORIZED,
        detail="Not signed in",
        headers={"WWW-Authenticate": "Bearer"},
    )


def _is_active(session: AuthSession, now: datetime) -> bool:
    return session.revoked_at is None and session.expires_at > now


def _token_response(
    request: Request, response: Response, user_id: uuid.UUID, session_id: uuid.UUID, refresh: str
) -> TokenResponse:
    response.headers["Cache-Control"] = "no-store"
    return TokenResponse(
        access_token=create_access_token(
            user_id, session_id, request.app.state.access_token_secret
        ),
        refresh_token=refresh,
        expires_in=int(ACCESS_TOKEN_LIFETIME.total_seconds()),
    )


async def _get_db(request: Request) -> AsyncIterator[AsyncSession]:
    async with request.app.state.session_factory() as session:
        yield session


Database = Annotated[AsyncSession, Depends(_get_db)]


async def current_session(
    request: Request,
    db: Database,
    credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(_bearer)],
) -> AuthSession:
    """The signed-in session. Checked in the database, so sign-out takes effect immediately."""
    if credentials is None:
        raise _unauthorized()
    try:
        claims = read_access_token(
            credentials.credentials, request.app.state.access_token_secret
        )
    except InvalidToken:
        raise _unauthorized() from None

    session = await db.get(AuthSession, claims.session_id)
    if (
        session is None
        or session.user_id != claims.user_id
        or not _is_active(session, datetime.now(UTC))
    ):
        raise _unauthorized()
    return session


CurrentSession = Annotated[AuthSession, Depends(current_session)]


@router.post("/auth/google", dependencies=[Depends(limit_auth_attempts)])
async def sign_in_with_google(
    body: GoogleSignInRequest, request: Request, response: Response, db: Database
) -> TokenResponse:
    verifier = request.app.state.google_verifier
    if verifier is None:
        raise HTTPException(status.HTTP_503_SERVICE_UNAVAILABLE, "Google sign-in isn't set up")
    try:
        identity = await verifier(body.id_token)
    except InvalidGoogleToken:
        raise _unauthorized() from None
    except GoogleUnavailable:
        logger.error("Google's signing certificates could not be fetched")
        raise HTTPException(
            status.HTTP_503_SERVICE_UNAVAILABLE, "Sign-in is temporarily unavailable"
        ) from None

    # A single statement, so two simultaneous first sign-ins can't both create the user.
    values = {"email": identity.email, "name": identity.name}
    user_id = await db.scalar(
        insert(User)
        .values(id=uuid.uuid4(), google_subject=identity.subject, **values)
        .on_conflict_do_update(
            index_elements=[User.google_subject],
            set_=values | {"updated_at": func.now()},
        )
        .returning(User.id)
    )

    session_id = uuid.uuid4()
    refresh = new_refresh_token(session_id)
    db.add(
        AuthSession(
            id=session_id,
            user_id=user_id,
            refresh_token_hash=hash_refresh_token(refresh),
            expires_at=datetime.now(UTC) + REFRESH_TOKEN_LIFETIME,
        )
    )
    await db.commit()
    return _token_response(request, response, user_id, session_id, refresh)


@router.post("/auth/refresh", dependencies=[Depends(limit_auth_attempts)])
async def refresh_tokens(
    body: RefreshRequest, request: Request, response: Response, db: Database
) -> TokenResponse:
    try:
        session_id = session_id_from_refresh_token(body.refresh_token)
    except InvalidToken:
        raise _unauthorized() from None

    # Lock the row, so two simultaneous uses of one token can't both succeed.
    session = await db.scalar(
        select(AuthSession).where(AuthSession.id == session_id).with_for_update()
    )
    now = datetime.now(UTC)
    if session is None or not _is_active(session, now):
        raise _unauthorized()

    if not hmac.compare_digest(session.refresh_token_hash, hash_refresh_token(body.refresh_token)):
        # Only an old, already rotated token gets here. It may have been stolen, and it can't be
        # known who holds the current one, so the whole session ends.
        session.revoked_at = now
        await db.commit()
        logger.warning("Refresh token reused. Revoked session %s", session.id)
        raise _unauthorized()

    refresh = new_refresh_token(session.id)
    session.refresh_token_hash = hash_refresh_token(refresh)
    session.expires_at = now + REFRESH_TOKEN_LIFETIME
    user_id = session.user_id
    await db.commit()
    return _token_response(request, response, user_id, session_id, refresh)


@router.post("/auth/logout", status_code=status.HTTP_204_NO_CONTENT)
async def log_out(session: CurrentSession, db: Database) -> None:
    session.revoked_at = datetime.now(UTC)
    await db.commit()


@router.get("/me")
async def read_current_user(session: CurrentSession, db: Database) -> UserResponse:
    user = await db.get_one(User, session.user_id)
    return UserResponse(id=user.id, email=user.email, name=user.name)


def _not_confirmed() -> HTTPException:
    # 403, not 401: the session is still fine, only the confirmation failed.
    return HTTPException(
        status.HTTP_403_FORBIDDEN, "Sign in with Google again to confirm deleting this account"
    )


@router.post(
    "/me/delete",
    status_code=status.HTTP_204_NO_CONTENT,
    dependencies=[Depends(limit_auth_attempts)],
)
async def delete_account(
    body: DeleteAccountRequest, request: Request, session: CurrentSession, db: Database
) -> None:
    """Permanently delete the signed-in account and everything it owns.

    A session token alone isn't enough: the person must also sign in with Google again, so a
    stolen token can't be used to delete the account.
    """
    verifier = request.app.state.google_verifier
    if verifier is None:
        raise HTTPException(status.HTTP_503_SERVICE_UNAVAILABLE, "Google sign-in isn't set up")
    try:
        identity = await verifier(body.id_token)
    except InvalidGoogleToken:
        raise _not_confirmed() from None
    except GoogleUnavailable:
        logger.error("Google's signing certificates could not be fetched")
        raise HTTPException(
            status.HTTP_503_SERVICE_UNAVAILABLE, "Deletion is temporarily unavailable"
        ) from None

    user = await db.get_one(User, session.user_id)
    now = datetime.now(UTC)
    if (
        not hmac.compare_digest(identity.subject, user.google_subject)
        or identity.issued_at is None
        or not now - DELETION_SIGN_IN_MAX_AGE <= identity.issued_at <= now + _CLOCK_LEEWAY
    ):
        raise _not_confirmed()

    # One statement in one transaction. The database's ON DELETE CASCADE removes the sessions
    # and provider keys with the user, so a failure can't leave the account half deleted.
    await db.execute(delete(User).where(User.id == user.id))
    await db.commit()
    logger.info("Deleted account %s", user.id)
