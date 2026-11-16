"""Checks that a Google ID token is genuine and meant for this service."""

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import UTC, datetime

from google.auth import exceptions as google_exceptions
from google.auth.transport import Request
from google.auth.transport.requests import Request as RequestsTransport
from google.oauth2 import id_token


class InvalidGoogleToken(Exception):
    """The token isn't genuine, has expired or is meant for another service."""


class GoogleUnavailable(Exception):
    """Google's signing certificates couldn't be fetched, so the token can't be judged."""


@dataclass(frozen=True)
class GoogleIdentity:
    subject: str
    email: str
    name: str | None
    # When Google issued the token. Account deletion needs a recent one.
    issued_at: datetime | None = None


GoogleVerifier = Callable[[str], Awaitable[GoogleIdentity]]


def create_google_verifier(client_id: str, transport: Request | None = None) -> GoogleVerifier:
    """Return a verifier that checks signature, audience, issuer and expiry."""
    request = transport or RequestsTransport()

    async def verify(token: str) -> GoogleIdentity:
        try:
            # The library is synchronous and may fetch certificates over the network.
            claims = await asyncio.to_thread(
                id_token.verify_oauth2_token, token, request, client_id
            )
        except google_exceptions.TransportError:
            raise GoogleUnavailable from None
        except (google_exceptions.GoogleAuthError, ValueError):
            raise InvalidGoogleToken from None

        subject, email = claims.get("sub"), claims.get("email")
        if not subject or not email:
            raise InvalidGoogleToken
        issued = claims.get("iat")
        return GoogleIdentity(
            subject=subject,
            email=email,
            name=claims.get("name"),
            issued_at=datetime.fromtimestamp(issued, UTC) if isinstance(issued, int) else None,
        )

    return verify
