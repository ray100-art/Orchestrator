"""Sign-in, refresh, sign-out and /v1/me against a real database and a simulated Google."""

import asyncio
import base64
import logging
import uuid
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta

import httpx
import jwt
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select, text, update
from sqlalchemy.ext.asyncio import create_async_engine
from sqlalchemy.pool import NullPool

from orchestrator_api.config import Settings
from orchestrator_api.google_auth import GoogleIdentity, GoogleUnavailable, InvalidGoogleToken
from orchestrator_api.logging_config import redact
from orchestrator_api.main import create_app
from orchestrator_api.models import Session as AuthSession
from orchestrator_api.models import User
from orchestrator_api.tokens import (
    ACCESS_TOKEN_LIFETIME,
    create_access_token,
    read_access_token,
)

SECRET = "test-access-token-secret-at-least-32-bytes"
PERSON = GoogleIdentity(subject="person", email="person@example.com", name="A Person")
OTHER = GoogleIdentity(subject="other", email="other@example.com", name=None)


async def fake_google(token: str) -> GoogleIdentity:
    identities = {
        "person-token": PERSON,
        "other-token": OTHER,
        "renamed-token": GoogleIdentity("person", "new@example.com", "New Name"),
    }
    if token == "outage":
        raise GoogleUnavailable
    if token not in identities:
        raise InvalidGoogleToken
    return identities[token]


def make_settings(url: str) -> Settings:
    return Settings(
        _env_file=None,
        environment="test",
        database_url=url,
        master_keys=f"1:{base64.b64encode(bytes(32)).decode()}",
        active_master_key_version=1,
        access_token_secret=SECRET,
    )


def run_sql(url: str, statement, *, read: bool = False):
    """Look at or change rows directly, separately from the service under test."""

    async def go():
        engine = create_async_engine(url, poolclass=NullPool)
        try:
            async with engine.begin() as connection:
                result = await connection.execute(statement)
                return result.all() if read else None
        finally:
            await engine.dispose()

    return asyncio.run(go())


@pytest.fixture
def client(test_database_url: str) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    app = create_app(make_settings(test_database_url), google_verifier=fake_google)
    with TestClient(app) as test_client:
        yield test_client


def sign_in(client: TestClient, token: str = "person-token") -> dict:
    response = client.post("/v1/auth/google", json={"id_token": token})
    assert response.status_code == 200
    return response.json()


def me(client: TestClient, access_token: str):
    return client.get("/v1/me", headers={"Authorization": f"Bearer {access_token}"})


def refresh(client: TestClient, refresh_token: str):
    return client.post("/v1/auth/refresh", json={"refresh_token": refresh_token})


def session_id_of(tokens: dict) -> uuid.UUID:
    return read_access_token(tokens["access_token"], SECRET).session_id


def test_sign_in_creates_a_user_and_returns_tokens(client: TestClient) -> None:
    response = client.post("/v1/auth/google", json={"id_token": "person-token"})
    assert response.status_code == 200
    assert response.headers["Cache-Control"] == "no-store"
    tokens = response.json()
    assert tokens["expires_in"] == ACCESS_TOKEN_LIFETIME.total_seconds()

    body = me(client, tokens["access_token"]).json()
    assert body["email"] == PERSON.email
    assert body["name"] == PERSON.name
    assert "google_subject" not in body


def test_signing_in_again_reuses_the_account_and_updates_its_details(
    client: TestClient, test_database_url: str
) -> None:
    first = me(client, sign_in(client)["access_token"]).json()
    second = me(client, sign_in(client, "renamed-token")["access_token"]).json()
    assert second["id"] == first["id"]
    assert second["email"] == "new@example.com"
    assert second["name"] == "New Name"
    rows = run_sql(test_database_url, select(func.count()).select_from(User), read=True)
    assert rows[0][0] == 1


def test_only_a_hash_of_the_refresh_token_is_stored(
    client: TestClient, test_database_url: str
) -> None:
    tokens = sign_in(client)
    rows = run_sql(test_database_url, select(AuthSession.refresh_token_hash), read=True)
    assert len(rows) == 1
    assert tokens["refresh_token"].encode() not in bytes(rows[0][0])
    assert len(rows[0][0]) == 32


def test_a_bad_google_token_is_refused(client: TestClient) -> None:
    response = client.post("/v1/auth/google", json={"id_token": "forged"})
    assert response.status_code == 401
    assert response.headers["WWW-Authenticate"] == "Bearer"


def test_a_google_outage_is_not_reported_as_a_bad_token(client: TestClient) -> None:
    assert client.post("/v1/auth/google", json={"id_token": "outage"}).status_code == 503


def test_oversized_tokens_are_refused(client: TestClient) -> None:
    assert client.post("/v1/auth/google", json={"id_token": "x" * 8193}).status_code == 422
    assert refresh(client, "x" * 257).status_code == 422


def test_sign_in_is_unavailable_until_google_is_set_up(test_database_url: str) -> None:
    with TestClient(create_app(make_settings(test_database_url))) as unconfigured:
        response = unconfigured.post("/v1/auth/google", json={"id_token": "person-token"})
    assert response.status_code == 503


def test_me_needs_a_token(client: TestClient) -> None:
    assert client.get("/v1/me").status_code == 401


def test_people_see_only_their_own_account(client: TestClient) -> None:
    person = me(client, sign_in(client)["access_token"]).json()
    other = me(client, sign_in(client, "other-token")["access_token"]).json()
    assert person["id"] != other["id"]
    assert person["email"] == PERSON.email
    assert other["email"] == OTHER.email


@pytest.mark.parametrize(
    "make_bad_token",
    [
        pytest.param(lambda tokens: "garbage", id="garbage"),
        pytest.param(lambda tokens: tokens["refresh_token"], id="refresh token"),
        pytest.param(
            lambda tokens: jwt.encode(
                jwt.decode(tokens["access_token"], options={"verify_signature": False}),
                "another-secret-that-is-at-least-32-bytes",
                algorithm="HS256",
            ),
            id="signed with another secret",
        ),
        pytest.param(
            lambda tokens: jwt.encode(
                jwt.decode(tokens["access_token"], options={"verify_signature": False}),
                key="",
                algorithm="none",
            ),
            id="unsigned",
        ),
    ],
)
def test_bad_access_tokens_are_refused(client: TestClient, make_bad_token) -> None:
    assert me(client, make_bad_token(sign_in(client))).status_code == 401


def test_an_expired_access_token_is_refused(client: TestClient) -> None:
    tokens = sign_in(client)
    claims = read_access_token(tokens["access_token"], SECRET)
    expired = create_access_token(
        claims.user_id,
        claims.session_id,
        SECRET,
        now=datetime.now(UTC) - ACCESS_TOKEN_LIFETIME - timedelta(seconds=1),
    )
    assert me(client, expired).status_code == 401


def test_a_token_naming_another_users_session_is_refused(client: TestClient) -> None:
    person = read_access_token(sign_in(client)["access_token"], SECRET)
    other = read_access_token(sign_in(client, "other-token")["access_token"], SECRET)
    mixed = create_access_token(person.user_id, other.session_id, SECRET)
    assert me(client, mixed).status_code == 401


def test_refresh_replaces_both_tokens(client: TestClient) -> None:
    tokens = sign_in(client)
    response = refresh(client, tokens["refresh_token"])
    assert response.status_code == 200
    assert response.headers["Cache-Control"] == "no-store"
    renewed = response.json()
    assert renewed["refresh_token"] != tokens["refresh_token"]
    assert me(client, renewed["access_token"]).status_code == 200
    assert session_id_of(renewed) == session_id_of(tokens)


def test_reusing_an_old_refresh_token_ends_the_session(client: TestClient) -> None:
    stolen = sign_in(client)
    current = refresh(client, stolen["refresh_token"]).json()

    assert refresh(client, stolen["refresh_token"]).status_code == 401

    assert me(client, current["access_token"]).status_code == 401
    assert refresh(client, current["refresh_token"]).status_code == 401


def test_reuse_ends_only_that_session(client: TestClient) -> None:
    stolen = sign_in(client)
    other_device = sign_in(client)
    refresh(client, stolen["refresh_token"])
    refresh(client, stolen["refresh_token"])
    assert me(client, other_device["access_token"]).status_code == 200


@pytest.mark.parametrize(
    "token",
    [
        "garbage",
        "ort_notahexvalue.secret",
        f"ort_{uuid.uuid4().hex}.secret",
        f"{uuid.uuid4().hex}.secret",
        f"ort_{uuid.uuid4().hex}",
    ],
)
def test_bad_refresh_tokens_are_refused(client: TestClient, token: str) -> None:
    assert refresh(client, token).status_code == 401


def test_a_wrong_token_for_a_real_session_is_refused_and_ends_it(client: TestClient) -> None:
    tokens = sign_in(client)
    guess = f"ort_{session_id_of(tokens).hex}.guess"
    assert refresh(client, guess).status_code == 401
    assert me(client, tokens["access_token"]).status_code == 401


def test_simultaneous_refreshes_with_one_token_cannot_both_succeed(
    client: TestClient, test_database_url: str
) -> None:
    tokens = sign_in(client)

    async def race() -> list[int]:
        app = create_app(make_settings(test_database_url), google_verifier=fake_google)
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as racer:
            responses = await asyncio.gather(
                *(
                    racer.post("/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]})
                    for _ in range(5)
                )
            )
        return [response.status_code for response in responses]

    codes = asyncio.run(race())
    assert codes.count(200) == 1
    assert codes.count(401) == 4


def test_simultaneous_first_sign_ins_create_one_user(
    client: TestClient, test_database_url: str
) -> None:
    async def race() -> list[int]:
        app = create_app(make_settings(test_database_url), google_verifier=fake_google)
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as racer:
            responses = await asyncio.gather(
                *(
                    racer.post("/v1/auth/google", json={"id_token": "person-token"})
                    for _ in range(5)
                )
            )
        return [response.status_code for response in responses]

    assert asyncio.run(race()) == [200] * 5
    rows = run_sql(test_database_url, select(func.count()).select_from(User), read=True)
    assert rows[0][0] == 1


def test_an_expired_session_cannot_refresh_or_be_used(
    client: TestClient, test_database_url: str
) -> None:
    tokens = sign_in(client)
    run_sql(
        test_database_url,
        update(AuthSession).values(expires_at=datetime.now(UTC) - timedelta(seconds=1)),
    )
    assert refresh(client, tokens["refresh_token"]).status_code == 401
    assert me(client, tokens["access_token"]).status_code == 401


def test_sign_out_ends_the_session_immediately(client: TestClient) -> None:
    tokens = sign_in(client)
    other_device = sign_in(client)
    headers = {"Authorization": f"Bearer {tokens['access_token']}"}

    assert client.post("/v1/auth/logout", headers=headers).status_code == 204

    assert me(client, tokens["access_token"]).status_code == 401
    assert refresh(client, tokens["refresh_token"]).status_code == 401
    assert me(client, other_device["access_token"]).status_code == 200


def test_sign_out_needs_a_token(client: TestClient) -> None:
    assert client.post("/v1/auth/logout").status_code == 401


def test_a_deleted_users_tokens_stop_working(client: TestClient, test_database_url: str) -> None:
    tokens = sign_in(client)
    run_sql(test_database_url, text("DELETE FROM users"))
    assert me(client, tokens["access_token"]).status_code == 401
    assert refresh(client, tokens["refresh_token"]).status_code == 401


def test_tokens_stay_out_of_logs(client: TestClient, caplog: pytest.LogCaptureFixture) -> None:
    logging.getLogger().addHandler(caplog.handler)
    caplog.set_level(logging.DEBUG)
    try:
        stolen = sign_in(client)
        refresh(client, stolen["refresh_token"])
        refresh(client, stolen["refresh_token"])
    finally:
        logging.getLogger().removeHandler(caplog.handler)
    assert "Refresh token reused" in caplog.text
    assert stolen["refresh_token"] not in caplog.text
    assert stolen["access_token"] not in caplog.text


def test_logging_redacts_our_tokens() -> None:
    access = create_access_token(uuid.uuid4(), uuid.uuid4(), SECRET)
    refresh_token = f"ort_{uuid.uuid4().hex}.secret-part_-"
    result = redact(f"got {access} and {refresh_token} here")
    assert access not in result
    assert "secret-part" not in result
    assert result.endswith("here")
