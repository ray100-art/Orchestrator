"""Searching a person's chats: titles and every message, imported or started here.

PostgreSQL full-text search with the ``simple`` dictionary, so no language is assumed and nothing
is sent to a provider. Each word of the query matches as a prefix, and all must appear. A chat
appears once, with its best-matching message.
"""

import re
import uuid
from datetime import datetime
from typing import Annotated

from fastapi import APIRouter, Depends, Query, Request
from pydantic import BaseModel
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.models import MessageRole, Provider
from orchestrator_api.rate_limit import enforce

router = APIRouter(prefix="/v1/search")

MAX_WORDS = 8
# Characters from Unicode's private-use area mark highlights while PostgreSQL builds snippets.
_START = chr(0xE000)
_STOP = chr(0xE001)
_WORD = re.compile(r"[^\W_]+")
_LINE_BREAKS = frozenset("\r\n\t")
_HEADLINE_OPTIONS = f"StartSel={_START}, StopSel={_STOP}, MaxWords=30, MinWords=12, MaxFragments=1"

_SEARCH = text(
    """
    WITH query AS (SELECT to_tsquery('simple', :query) AS q),
    hits AS (
        SELECT DISTINCT ON (m.chat_id)
            m.chat_id, m.id AS message_id, m.role, m.content,
            ts_rank(to_tsvector('simple'::regconfig, m.content), query.q) AS rank
        FROM messages m
        JOIN chats c ON c.id = m.chat_id
        CROSS JOIN query
        WHERE c.user_id = :user_id
          AND to_tsvector('simple'::regconfig, m.content) @@ query.q
        ORDER BY m.chat_id, rank DESC, m.created_at DESC
    )
    SELECT
        c.id, c.title, c.provider, c.model, c.imported_from, c.created_at, c.updated_at,
        hits.message_id, hits.role,
        CASE WHEN hits.content IS NULL THEN NULL ELSE ts_headline(
            'simple', hits.content, query.q, :headline_options
        ) END AS snippet,
        to_tsvector('simple'::regconfig, c.title) @@ query.q AS title_matches
    FROM chats c
    CROSS JOIN query
    LEFT JOIN hits ON hits.chat_id = c.id
    WHERE c.user_id = :user_id
      AND (hits.chat_id IS NOT NULL OR to_tsvector('simple'::regconfig, c.title) @@ query.q)
    ORDER BY title_matches DESC, COALESCE(hits.rank, 0) DESC, c.updated_at DESC, c.id
    LIMIT :limit
    """
)


class Snippet(BaseModel):
    text: str
    # Where the matched words are, as [start, end) character positions in ``text``.
    highlights: list[tuple[int, int]]


class SearchHit(BaseModel):
    chat_id: uuid.UUID
    title: str
    provider: Provider
    model: str
    imported_from: str | None
    updated_at: datetime
    # The best-matching message, or None when only the title matched.
    message_id: uuid.UUID | None
    role: MessageRole | None
    snippet: Snippet | None
    title_highlights: list[tuple[int, int]]


class SearchResponse(BaseModel):
    hits: list[SearchHit]


def query_words(query: str) -> list[str]:
    """Letters and digits only, so nothing in the query can change the search's syntax."""
    return [word.lower() for word in _WORD.findall(query)][:MAX_WORDS]


def _tsquery(words: list[str]) -> str:
    return " & ".join(f"{word}:*" for word in words)


def _marked(value: str) -> Snippet:
    """Turns PostgreSQL's marks into positions, so no markup reaches the app."""
    plain: list[str] = []
    highlights: list[tuple[int, int]] = []
    start = None
    length = 0
    for character in value:
        if character == _START:
            start = length
        elif character == _STOP:
            if start is not None and length > start:
                highlights.append((start, length))
            start = None
        else:
            # Line breaks become spaces, one for one, so positions stay right.
            plain.append(" " if character in _LINE_BREAKS else character)
            length += 1
    return Snippet(text="".join(plain), highlights=highlights)


def title_highlights(title: str, words: list[str]) -> list[tuple[int, int]]:
    found = []
    for match in _WORD.finditer(title):
        if any(match.group().lower().startswith(word) for word in words):
            found.append((match.start(), match.end()))
    return found


def limit_searches(request: Request, session: CurrentSession) -> None:
    enforce(request.app.state.search_rate_limiter, str(session.user_id))


async def find(db: AsyncSession, user_id: uuid.UUID, q: str, limit: int = 20) -> list[SearchHit]:
    """The best match in each of a person's chats, best first."""
    words = query_words(q)
    if not words:
        return []
    rows = (
        await db.execute(
            _SEARCH,
            {
                "query": _tsquery(words),
                "user_id": user_id,
                "limit": limit,
                "headline_options": _HEADLINE_OPTIONS,
            },
        )
    ).all()
    return [
        SearchHit(
            chat_id=row.id,
            title=row.title,
            provider=row.provider,
            model=row.model,
            imported_from=row.imported_from,
            updated_at=row.updated_at,
            message_id=row.message_id,
            role=row.role,
            snippet=None if row.snippet is None else _marked(row.snippet),
            title_highlights=title_highlights(row.title, words),
        )
        for row in rows
    ]


@router.get("", dependencies=[Depends(limit_searches)])
async def search(
    session: CurrentSession,
    db: Database,
    q: Annotated[str, Query(max_length=200)],
    limit: Annotated[int, Query(ge=1, le=50)] = 20,
) -> SearchResponse:
    return SearchResponse(hits=await find(db, session.user_id, q, limit))
