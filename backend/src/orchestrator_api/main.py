"""Application setup and the health endpoint."""

import logging
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager

from fastapi import FastAPI, Response, status
from pydantic import BaseModel
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncEngine

from orchestrator_api.config import Settings
from orchestrator_api.database import create_engine
from orchestrator_api.logging_config import configure_logging
from orchestrator_api.vault import Vault, parse_master_keys

logger = logging.getLogger(__name__)

DatabaseCheck = Callable[[], Awaitable[None]]


class HealthResponse(BaseModel):
    status: str
    database: str


def _engine_check(engine: AsyncEngine) -> DatabaseCheck:
    async def check() -> None:
        async with engine.connect() as connection:
            await connection.execute(text("SELECT 1"))

    return check


def create_app(
    settings: Settings | None = None,
    database_check: DatabaseCheck | None = None,
) -> FastAPI:
    settings = settings or Settings()
    configure_logging()

    # Fail at startup, not on the first user request, if the master keys are wrong.
    vault = Vault(
        parse_master_keys(settings.master_keys.get_secret_value()),
        settings.active_master_key_version,
    )
    engine = create_engine(settings.database_url.get_secret_value())
    check_database = database_check or _engine_check(engine)

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        yield
        await engine.dispose()

    is_production = settings.environment == "production"
    app = FastAPI(
        title="Orchestrator API",
        lifespan=lifespan,
        docs_url=None if is_production else "/docs",
        redoc_url=None,
        openapi_url=None if is_production else "/openapi.json",
    )
    app.state.vault = vault

    @app.get("/health")
    async def health(response: Response) -> HealthResponse:
        try:
            await check_database()
        except Exception as error:
            # The type only: driver messages can contain connection details.
            logger.error("Database health check failed: %s", type(error).__name__)
            response.status_code = status.HTTP_503_SERVICE_UNAVAILABLE
            return HealthResponse(status="unavailable", database="unavailable")
        return HealthResponse(status="ok", database="ok")

    return app
