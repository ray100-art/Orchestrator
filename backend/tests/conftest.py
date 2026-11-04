"""Real-database test setup. These tests only ever write to a separate database."""

import asyncio
import os
from collections.abc import AsyncIterator, Iterator
from pathlib import Path

import pytest
from alembic import command
from alembic.config import Config
from pydantic import ValidationError
from sqlalchemy import text
from sqlalchemy.engine import make_url
from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine
from sqlalchemy.pool import NullPool

from orchestrator_api.config import DatabaseSettings
from orchestrator_api.database import create_engine

TEST_DATABASE = "orchestrator_test"
PYPROJECT = Path(__file__).parents[1] / "pyproject.toml"


async def _recreate_test_database(admin_url: str) -> None:
    # Any existing database on the server works for issuing CREATE DATABASE.
    engine = create_async_engine(admin_url, isolation_level="AUTOCOMMIT", poolclass=NullPool)
    try:
        async with engine.connect() as connection:
            drop = f'DROP DATABASE IF EXISTS "{TEST_DATABASE}" WITH (FORCE)'
            await connection.execute(text(drop))
            await connection.execute(text(f'CREATE DATABASE "{TEST_DATABASE}"'))
    finally:
        await engine.dispose()


@pytest.fixture(scope="session")
def alembic_config() -> Config:
    return Config(toml_file=str(PYPROJECT))


@pytest.fixture(scope="session")
def test_database_url(alembic_config: Config) -> Iterator[str]:
    """A freshly migrated test database. Skips only if no database is configured at all."""
    try:
        configured_url = DatabaseSettings().database_url.get_secret_value()
    except ValidationError:
        pytest.skip("No database configured. Create backend/.env to run these tests.")

    url = make_url(configured_url).set(database=TEST_DATABASE).render_as_string(hide_password=False)
    try:
        asyncio.run(_recreate_test_database(configured_url))
    except OSError:
        pytest.fail(
            "The database isn't reachable. Run 'docker compose up -d' in backend/.",
            pytrace=False,
        )

    # The migration environment reads this setting. It also overrides .env.
    previous = os.environ.get("ORCHESTRATOR_DATABASE_URL")
    os.environ["ORCHESTRATOR_DATABASE_URL"] = url
    try:
        command.upgrade(alembic_config, "head")
        yield url
    finally:
        if previous is None:
            del os.environ["ORCHESTRATOR_DATABASE_URL"]
        else:
            os.environ["ORCHESTRATOR_DATABASE_URL"] = previous


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


@pytest.fixture
async def engine(test_database_url: str) -> AsyncIterator[AsyncEngine]:
    """An engine on an empty test database. Tests can't see each other's rows."""
    engine = create_engine(test_database_url)
    async with engine.begin() as connection:
        await connection.execute(text("TRUNCATE users CASCADE"))
    yield engine
    await engine.dispose()
