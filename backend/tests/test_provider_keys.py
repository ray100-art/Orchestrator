"""The provider key endpoints, against a real database and a simulated provider."""

import asyncio
import base64
import logging
from collections.abc import Iterator

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import create_async_engine
from sqlalchemy.pool import NullPool

from orchestrator_api.config import Settings
from orchestrator_api.google_auth import GoogleIdentity
from orchestrator_api.main import create_app
from orchestrator_api.models import Provider, ProviderKey
from orchestrator_api.provider_checks import KeyCheckResult
from orchestrator_api.vault import EncryptedSecret, SecretContext, Vault

MASTER_KEY = bytes(32)
GOOD_KEY = "MARKER-good-key-1234"
OTHER_GOOD_KEY = "MARKER-good-key-5678"
BAD_KEY = "MARKER-bad-key-0000"
UNCONFIRMED_KEY = "MARKER-unconfirmed-key-9999"


async def fake_google(token: str) -> GoogleIdentity:
    return GoogleIdentity(subject=token, email=f"{token}@example.com", name=None)


class FakeProvider:
    """Answers by key, and can change its answers or record what it was asked."""

    def __init__(self) -> None:
        self.calls: list[tuple[Provider, str]] = []
        self.answers = {
            GOOD_KEY: KeyCheckResult.VALID,
            OTHER_GOOD_KEY: KeyCheckResult.VALID,
            BAD_KEY: KeyCheckResult.INVALID,
            UNCONFIRMED_KEY: KeyCheckResult.UNKNOWN,
        }
        self.during_check = None

    async def __call__(self, provider: Provider, api_key: str) -> KeyCheckResult:
        self.calls.append((provider, api_key))
        if self.during_check:
            await self.during_check()
        return self.answers[api_key]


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


@pytest.fixture
def provider() -> FakeProvider:
    return FakeProvider()


@pytest.fixture
def client(test_database_url: str, provider: FakeProvider) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    settings = Settings(
        _env_file=None,
        environment="test",
        database_url=test_database_url,
        master_keys=f"1:{base64.b64encode(MASTER_KEY).decode()}",
        active_master_key_version=1,
        access_token_secret="test-access-token-secret-at-least-32-bytes",
    )
    app = create_app(settings, google_verifier=fake_google, key_checker=provider)
    with TestClient(app) as test_client:
        yield test_client


def sign_in(client: TestClient, person: str = "person") -> dict[str, str]:
    response = client.post("/v1/auth/google", json={"id_token": person})
    assert response.status_code == 200
    return {"Authorization": f"Bearer {response.json()['access_token']}"}


def user_id(client: TestClient, headers: dict[str, str]) -> str:
    return client.get("/v1/me", headers=headers).json()["id"]


def save(client: TestClient, headers: dict[str, str], key: str, provider: str = "anthropic"):
    return client.put(f"/v1/provider-keys/{provider}", headers=headers, json={"api_key": key})


def stored_rows(url: str) -> list:
    return run_sql(url, select(ProviderKey.__table__), read=True)


def test_saves_a_working_key_and_shows_only_the_end_of_it(
    client: TestClient, test_database_url: str
) -> None:
    headers = sign_in(client)
    response = save(client, headers, GOOD_KEY)
    assert response.status_code == 200
    body = response.json()
    assert body["provider"] == "anthropic"
    assert body["last_four"] == "1234"
    assert body["status"] == "valid"
    assert body["last_checked_at"] is not None
    assert GOOD_KEY not in response.text


def test_the_stored_key_is_encrypted_and_bound_to_its_owner(
    client: TestClient, test_database_url: str
) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    owner = user_id(client, headers)

    row = stored_rows(test_database_url)[0]
    assert GOOD_KEY.encode() not in bytes(row.encrypted_key)
    assert GOOD_KEY.encode() not in bytes(row.wrapped_data_key)
    secret = EncryptedSecret(
        bytes(row.encrypted_key), bytes(row.wrapped_data_key), row.master_key_version
    )
    vault = Vault({1: MASTER_KEY}, 1)
    assert vault.decrypt(secret, SecretContext(owner, "anthropic")) == GOOD_KEY


def test_surrounding_spaces_from_pasting_are_removed(
    client: TestClient, provider: FakeProvider
) -> None:
    response = save(client, sign_in(client), f"  {GOOD_KEY}\n")
    assert response.status_code == 200
    assert provider.calls == [(Provider.ANTHROPIC, GOOD_KEY)]


def test_a_rejected_key_is_not_saved(client: TestClient, test_database_url: str) -> None:
    response = save(client, sign_in(client), BAD_KEY)
    assert response.status_code == 422
    assert "rejected" in response.json()["detail"]
    assert BAD_KEY not in response.text
    assert stored_rows(test_database_url) == []


def test_a_rejected_key_does_not_replace_a_working_one(client: TestClient) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    assert save(client, headers, BAD_KEY).status_code == 422
    keys = client.get("/v1/provider-keys", headers=headers).json()
    assert [(key["last_four"], key["status"]) for key in keys] == [("1234", "valid")]


def test_a_key_that_cannot_be_confirmed_is_saved_as_unchecked(client: TestClient) -> None:
    response = save(client, sign_in(client), UNCONFIRMED_KEY)
    assert response.status_code == 200
    assert response.json()["status"] == "unchecked"
    assert response.json()["last_checked_at"] is None


def test_saving_again_replaces_the_key(client: TestClient, test_database_url: str) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    response = save(client, headers, OTHER_GOOD_KEY)
    assert response.json()["last_four"] == "5678"
    assert len(stored_rows(test_database_url)) == 1


def test_one_key_per_provider_listed_without_secrets(client: TestClient) -> None:
    headers = sign_in(client)
    for name in ("openai", "google", "anthropic"):
        assert save(client, headers, GOOD_KEY, name).status_code == 200
    response = client.get("/v1/provider-keys", headers=headers)
    assert [key["provider"] for key in response.json()] == ["anthropic", "google", "openai"]
    assert set(response.json()[0]) == {"provider", "last_four", "status", "last_checked_at"}
    assert GOOD_KEY not in response.text


def test_the_list_starts_empty(client: TestClient) -> None:
    assert client.get("/v1/provider-keys", headers=sign_in(client)).json() == []


@pytest.mark.parametrize(
    "bad_value",
    ["MARKER", "MARKER key with spaces", "MARKER-new\nline-injected: x", "MARKER" + "x" * 600],
)
def test_badly_formed_keys_are_refused_without_being_repeated(
    client: TestClient, provider: FakeProvider, bad_value: str
) -> None:
    response = save(client, sign_in(client), bad_value)
    assert response.status_code == 422
    assert "MARKER" not in response.text
    assert provider.calls == []


def test_a_key_sent_as_the_wrong_type_is_not_repeated(client: TestClient) -> None:
    response = client.put(
        "/v1/provider-keys/anthropic",
        headers=sign_in(client),
        json={"api_key": {"nested": "MARKER-key"}},
    )
    assert response.status_code == 422
    assert "MARKER" not in response.text


def test_rejected_tokens_are_not_repeated(client: TestClient) -> None:
    response = client.post("/v1/auth/google", json={"id_token": "MARKER" * 2000})
    assert response.status_code == 422
    assert "MARKER" not in response.text


def test_unknown_providers_are_refused(client: TestClient) -> None:
    response = save(client, sign_in(client), GOOD_KEY, "not-a-provider")
    assert response.status_code == 422


def test_rechecking_updates_the_status(client: TestClient, provider: FakeProvider) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    provider.answers[GOOD_KEY] = KeyCheckResult.INVALID

    response = client.post("/v1/provider-keys/anthropic/test", headers=headers)

    assert response.status_code == 200
    assert response.json()["status"] == "invalid"
    assert GOOD_KEY not in response.text
    assert provider.calls[-1] == (Provider.ANTHROPIC, GOOD_KEY)


def test_recheck_can_confirm_an_unchecked_key(client: TestClient, provider: FakeProvider) -> None:
    headers = sign_in(client)
    save(client, headers, UNCONFIRMED_KEY)
    provider.answers[UNCONFIRMED_KEY] = KeyCheckResult.VALID
    response = client.post("/v1/provider-keys/anthropic/test", headers=headers)
    assert response.json()["status"] == "valid"
    assert response.json()["last_checked_at"] is not None


def test_an_outage_during_a_recheck_leaves_the_status_alone(
    client: TestClient, provider: FakeProvider
) -> None:
    headers = sign_in(client)
    saved = save(client, headers, GOOD_KEY).json()
    provider.answers[GOOD_KEY] = KeyCheckResult.UNKNOWN

    assert client.post("/v1/provider-keys/anthropic/test", headers=headers).status_code == 503

    assert client.get("/v1/provider-keys", headers=headers).json() == [saved]


def test_a_recheck_result_is_not_applied_to_a_key_replaced_meanwhile(
    client: TestClient, provider: FakeProvider, test_database_url: str
) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    owner = user_id(client, headers)
    replacement = Vault({1: MASTER_KEY}, 1).encrypt(
        OTHER_GOOD_KEY, SecretContext(owner, "anthropic")
    )
    provider.answers[GOOD_KEY] = KeyCheckResult.INVALID

    async def replace_key() -> None:
        engine = create_async_engine(test_database_url, poolclass=NullPool)
        async with engine.begin() as connection:
            await connection.execute(
                ProviderKey.__table__.update().values(
                    encrypted_key=replacement.ciphertext,
                    wrapped_data_key=replacement.wrapped_data_key,
                    last_four="5678",
                )
            )
        await engine.dispose()

    provider.during_check = replace_key
    response = client.post("/v1/provider-keys/anthropic/test", headers=headers)

    assert response.status_code == 409
    keys = client.get("/v1/provider-keys", headers=headers).json()
    assert [(key["last_four"], key["status"]) for key in keys] == [("5678", "valid")]


def test_rechecking_a_missing_key_is_not_found(client: TestClient) -> None:
    response = client.post("/v1/provider-keys/anthropic/test", headers=sign_in(client))
    assert response.status_code == 404


def test_deleting_removes_the_key(client: TestClient, test_database_url: str) -> None:
    headers = sign_in(client)
    save(client, headers, GOOD_KEY)
    save(client, headers, GOOD_KEY, "openai")

    assert client.delete("/v1/provider-keys/anthropic", headers=headers).status_code == 204

    assert [row.provider for row in stored_rows(test_database_url)] == ["openai"]
    assert client.delete("/v1/provider-keys/anthropic", headers=headers).status_code == 404


@pytest.mark.parametrize(
    ("method", "path"),
    [
        ("GET", "/v1/provider-keys"),
        ("PUT", "/v1/provider-keys/anthropic"),
        ("POST", "/v1/provider-keys/anthropic/test"),
        ("DELETE", "/v1/provider-keys/anthropic"),
    ],
)
def test_every_endpoint_needs_sign_in(
    client: TestClient, provider: FakeProvider, method: str, path: str
) -> None:
    response = client.request(method, path, json={"api_key": GOOD_KEY})
    assert response.status_code == 401
    assert provider.calls == []


def test_people_cannot_see_or_change_each_others_keys(
    client: TestClient, provider: FakeProvider, test_database_url: str
) -> None:
    owner = sign_in(client, "owner")
    other = sign_in(client, "other")
    original = save(client, owner, GOOD_KEY).json()
    calls_before = len(provider.calls)

    assert client.get("/v1/provider-keys", headers=other).json() == []
    assert client.post("/v1/provider-keys/anthropic/test", headers=other).status_code == 404
    assert client.delete("/v1/provider-keys/anthropic", headers=other).status_code == 404

    assert len(provider.calls) == calls_before
    assert client.get("/v1/provider-keys", headers=owner).json() == [original]


def test_two_people_can_save_keys_for_one_provider_separately(client: TestClient) -> None:
    owner = sign_in(client, "owner")
    other = sign_in(client, "other")
    save(client, owner, GOOD_KEY)
    save(client, other, OTHER_GOOD_KEY)

    assert client.delete("/v1/provider-keys/anthropic", headers=other).status_code == 204

    keys = client.get("/v1/provider-keys", headers=owner).json()
    assert [key["last_four"] for key in keys] == ["1234"]


def test_keys_stay_out_of_logs(
    client: TestClient, provider: FakeProvider, caplog: pytest.LogCaptureFixture
) -> None:
    logging.getLogger().addHandler(caplog.handler)
    caplog.set_level(logging.DEBUG)
    try:
        headers = sign_in(client)
        save(client, headers, GOOD_KEY)
        save(client, headers, BAD_KEY)
        save(client, headers, "MARKER bad format")
        client.post("/v1/provider-keys/anthropic/test", headers=headers)
    finally:
        logging.getLogger().removeHandler(caplog.handler)
    assert "MARKER" not in caplog.text


def test_saving_and_checking_keys_is_rate_limited_per_person(
    client: TestClient, provider: FakeProvider
) -> None:
    limited = sign_in(client, "limited")
    unaffected = sign_in(client, "unaffected")
    for _ in range(10):
        assert save(client, limited, GOOD_KEY).status_code == 200
    calls_before = len(provider.calls)

    response = save(client, limited, GOOD_KEY)

    assert response.status_code == 429
    assert int(response.headers["Retry-After"]) > 0
    assert len(provider.calls) == calls_before
    tested = client.post("/v1/provider-keys/anthropic/test", headers=limited)
    assert tested.status_code == 429
    assert save(client, unaffected, GOOD_KEY).status_code == 200


def test_listing_and_deleting_still_work_when_limited(client: TestClient) -> None:
    headers = sign_in(client)
    for _ in range(10):
        save(client, headers, GOOD_KEY)
    assert save(client, headers, GOOD_KEY).status_code == 429
    assert client.get("/v1/provider-keys", headers=headers).status_code == 200
    assert client.delete("/v1/provider-keys/anthropic", headers=headers).status_code == 204


def test_sign_in_and_refresh_are_rate_limited_together(client: TestClient) -> None:
    for _ in range(19):
        assert client.post("/v1/auth/google", json={"id_token": "person"}).status_code == 200
    assert client.post("/v1/auth/refresh", json={"refresh_token": "x"}).status_code == 401

    response = client.post("/v1/auth/google", json={"id_token": "person"})
    assert response.status_code == 429
    assert "Retry-After" in response.headers
    assert client.post("/v1/auth/refresh", json={"refresh_token": "x"}).status_code == 429
