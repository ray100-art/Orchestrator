"""Tests against a real PostgreSQL database, set up by conftest.py."""

import base64
import uuid
from datetime import UTC, datetime, timedelta

import pytest
from alembic import command
from alembic.config import Config
from fastapi.testclient import TestClient
from sqlalchemy import func, inspect, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker

from orchestrator_api.config import Settings
from orchestrator_api.main import create_app
from orchestrator_api.models import Provider, ProviderKey, ProviderKeyStatus, Session, User
from orchestrator_api.vault import EncryptedSecret, SecretContext, Vault, VaultError

pytestmark = pytest.mark.anyio

MARKER_EMAIL = "MARKER-user@example.com"
PROVIDER_KEY = "MARKER-provider-key-1234"


def make_user(subject: str = "subject-1") -> User:
    return User(id=uuid.uuid4(), google_subject=subject, email=MARKER_EMAIL, name="Test User")


def make_session(user: User, token_hash: bytes = b"\x01" * 32) -> Session:
    return Session(
        user_id=user.id,
        refresh_token_hash=token_hash,
        expires_at=datetime.now(UTC) + timedelta(days=30),
    )


def make_key(user: User, **overrides: object) -> ProviderKey:
    values = {
        "user_id": user.id,
        "provider": Provider.ANTHROPIC.value,
        "encrypted_key": b"ciphertext",
        "wrapped_data_key": b"wrapped",
        "master_key_version": 1,
        "last_four": "1234",
    }
    return ProviderKey(**(values | overrides))


async def save(engine: AsyncEngine, *rows: object) -> None:
    # expire_on_commit=False lets tests keep using these objects, such as user.id, afterwards.
    async with async_sessionmaker(engine, expire_on_commit=False)() as session, session.begin():
        session.add_all(rows)


async def count(engine: AsyncEngine, model: type) -> int:
    async with async_sessionmaker(engine)() as session:
        return await session.scalar(select(func.count()).select_from(model))


def test_migrations_match_the_models(alembic_config: Config, test_database_url: str) -> None:
    command.check(alembic_config)


def test_migration_can_be_undone_and_reapplied(
    alembic_config: Config, test_database_url: str
) -> None:
    command.downgrade(alembic_config, "base")
    command.upgrade(alembic_config, "head")
    command.check(alembic_config)


async def test_migration_creates_the_tables(engine: AsyncEngine) -> None:
    async with engine.connect() as connection:
        tables = await connection.run_sync(lambda sync: inspect(sync).get_table_names())
    assert {"users", "sessions", "provider_keys"} <= set(tables)


async def test_new_rows_get_timestamps_and_default_status(engine: AsyncEngine) -> None:
    user = make_user()
    key = make_key(user)
    async with async_sessionmaker(engine, expire_on_commit=False)() as session:
        async with session.begin():
            session.add(user)
            await session.flush()
            session.add(key)
    assert user.created_at.tzinfo is not None
    assert key.status == ProviderKeyStatus.UNCHECKED
    assert key.last_checked_at is None


async def test_google_subject_is_unique(engine: AsyncEngine) -> None:
    await save(engine, make_user("same"))
    with pytest.raises(IntegrityError):
        await save(engine, make_user("same"))


async def test_refresh_token_hash_is_unique(engine: AsyncEngine) -> None:
    first, second = make_user("first"), make_user("second")
    await save(engine, first, second)
    await save(engine, make_session(first))
    with pytest.raises(IntegrityError):
        await save(engine, make_session(second))


async def test_one_key_per_user_and_provider(engine: AsyncEngine) -> None:
    first, second = make_user("first"), make_user("second")
    await save(engine, first, second)
    await save(
        engine,
        make_key(first),
        make_key(first, provider=Provider.OPENAI.value),
        make_key(second),
    )
    with pytest.raises(IntegrityError):
        await save(engine, make_key(first))


@pytest.mark.parametrize(
    "overrides",
    [
        {"provider": "not-a-provider"},
        {"status": "not-a-status"},
        {"last_four": "123"},
        {"last_four": "12345"},
    ],
)
async def test_invalid_key_values_are_rejected(
    engine: AsyncEngine, overrides: dict[str, str]
) -> None:
    user = make_user()
    await save(engine, user)
    with pytest.raises(IntegrityError):
        await save(engine, make_key(user, **overrides))


async def test_key_needs_an_existing_user(engine: AsyncEngine) -> None:
    with pytest.raises(IntegrityError):
        await save(engine, make_key(make_user()))


async def test_deleting_a_user_removes_only_their_data(engine: AsyncEngine) -> None:
    leaving, staying = make_user("leaving"), make_user("staying")
    await save(engine, leaving, staying)
    await save(
        engine,
        make_session(leaving, b"\x01" * 32),
        make_session(staying, b"\x02" * 32),
        make_key(leaving),
        make_key(staying),
    )

    async with async_sessionmaker(engine)() as session, session.begin():
        await session.delete(await session.get(User, leaving.id))

    assert await count(engine, User) == 1
    async with async_sessionmaker(engine)() as session:
        assert (await session.scalars(select(Session.user_id))).all() == [staying.id]
        assert (await session.scalars(select(ProviderKey.user_id))).all() == [staying.id]


async def test_database_errors_do_not_reveal_stored_values(engine: AsyncEngine) -> None:
    await save(engine, make_user("same"))
    with pytest.raises(IntegrityError) as caught:
        await save(engine, make_user("same"))
    assert MARKER_EMAIL not in str(caught.value)


async def test_key_survives_storage_but_not_being_copied_to_another_user(
    engine: AsyncEngine,
) -> None:
    vault = Vault({1: bytes(32)}, 1)
    owner, other = make_user("owner"), make_user("other")
    await save(engine, owner, other)

    context = SecretContext(user_id=str(owner.id), provider=Provider.ANTHROPIC.value)
    secret = vault.encrypt(PROVIDER_KEY, context)
    await save(
        engine,
        make_key(
            owner,
            encrypted_key=secret.ciphertext,
            wrapped_data_key=secret.wrapped_data_key,
            master_key_version=secret.master_key_version,
        ),
    )

    async with async_sessionmaker(engine)() as session:
        row = await session.scalar(select(ProviderKey))
    assert PROVIDER_KEY.encode() not in row.encrypted_key
    stored = EncryptedSecret(row.encrypted_key, row.wrapped_data_key, row.master_key_version)

    assert vault.decrypt(stored, context) == PROVIDER_KEY
    with pytest.raises(VaultError):
        vault.decrypt(stored, SecretContext(str(other.id), Provider.ANTHROPIC.value))


def test_health_reports_ok_against_a_real_database(test_database_url: str) -> None:
    settings = Settings(
        _env_file=None,
        environment="test",
        database_url=test_database_url,
        master_keys=f"1:{base64.b64encode(bytes(32)).decode()}",
        active_master_key_version=1,
        access_token_secret="test-access-token-secret-at-least-32-bytes",
    )
    with TestClient(create_app(settings)) as client:
        response = client.get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "database": "ok"}
