# Orchestrator backend

Python service for accounts, encrypted API keys and, in later phases, chats and agents.

## Setup

Requires [uv](https://docs.astral.sh/uv/) and, for the database, Docker Desktop.

```powershell
uv sync
Copy-Item .env.example .env
uv run python -m orchestrator_api.vault   # run twice: a master key and an access token secret for .env
docker compose up -d
uv run alembic upgrade head
uv run uvicorn --factory orchestrator_api.main:create_app --reload
```

Keep the master key safe. Stored API keys can't be recovered without it.

Google sign-in returns 503 until `ORCHESTRATOR_GOOGLE_CLIENT_ID` is set to the Web client ID from Google Cloud. Production won't start without it.

## Database changes

After changing `src/orchestrator_api/models.py`, generate a migration and review it before applying it:

```powershell
uv run alembic revision --autogenerate -m "describe the change"
uv run alembic upgrade head
```

## Checks

```powershell
uv run pytest
uv run ruff check .
```

Database tests use a separate `orchestrator_test` database, which they delete and recreate on each run. They need the Docker database running, and they're skipped if no database is configured.

## Hosting

The API runs on Render from `Dockerfile` and the repository's `render.yaml`. See [docs/hosting.md](../docs/hosting.md).
