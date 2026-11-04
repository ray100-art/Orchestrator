"""The app's own tokens: short-lived access tokens and rotating refresh tokens."""

import hashlib
import secrets
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

import jwt

ACCESS_TOKEN_LIFETIME = timedelta(minutes=15)
REFRESH_TOKEN_LIFETIME = timedelta(days=30)

_ALGORITHM = "HS256"
_ISSUER = "orchestrator-api"
# The logging module redacts anything with this prefix.
_REFRESH_PREFIX = "ort_"


class InvalidToken(Exception):
    """The token isn't genuine, has expired or is malformed."""


@dataclass(frozen=True)
class AccessClaims:
    user_id: uuid.UUID
    session_id: uuid.UUID


def create_access_token(
    user_id: uuid.UUID,
    session_id: uuid.UUID,
    secret: str,
    now: datetime | None = None,
) -> str:
    issued_at = now or datetime.now(UTC)
    claims = {
        "iss": _ISSUER,
        "sub": str(user_id),
        "sid": str(session_id),
        "iat": issued_at,
        "exp": issued_at + ACCESS_TOKEN_LIFETIME,
    }
    return jwt.encode(claims, secret, algorithm=_ALGORITHM)


def read_access_token(token: str, secret: str) -> AccessClaims:
    try:
        claims = jwt.decode(
            token,
            secret,
            algorithms=[_ALGORITHM],
            issuer=_ISSUER,
            options={"require": ["iss", "sub", "sid", "iat", "exp"]},
        )
        return AccessClaims(uuid.UUID(claims["sub"]), uuid.UUID(claims["sid"]))
    except (jwt.InvalidTokenError, ValueError, TypeError):
        raise InvalidToken from None


def new_refresh_token(session_id: uuid.UUID) -> str:
    """Include the session ID, so a reused old token still identifies the session to revoke."""
    return f"{_REFRESH_PREFIX}{session_id.hex}.{secrets.token_urlsafe(32)}"


def session_id_from_refresh_token(token: str) -> uuid.UUID:
    session_part, separator, _ = token.removeprefix(_REFRESH_PREFIX).partition(".")
    if not token.startswith(_REFRESH_PREFIX) or not separator:
        raise InvalidToken
    try:
        return uuid.UUID(hex=session_part)
    except ValueError:
        raise InvalidToken from None


def hash_refresh_token(token: str) -> bytes:
    # Refresh tokens are long and random, so a fast hash is safe here.
    return hashlib.sha256(token.encode("utf-8")).digest()
