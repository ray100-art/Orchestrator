import base64
import logging

import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from orchestrator_api.config import Settings
from orchestrator_api.main import create_app
from orchestrator_api.vault import VaultConfigError

DB_PASSWORD = "MARKER-db-password"
MASTER_KEY = base64.b64encode(bytes(32)).decode()
ACCESS_TOKEN_SECRET = "MARKER-access-token-secret-at-least-32-bytes"


def make_settings(**overrides: object) -> Settings:
    values = {
        "environment": "test",
        "database_url": f"postgresql+asyncpg://user:{DB_PASSWORD}@127.0.0.1:1/none",
        "master_keys": f"1:{MASTER_KEY}",
        "active_master_key_version": 1,
        "access_token_secret": ACCESS_TOKEN_SECRET,
        "google_client_id": "test-client-id",
    }
    return Settings(_env_file=None, **(values | overrides))


async def healthy() -> None:
    return None


async def broken() -> None:
    raise ConnectionError(f"could not connect with password {DB_PASSWORD}")


def test_health_ok() -> None:
    with TestClient(create_app(make_settings(), database_check=healthy)) as client:
        response = client.get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "database": "ok"}


def test_health_reports_database_failure_without_details(
    caplog: pytest.LogCaptureFixture,
) -> None:
    app = create_app(make_settings(), database_check=broken)
    logging.getLogger().addHandler(caplog.handler)
    with TestClient(app) as client:
        response = client.get("/health")
    assert response.status_code == 503
    assert response.json() == {"status": "unavailable", "database": "unavailable"}
    assert DB_PASSWORD not in response.text
    assert "ConnectionError" in caplog.text
    assert DB_PASSWORD not in caplog.text


def test_health_with_unreachable_real_database_returns_503() -> None:
    with TestClient(create_app(make_settings())) as client:
        response = client.get("/health")
    assert response.status_code == 503
    assert DB_PASSWORD not in response.text


def test_startup_fails_with_a_bad_master_key() -> None:
    with pytest.raises(VaultConfigError):
        create_app(make_settings(master_keys="1:AAAA"), database_check=healthy)


def test_settings_do_not_reveal_secrets() -> None:
    settings = make_settings()
    assert DB_PASSWORD not in repr(settings)
    assert MASTER_KEY not in repr(settings)
    assert ACCESS_TOKEN_SECRET not in repr(settings)


def test_startup_fails_with_a_short_access_token_secret() -> None:
    with pytest.raises(ValidationError) as caught:
        make_settings(access_token_secret="MARKER-short")
    assert "MARKER-short" not in str(caught.value)


def test_production_requires_a_google_client_id() -> None:
    with pytest.raises(ValidationError):
        make_settings(environment="production", google_client_id=None)
    make_settings(environment="development", google_client_id=None)


def test_api_docs_are_off_in_production() -> None:
    production = create_app(make_settings(environment="production"), database_check=healthy)
    with TestClient(production) as client:
        assert client.get("/docs").status_code == 404
        assert client.get("/openapi.json").status_code == 404

    development = create_app(make_settings(environment="development"), database_check=healthy)
    with TestClient(development) as client:
        assert client.get("/docs").status_code == 200


def test_a_hosts_postgres_address_is_turned_into_an_asyncpg_one() -> None:
    from orchestrator_api.config import asyncpg_url

    neon = "postgresql://u:p@ep-x.eu-central-1.aws.neon.tech/neondb?sslmode=require&channel_binding=require"
    assert asyncpg_url(neon) == (
        "postgresql+asyncpg://u:p@ep-x.eu-central-1.aws.neon.tech/neondb?ssl=require"
    )
    local = "postgresql+asyncpg://u:p@127.0.0.1:5434/orchestrator"
    assert asyncpg_url(local) == local
