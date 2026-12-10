"""Application setup and the health endpoint."""

import logging
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, Response, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker

from orchestrator_api.agent_models import ModelCaller, create_model_caller
from orchestrator_api.agent_runs import AgentRunner
from orchestrator_api.agent_tools import ToolConnector, connect_mcp, connect_public_mcp
from orchestrator_api.agents_api import (
    agents_router,
    approvals_router,
    runs_router,
    tool_servers_router,
)
from orchestrator_api.auth import router as auth_router
from orchestrator_api.automations import AutomationScheduler
from orchestrator_api.automations_api import automations_router, webhooks_router
from orchestrator_api.chats import ReplyRunner
from orchestrator_api.chats import router as chats_router
from orchestrator_api.config import Settings
from orchestrator_api.database import create_engine
from orchestrator_api.google_auth import GoogleVerifier, create_google_verifier
from orchestrator_api.imports import router as imports_router
from orchestrator_api.logging_config import configure_logging
from orchestrator_api.models_api import ModelCache
from orchestrator_api.models_api import router as models_router
from orchestrator_api.provider_checks import KeyChecker, create_key_checker
from orchestrator_api.provider_keys import router as provider_keys_router
from orchestrator_api.provider_models import ModelLister, create_model_lister
from orchestrator_api.provider_streams import ChatStreamer, create_chat_streamer
from orchestrator_api.rate_limit import RateLimiter
from orchestrator_api.search import router as search_router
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
    google_verifier: GoogleVerifier | None = None,
    key_checker: KeyChecker | None = None,
    chat_streamer: ChatStreamer | None = None,
    model_lister: ModelLister | None = None,
    model_caller: ModelCaller | None = None,
    tool_connector: ToolConnector | None = None,
    check_schedules: bool = True,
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

    reply_runner = ReplyRunner()
    session_factory = async_sessionmaker(engine, expire_on_commit=False)
    agent_runner = AgentRunner(session_factory)
    scheduler = AutomationScheduler(session_factory, agent_runner)

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        # Agent runs that were working when the server stopped carry on from their last step.
        try:
            resumed = await agent_runner.resume_unfinished(app.state)
            if resumed:
                logger.info("Resumed %d agent runs", resumed)
        except Exception as error:
            logger.error("Resuming agent runs failed: %s", type(error).__name__)
        if check_schedules:
            scheduler.begin(app.state)
        yield
        await scheduler.close()
        # Replies still being written are saved as stopped, not left in progress.
        await reply_runner.stop_all()
        # Agent runs are left as working, to carry on at the next start.
        await agent_runner.close()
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
    app.state.session_factory = session_factory
    app.state.environment = settings.environment
    app.state.access_token_secret = settings.access_token_secret.get_secret_value()
    app.state.client_ip_header = settings.client_ip_header
    if google_verifier is None and settings.google_client_id:
        google_verifier = create_google_verifier(settings.google_client_id)
    app.state.google_verifier = google_verifier
    app.state.key_checker = key_checker or create_key_checker()
    app.state.auth_rate_limiter = RateLimiter(limit=20, window_seconds=60)
    app.state.key_rate_limiter = RateLimiter(limit=10, window_seconds=60)
    app.state.chat_streamer = chat_streamer or create_chat_streamer()
    app.state.chat_rate_limiter = RateLimiter(limit=20, window_seconds=60)
    app.state.reply_runner = reply_runner
    app.state.model_lister = model_lister or create_model_lister()
    app.state.model_cache = ModelCache()
    app.state.models_rate_limiter = RateLimiter(limit=30, window_seconds=60)
    app.state.import_rate_limiter = RateLimiter(limit=10, window_seconds=60 * 60)
    app.state.search_rate_limiter = RateLimiter(limit=60, window_seconds=60)
    app.state.model_caller = model_caller or create_model_caller()
    # In production every connection, not only adding a server, must lead to a public address:
    # a name can be pointed somewhere else after the server was added.
    app.state.tool_connector = tool_connector or (
        connect_public_mcp if is_production else connect_mcp
    )
    app.state.agent_runner = agent_runner
    app.state.agent_rate_limiter = RateLimiter(limit=30, window_seconds=60)
    app.state.webhook_rate_limiter = RateLimiter(limit=10, window_seconds=60)
    app.state.automation_scheduler = scheduler
    app.include_router(auth_router)
    app.include_router(provider_keys_router)
    app.include_router(chats_router)
    app.include_router(models_router)
    app.include_router(imports_router)
    app.include_router(search_router)
    app.include_router(tool_servers_router)
    app.include_router(agents_router)
    app.include_router(runs_router)
    app.include_router(approvals_router)
    app.include_router(automations_router)
    app.include_router(webhooks_router)

    @app.exception_handler(RequestValidationError)
    async def validation_failed(_: Request, error: RequestValidationError) -> JSONResponse:
        # FastAPI's default repeats the submitted value, which could be an API key or token.
        details = [
            {"type": item["type"], "loc": item["loc"], "msg": item["msg"]}
            for item in error.errors()
        ]
        return JSONResponse({"detail": details}, status.HTTP_422_UNPROCESSABLE_CONTENT)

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
