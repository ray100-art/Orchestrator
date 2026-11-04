# Orchestrator backend

Python service for accounts, encrypted API keys and, in later phases, chats and agents.

## Setup

Requires [uv](https://docs.astral.sh/uv/) and, for the database, Docker Desktop.

```powershell
uv sync
Copy-Item .env.example .env
uv run python -m orchestrator_api.vault   # prints a master key to put in .env
docker compose up -d
uv run alembic upgrade head
uv run uvicorn --factory orchestrator_api.main:create_app --reload
```

Keep the master key safe. Stored API keys can't be recovered without it.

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
