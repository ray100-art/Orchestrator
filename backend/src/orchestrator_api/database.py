"""Database connections."""

from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine


def create_engine(database_url: str) -> AsyncEngine:
    # hide_parameters keeps stored values, such as emails and tokens, out of error messages.
    return create_async_engine(database_url, pool_pre_ping=True, hide_parameters=True)
