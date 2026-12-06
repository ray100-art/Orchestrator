"""Importing chats from another app's export, such as ChatGPT's or Claude's.

The export is sent as the raw request body: the zip as downloaded, or its ``conversations.json``.
Everything is saved in one transaction, so a failed import leaves nothing behind. Chats already
imported from the same app are skipped, so importing a newer export adds only what's new.
"""

import uuid
from datetime import UTC, datetime, timedelta
from typing import Annotated

import anyio
from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from pydantic import BaseModel
from sqlalchemy import select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.export_formats import (
    MAX_UPLOAD_BYTES,
    ExportError,
    ExportErrorCode,
    ExportSource,
    ImportedChat,
    parse_export,
)
from orchestrator_api.models import Chat, ImportSource, Message, MessageRole, Provider
from orchestrator_api.provider_models import DEFAULT_MODELS
from orchestrator_api.rate_limit import enforce

router = APIRouter(prefix="/v1/imports")

_PROVIDERS = {ExportSource.CHATGPT: Provider.OPENAI, ExportSource.CLAUDE: Provider.ANTHROPIC}
# Shown on imported replies when the export doesn't say which model wrote them.
UNKNOWN_MODEL = "imported"

_MESSAGES = {
    ExportErrorCode.TOO_LARGE: "This export is too large to import",
    ExportErrorCode.NOT_AN_EXPORT: "This file isn't a chat export from this app",
    ExportErrorCode.DAMAGED: "This file is damaged and can't be read",
}


class ImportResponse(BaseModel):
    chats_added: int
    # Already imported from an earlier export.
    chats_skipped: int
    messages_added: int


def _refuse(code: ExportErrorCode) -> HTTPException:
    status_code = (
        status.HTTP_413_CONTENT_TOO_LARGE
        if code is ExportErrorCode.TOO_LARGE
        else status.HTTP_422_UNPROCESSABLE_CONTENT
    )
    return HTTPException(status_code, {"code": code.value, "message": _MESSAGES[code]})


def limit_imports(request: Request, session: CurrentSession) -> None:
    """Each import reads a large file, so keep them few."""
    enforce(request.app.state.import_rate_limiter, str(session.user_id))


async def _read_body(request: Request) -> bytes:
    """The body, refused as soon as it passes the size limit."""
    declared = request.headers.get("content-length")
    if declared is not None and declared.isdigit() and int(declared) > MAX_UPLOAD_BYTES:
        raise _refuse(ExportErrorCode.TOO_LARGE)
    chunks: list[bytes] = []
    size = 0
    async for chunk in request.stream():
        size += len(chunk)
        if size > MAX_UPLOAD_BYTES:
            raise _refuse(ExportErrorCode.TOO_LARGE)
        chunks.append(chunk)
    return b"".join(chunks)


@router.post("", dependencies=[Depends(limit_imports)])
async def import_chats(
    request: Request,
    session: CurrentSession,
    db: Database,
    source: Annotated[ExportSource, Query()],
) -> ImportResponse:
    body = await _read_body(request)
    try:
        # Parsing a large file takes a while, so it runs off the event loop.
        chats = await anyio.to_thread.run_sync(parse_export, source, body)
    except ExportError as error:
        raise _refuse(error.code) from None
    del body

    imported_from = ImportSource(source.value)
    known = set(
        (
            await db.scalars(
                select(Chat.source_id).where(
                    Chat.user_id == session.user_id, Chat.imported_from == imported_from.value
                )
            )
        ).all()
    )
    provider = _PROVIDERS[source]
    added = skipped = messages = 0
    seen: set[str] = set()
    for imported in chats:
        if imported.source_id in known or imported.source_id in seen:
            skipped += 1
            continue
        seen.add(imported.source_id)
        messages += await _save_chat(db, session.user_id, imported_from, provider, imported)
        added += 1
    try:
        await db.commit()
    except IntegrityError:
        # Another import of the same export saved these chats first.
        await db.rollback()
        raise HTTPException(
            status.HTTP_409_CONFLICT,
            {"code": "import_in_progress", "message": "This export is already being imported"},
        ) from None
    return ImportResponse(chats_added=added, chats_skipped=skipped, messages_added=messages)


async def _save_chat(
    db: AsyncSession,
    user_id: uuid.UUID,
    imported_from: ImportSource,
    provider: Provider,
    imported: ImportedChat,
) -> int:
    now = datetime.now(UTC)
    created = imported.created_at or imported.messages[0].created_at or now
    chat = Chat(
        user_id=user_id,
        title=imported.title,
        provider=provider.value,
        # Carrying on uses the provider's default model with the person's own key.
        model=DEFAULT_MODELS[provider],
        imported_from=imported_from.value,
        source_id=imported.source_id,
        created_at=created,
        updated_at=imported.updated_at or created,
    )
    db.add(chat)
    await db.flush()

    ids: dict[str, uuid.UUID] = {}
    rows: list[Message] = []
    # Versions are ordered by time, so messages without one get a time just after the last.
    last_time = created
    for item in imported.messages:
        when = item.created_at or last_time + timedelta(microseconds=1)
        last_time = max(last_time, when)
        message_id = uuid.uuid4()
        ids[item.key] = message_id
        is_reply = item.role == "assistant"
        rows.append(
            Message(
                id=message_id,
                chat_id=chat.id,
                parent_id=ids.get(item.parent_key) if item.parent_key else None,
                role=MessageRole.ASSISTANT.value if is_reply else MessageRole.USER.value,
                content=item.text,
                provider=provider.value if is_reply else None,
                model=(item.model or UNKNOWN_MODEL) if is_reply else None,
                created_at=when,
            )
        )
    db.add_all(rows)
    await db.flush()
    chat.active_message_id = ids.get(imported.active_key or "") or _newest_leaf(rows)
    await db.flush()
    return len(rows)


def _newest_leaf(rows: list[Message]) -> uuid.UUID:
    parents = {row.parent_id for row in rows}
    leaves = [row for row in rows if row.id not in parents]
    return max(leaves, key=lambda row: row.created_at).id
