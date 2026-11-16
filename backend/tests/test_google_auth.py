"""Runs the real Google token checks against a simulated Google, with no network."""

import json
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

import jwt
import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from google.auth import exceptions as google_exceptions

from orchestrator_api.google_auth import (
    GoogleIdentity,
    GoogleUnavailable,
    InvalidGoogleToken,
    create_google_verifier,
)

pytestmark = pytest.mark.anyio

CLIENT_ID = "our-client-id"
KEY_ID = "test-key"


def make_key_and_certificate() -> tuple[rsa.RSAPrivateKey, str]:
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "simulated-google")])
    now = datetime.now(UTC)
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    return key, certificate.public_bytes(serialization.Encoding.PEM).decode()


GOOGLE_KEY, GOOGLE_CERTIFICATE = make_key_and_certificate()
OTHER_KEY, _ = make_key_and_certificate()


@dataclass
class FakeResponse:
    status: int
    data: bytes


def simulated_google(url: str, method: str = "GET", **_: object) -> FakeResponse:
    return FakeResponse(200, json.dumps({KEY_ID: GOOGLE_CERTIFICATE}).encode())


def make_token(key: rsa.RSAPrivateKey = GOOGLE_KEY, **overrides: object) -> str:
    now = datetime.now(UTC)
    claims = {
        "iss": "https://accounts.google.com",
        "aud": CLIENT_ID,
        "sub": "google-subject",
        "email": "person@example.com",
        "name": "A Person",
        "iat": now,
        "exp": now + timedelta(hours=1),
    }
    claims = {name: value for name, value in (claims | overrides).items() if value is not None}
    return jwt.encode(claims, key, algorithm="RS256", headers={"kid": KEY_ID})


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


async def test_accepts_a_genuine_token() -> None:
    verify = create_google_verifier(CLIENT_ID, simulated_google)
    issued = datetime.now(UTC).replace(microsecond=0) - timedelta(minutes=3)
    assert await verify(make_token(iat=issued)) == GoogleIdentity(
        subject="google-subject", email="person@example.com", name="A Person", issued_at=issued
    )


async def test_name_is_optional() -> None:
    verify = create_google_verifier(CLIENT_ID, simulated_google)
    assert (await verify(make_token(name=None))).name is None


@pytest.mark.parametrize(
    "token",
    [
        pytest.param(lambda: make_token(aud="another-app"), id="wrong audience"),
        pytest.param(lambda: make_token(iss="https://evil.example.com"), id="wrong issuer"),
        pytest.param(
            lambda: make_token(
                iat=datetime.now(UTC) - timedelta(hours=2),
                exp=datetime.now(UTC) - timedelta(hours=1),
            ),
            id="expired",
        ),
        pytest.param(lambda: make_token(key=OTHER_KEY), id="signed by someone else"),
        pytest.param(lambda: make_token(sub=None), id="no subject"),
        pytest.param(lambda: make_token(email=None), id="no email"),
        pytest.param(lambda: "not-a-token", id="malformed"),
    ],
)
async def test_rejects_a_bad_token(token) -> None:
    verify = create_google_verifier(CLIENT_ID, simulated_google)
    with pytest.raises(InvalidGoogleToken):
        await verify(token())


async def test_rejects_an_unsigned_token() -> None:
    now = datetime.now(UTC)
    token = jwt.encode(
        {"iss": "https://accounts.google.com", "aud": CLIENT_ID, "sub": "x", "email": "x@y.z",
         "iat": now, "exp": now + timedelta(hours=1)},
        key="",
        algorithm="none",
        headers={"kid": KEY_ID},
    )
    verify = create_google_verifier(CLIENT_ID, simulated_google)
    with pytest.raises(InvalidGoogleToken):
        await verify(token)


async def test_reports_an_outage_instead_of_a_bad_token() -> None:
    def down(url: str, method: str = "GET", **_: object) -> FakeResponse:
        raise google_exceptions.TransportError("no network")

    verify = create_google_verifier(CLIENT_ID, down)
    with pytest.raises(GoogleUnavailable):
        await verify(make_token())


async def test_reports_a_certificate_server_error_as_an_outage() -> None:
    def failing(url: str, method: str = "GET", **_: object) -> FakeResponse:
        return FakeResponse(500, b"")

    verify = create_google_verifier(CLIENT_ID, failing)
    with pytest.raises(GoogleUnavailable):
        await verify(make_token())
