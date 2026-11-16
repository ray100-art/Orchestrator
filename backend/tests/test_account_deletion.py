"""Account deletion, against a real database and a simulated Google."""

import asyncio
import base64
import logging
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import create_async_engine
from sqlalchemy.pool import NullPool

from orchestrator_api.auth import DELETION_SIGN_IN_MAX_AGE
from orchestrator_api.config import Settings
from orchestrator_api.google_auth import GoogleIdentity, GoogleUnavailable, InvalidGoogleToken
from orchestrator_api.main import create_app
from orchestrator_api.models import Base, ProviderKey, User
from orchestrator_api.models import Session as AuthSession
from orchestrator_api.provider_checks import KeyCheckResult

KEY = "MARKER-deletion-key-1234"


async def fake_google(token: str) -> GoogleIdentity:
    """Tokens look like "person", or "person@<minutes ago>" for an older sign-in."""
    if token == "outage":
        raise GoogleUnavailable
    if token == "forged":
        raise InvalidGoogleToken
    subject, _, minutes_ago = token.partition("@")
    if minutes_ago == "unknown":
        issued_at = None
    else:
        issued_at = datetime.now(UTC) - timedelta(minutes=float(minutes_ago or 0))
    return GoogleIdentity(subject, f"{subject}@example.com", None, issued_at)


async def accept_every_key(provider, api_key: str) -> KeyCheckResult:
    return KeyCheckResult.VALID


def make_settings(url: str) -> Settings:
    return Settings(
        _env_file=None,
        environment="test",
        database_url=url,
        master_keys=f"1:{base64.b64encode(bytes(32)).decode()}",
        active_master_key_version=1,
        access_token_secret="test-access-token-secret-at-least-32-bytes",
    )


def run_sql(url: str, statement, *, read: bool = False):
    async def go():
        engine = create_async_engine(url, poolclass=NullPool)
        try:
            async with engine.begin() as connection:
                result = await connection.execute(statement)
                return result.all() if read else None
        finally:
            await engine.dispose()

    return asyncio.run(go())


def count(url: str, table, **where) -> int:
    query = select(func.count()).select_from(table)
    for column, value in where.items():
        query = query.where(getattr(table.c, column) == value)
    return run_sql(url, query, read=True)[0][0]


@pytest.fixture
def client(test_database_url: str) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    app = create_app(
        make_settings(test_database_url), google_verifier=fake_google, key_checker=accept_every_key
    )
    with TestClient(app) as test_client:
        yield test_client


def sign_in(client: TestClient, person: str = "person") -> dict:
    response = client.post("/v1/auth/google", json={"id_token": person})
    assert response.status_code == 200
    tokens = response.json()
    tokens["headers"] = {"Authorization": f"Bearer {tokens['access_token']}"}
    return tokens


def set_up_account(client: TestClient, person: str = "person") -> dict:
    """A signed-in account with two saved keys. Returns its tokens and id."""
    tokens = sign_in(client, person)
    for provider in ("anthropic", "openai"):
        saved = client.put(
            f"/v1/provider-keys/{provider}", headers=tokens["headers"], json={"api_key": KEY}
        )
        assert saved.status_code == 200
    tokens["id"] = client.get("/v1/me", headers=tokens["headers"]).json()["id"]
    return tokens


def delete_account(client: TestClient, tokens: dict, google_token: str = "person"):
    return client.post("/v1/me/delete", headers=tokens["headers"], json={"id_token": google_token})


def everything_still_there(url: str, user_id: str) -> bool:
    return (
        count(url, User.__table__, id=user_id) == 1
        and count(url, ProviderKey.__table__, user_id=user_id) == 2
    )


def test_deleting_removes_the_account_and_everything_it_owns(
    client: TestClient, test_database_url: str
) -> None:
    account = set_up_account(client)
    sign_in(client)  # A second device, so two sessions exist.
    assert count(test_database_url, AuthSession.__table__, user_id=account["id"]) == 2

    response = delete_account(client, account)

    assert response.status_code == 204
    # Checks every table that refers to users, so a table added later is covered too.
    for table in Base.metadata.sorted_tables:
        for column in table.columns:
            if any(fk.column.table.name == "users" for fk in column.foreign_keys):
                assert count(test_database_url, table, **{column.name: account["id"]}) == 0
    assert count(test_database_url, User.__table__) == 0


def test_every_table_owned_by_a_user_is_deleted_with_it() -> None:
    """New tables must cascade from users, or deleting an account would fail or leave data."""
    for table in Base.metadata.sorted_tables:
        for column in table.columns:
            for fk in column.foreign_keys:
                if fk.column.table.name == "users":
                    assert fk.ondelete == "CASCADE", f"{table.name}.{column.name}"


def test_every_session_of_a_deleted_account_stops_working(client: TestClient) -> None:
    account = set_up_account(client)
    other_device = sign_in(client)

    assert delete_account(client, account).status_code == 204

    for tokens in (account, other_device):
        assert client.get("/v1/me", headers=tokens["headers"]).status_code == 401
        refreshed = client.post("/v1/auth/refresh", json={"refresh_token": tokens["refresh_token"]})
        assert refreshed.status_code == 401
    assert delete_account(client, account).status_code == 401


def test_other_accounts_are_untouched(client: TestClient, test_database_url: str) -> None:
    account = set_up_account(client)
    other = set_up_account(client, "other")

    assert delete_account(client, account).status_code == 204

    assert everything_still_there(test_database_url, other["id"])
    assert client.get("/v1/me", headers=other["headers"]).status_code == 200


def test_signing_in_again_afterwards_starts_a_new_empty_account(client: TestClient) -> None:
    account = set_up_account(client)
    assert delete_account(client, account).status_code == 204

    fresh = sign_in(client)

    assert client.get("/v1/me", headers=fresh["headers"]).json()["id"] != account["id"]
    assert client.get("/v1/provider-keys", headers=fresh["headers"]).json() == []


def test_deleting_needs_a_session(client: TestClient) -> None:
    response = client.post("/v1/me/delete", json={"id_token": "person"})
    assert response.status_code == 401


@pytest.mark.parametrize(
    "google_token",
    [
        pytest.param("forged", id="not a genuine Google token"),
        pytest.param("other", id="another person's Google account"),
        pytest.param(
            f"person@{DELETION_SIGN_IN_MAX_AGE.total_seconds() / 60 + 1}", id="old sign-in"
        ),
        pytest.param("person@-5", id="issued in the future"),
        pytest.param("person@unknown", id="no issue time"),
    ],
)
def test_deleting_needs_a_recent_google_sign_in_to_the_same_account(
    client: TestClient, test_database_url: str, google_token: str
) -> None:
    account = set_up_account(client)

    response = delete_account(client, account, google_token)

    assert response.status_code == 403
    assert everything_still_there(test_database_url, account["id"])
    # The session still works, so the app shouldn't treat this as being signed out.
    assert client.get("/v1/me", headers=account["headers"]).status_code == 200


def test_a_sign_in_a_few_minutes_old_is_accepted(client: TestClient) -> None:
    account = set_up_account(client)
    assert delete_account(client, account, "person@5").status_code == 204


def test_a_google_outage_deletes_nothing(client: TestClient, test_database_url: str) -> None:
    account = set_up_account(client)
    assert delete_account(client, account, "outage").status_code == 503
    assert everything_still_there(test_database_url, account["id"])


def test_a_missing_or_oversized_confirmation_is_refused(client: TestClient) -> None:
    account = set_up_account(client)
    headers = account["headers"]
    assert client.post("/v1/me/delete", headers=headers, json={}).status_code == 422
    oversized = {"id_token": "x" * 8193}
    assert client.post("/v1/me/delete", headers=headers, json=oversized).status_code == 422


def test_deleting_is_unavailable_until_google_is_set_up(
    client: TestClient, test_database_url: str
) -> None:
    account = set_up_account(client)
    # The same database and token secret, but no Google sign-in configured.
    with TestClient(create_app(make_settings(test_database_url))) as unconfigured:
        assert delete_account(unconfigured, account).status_code == 503
    assert everything_still_there(test_database_url, account["id"])


def test_repeated_attempts_are_limited(client: TestClient) -> None:
    account = set_up_account(client)
    codes = [delete_account(client, account, "forged").status_code for _ in range(25)]
    assert 429 in codes


def test_deletion_is_logged_without_secrets(
    client: TestClient, caplog: pytest.LogCaptureFixture
) -> None:
    account = set_up_account(client)
    logging.getLogger().addHandler(caplog.handler)
    caplog.set_level(logging.DEBUG)
    try:
        assert delete_account(client, account).status_code == 204
    finally:
        logging.getLogger().removeHandler(caplog.handler)
    assert f"Deleted account {account['id']}" in caplog.text
    assert account["access_token"] not in caplog.text
    assert KEY not in caplog.text
