# Orchestrator backend

Python service for accounts, encrypted API keys and, in later phases, chats and agents.

## Setup

Requires [uv](https://docs.astral.sh/uv/) and, for the database, Docker Desktop.

```powershell
uv sync
Copy-Item .env.example .env
uv run python -m orchestrator_api.vault   # prints a master key to put in .env
docker compose up -d
uv run uvicorn --factory orchestrator_api.main:create_app --reload
```

Keep the master key safe. Stored API keys can't be recovered without it.

## Checks

```powershell
uv run pytest
uv run ruff check .
```
