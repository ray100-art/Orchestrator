"""Chats: listing, creating, renaming and deleting them, and streaming replies.

Each chat is a tree of messages. Regenerating a reply or editing a message adds a sibling, and
``active_message_id`` marks the last message of the version being shown. Every query is limited
to the signed-in person's chats. Message text and replies are never logged.

A reply streams as server-sent events: ``start`` with the saved messages, ``text`` for each piece,
then ``done`` or ``error`` with the saved reply. Every event carries the reply's ID and a number,
``seq``, counting from 1.

A reply is written in its own task, so it carries on when the app disconnects, which on a phone
happens whenever the person switches apps or networks. The app follows it again from the last
number it received, and stops it with a separate request. Stopping keeps the text so far, saved
as stopped.

The app can give a new message its own ID. Sending the same ID and text again, after a dropped
connection for example, replays the saved result instead of adding the message twice.
"""

import asyncio
import base64
import binascii
import contextlib
import json
import logging
import time
import uuid
from collections.abc import AsyncIterator, Sequence
from contextlib import aclosing
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from enum import StrEnum
from typing import Annotated, Any

import anyio
from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field, field_validator, model_validator
from sqlalchemy import and_, delete, func, or_, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession
from starlette.types import Send

from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.models import (
    Chat,
    Message,
    MessageRole,
    MessageStatus,
    Provider,
    ProviderKey,
    UsageEvent,
)
from orchestrator_api.provider_streams import (
    ChatRequest,
    ChatTurn,
    FinishReason,
    ProviderError,
    ReplyEnd,
    Role,
    TextPiece,
)
from orchestrator_api.rate_limit import enforce
from orchestrator_api.vault import EncryptedSecret, SecretContext

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/v1/chats")

DEFAULT_TITLE = "New chat"
MAX_MESSAGE_CHARACTERS = 32_000
MAX_TITLE_CHARACTERS = 200
_TITLE_FROM_MESSAGE_CHARACTERS = 60
MAX_ACTIVE_REPLIES_PER_PERSON = 3
# A reply that runs longer is stopped. One still marked streaming well after that was cut off by
# a server restart, so it counts as failed.
MAX_REPLY_SECONDS = 10 * 60
_STALE_AFTER = timedelta(seconds=MAX_REPLY_SECONDS + 5 * 60)
_DEFAULT_PAGE_SIZE = 30
_MAX_PAGE_SIZE = 100


class ChatOrigin(StrEnum):
    """Where a chat started, for filtering the list."""

    HERE = "here"
    IMPORTED = "imported"


class ChatErrorCode(StrEnum):
    """Fixed codes the app turns into its own wording. Provider failures add ProviderErrorCode."""

    CHAT_NOT_FOUND = "chat_not_found"
    MESSAGE_NOT_FOUND = "message_not_found"
    # The app's message ID belongs to a different message.
    MESSAGE_ID_IN_USE = "message_id_in_use"
    KEY_MISSING = "key_missing"
    REPLY_IN_PROGRESS = "reply_in_progress"
    TOO_MANY_REPLIES = "too_many_replies"
    # The reply hit the provider's output limit. Its status stays complete.
    CUT_SHORT = "cut_short"
    BLOCKED = "blocked"
    TIME_LIMIT = "time_limit"
    # The server stopped while the reply was streaming.
    INTERRUPTED = "interrupted"
    SERVER_ERROR = "server_error"


def _error(status_code: int, code: ChatErrorCode, message: str) -> HTTPException:
    return HTTPException(status_code, {"code": code.value, "message": message})


def _chat_not_found() -> HTTPException:
    return _error(status.HTTP_404_NOT_FOUND, ChatErrorCode.CHAT_NOT_FOUND, "Chat not found")


def _message_not_found() -> HTTPException:
    return _error(status.HTTP_404_NOT_FOUND, ChatErrorCode.MESSAGE_NOT_FOUND, "Message not found")


# ----- Request and response bodies -----


def _check_no_nul(value: str) -> str:
    # PostgreSQL text can't hold NUL characters.
    if "\x00" in value:
        raise ValueError("Text contains a NUL character")
    return value


def _check_model(value: str) -> str:
    # The same rule the provider adapters apply, so a bad name fails here, not mid-chat.
    if not 0 < len(value) <= 200 or not all(c.isalnum() or c in "-._" for c in value):
        raise ValueError("Model name is not valid")
    return value


def _check_title(value: str) -> str:
    title = " ".join(_check_no_nul(value).split())
    if not 1 <= len(title) <= MAX_TITLE_CHARACTERS:
        raise ValueError(f"Title must be 1 to {MAX_TITLE_CHARACTERS} characters")
    return title


class CreateChatRequest(BaseModel):
    provider: Provider
    model: str
    title: str | None = None

    _model = field_validator("model")(_check_model)

    @field_validator("title")
    @classmethod
    def _title(cls, value: str | None) -> str | None:
        return None if value is None else _check_title(value)


class UpdateChatRequest(BaseModel):
    title: str | None = None
    provider: Provider | None = None
    model: str | None = None

    @field_validator("title")
    @classmethod
    def _title(cls, value: str | None) -> str | None:
        return None if value is None else _check_title(value)

    @field_validator("model")
    @classmethod
    def _model(cls, value: str | None) -> str | None:
        return None if value is None else _check_model(value)

    @model_validator(mode="after")
    def _something_to_change(self) -> "UpdateChatRequest":
        if self.title is None and self.provider is None and self.model is None:
            raise ValueError("Nothing to change")
        # A model name only means something together with its provider.
        if self.provider is not None and self.model is None:
            raise ValueError("Changing the provider needs a model too")
        return self


class SendMessageRequest(BaseModel):
    text: str = Field(max_length=MAX_MESSAGE_CHARACTERS)
    # Made by the app, so sending again after a dropped connection doesn't add a second copy.
    message_id: uuid.UUID | None = None

    @field_validator("text")
    @classmethod
    def _text(cls, value: str) -> str:
        if not _check_no_nul(value).strip():
            raise ValueError("Message is empty")
        return value


class ChatResponse(BaseModel):
    id: uuid.UUID
    title: str
    provider: Provider
    model: str
    created_at: datetime
    updated_at: datetime
    # The app an imported chat came from, such as "chatgpt". None for chats started here.
    imported_from: str | None = None


class ChatPage(BaseModel):
    chats: list[ChatResponse]
    # Pass as ``before`` to get the next, older page. None on the last page.
    next_cursor: str | None


class MessageResponse(BaseModel):
    id: uuid.UUID
    parent_id: uuid.UUID | None
    role: MessageRole
    content: str
    provider: Provider | None
    model: str | None
    status: MessageStatus
    error_code: str | None
    input_tokens: int | None
    output_tokens: int | None
    created_at: datetime
    # This message's position among the versions at its place in the chat, counting from 1.
    version: int
    version_count: int
    # Every version at this place, oldest first, so the app can switch to the one before or after.
    sibling_ids: list[uuid.UUID]


def _chat_response(chat: Chat) -> ChatResponse:
    return ChatResponse(
        id=chat.id,
        title=chat.title,
        provider=chat.provider,
        model=chat.model,
        created_at=chat.created_at,
        updated_at=chat.updated_at,
        imported_from=chat.imported_from,
    )


def _message_response(message: Message, siblings: Sequence[Message]) -> MessageResponse:
    return MessageResponse(
        id=message.id,
        parent_id=message.parent_id,
        role=message.role,
        content=message.content,
        provider=message.provider,
        model=message.model,
        status=message.status,
        error_code=message.error_code,
        input_tokens=message.input_tokens,
        output_tokens=message.output_tokens,
        created_at=message.created_at,
        version=siblings.index(message) + 1,
        version_count=len(siblings),
        sibling_ids=[sibling.id for sibling in siblings],
    )


# ----- The message tree -----


class _Tree:
    """All of one chat's messages, for walking paths and counting versions."""

    def __init__(self, messages: Sequence[Message]) -> None:
        ordered = sorted(messages, key=lambda message: (message.created_at, message.id))
        self.by_id = {message.id: message for message in ordered}
        self.children: dict[uuid.UUID | None, list[Message]] = {}
        for message in ordered:
            self.children.setdefault(message.parent_id, []).append(message)

    def path_to(self, message_id: uuid.UUID | None) -> list[Message]:
        path: list[Message] = []
        while message_id is not None:
            message = self.by_id[message_id]
            path.append(message)
            message_id = message.parent_id
        return path[::-1]

    def newest_leaf_under(self, message: Message) -> Message:
        while children := self.children.get(message.id):
            message = children[-1]
        return message

    def response(self, message: Message) -> MessageResponse:
        siblings = self.children[message.parent_id]
        return _message_response(message, siblings)


async def _load_tree(db: AsyncSession, chat_id: uuid.UUID) -> _Tree:
    return _Tree((await db.scalars(select(Message).where(Message.chat_id == chat_id))).all())


def _turns(path: Sequence[Message]) -> tuple[ChatTurn, ...]:
    """The conversation as the provider sees it."""
    turns: list[ChatTurn] = []
    for message in path:
        # Replies that failed before any text are left out. Providers refuse empty turns.
        if not message.content.strip():
            continue
        role = Role(message.role)
        if turns and turns[-1].role is role:
            # Not every provider accepts two turns in a row from the same side, which happens
            # after a reply that failed.
            turns[-1] = ChatTurn(role, f"{turns[-1].text}\n\n{message.content}")
        else:
            turns.append(ChatTurn(role, message.content))
    return tuple(turns)


def _title_from(text: str) -> str:
    first_line = next((line for line in text.splitlines() if line.strip()), text)
    title = " ".join(first_line.split())
    if len(title) <= _TITLE_FROM_MESSAGE_CHARACTERS:
        return title
    cut = title[: _TITLE_FROM_MESSAGE_CHARACTERS - 1]
    # End at a word boundary unless that throws away most of it.
    if " " in cut[_TITLE_FROM_MESSAGE_CHARACTERS // 2 :]:
        cut = cut.rsplit(" ", 1)[0]
    return cut.rstrip() + "…"


# ----- Shared lookups -----


async def _owned_chat(db: AsyncSession, user_id: uuid.UUID, chat_id: uuid.UUID) -> Chat:
    chat = await db.scalar(select(Chat).where(Chat.id == chat_id, Chat.user_id == user_id))
    if chat is None:
        raise _chat_not_found()
    return chat


def _fresh_streaming(now: datetime):
    return and_(
        Message.status == MessageStatus.STREAMING.value,
        Message.created_at > now - _STALE_AFTER,
    )


async def _replying_in_chat(db: AsyncSession, chat_id: uuid.UUID) -> bool:
    found = await db.scalar(
        select(Message.id)
        .where(Message.chat_id == chat_id, _fresh_streaming(datetime.now(UTC)))
        .limit(1)
    )
    return found is not None


async def _active_replies(db: AsyncSession, user_id: uuid.UUID) -> int:
    return await db.scalar(
        select(func.count())
        .select_from(Message)
        .join(Chat, Chat.id == Message.chat_id)
        .where(Chat.user_id == user_id, _fresh_streaming(datetime.now(UTC)))
    )


async def _mark_interrupted(db: AsyncSession, chat_id: uuid.UUID) -> None:
    await db.execute(
        update(Message)
        .where(
            Message.chat_id == chat_id,
            Message.status == MessageStatus.STREAMING.value,
            Message.created_at <= datetime.now(UTC) - _STALE_AFTER,
        )
        .values(status=MessageStatus.FAILED.value, error_code=ChatErrorCode.INTERRUPTED.value)
    )


def _reply_in_progress() -> HTTPException:
    return _error(
        status.HTTP_409_CONFLICT,
        ChatErrorCode.REPLY_IN_PROGRESS,
        "A reply is still being written in this chat",
    )


# ----- Chats -----


def _encode_cursor(chat: Chat) -> str:
    raw = f"{chat.updated_at.isoformat()}|{chat.id}".encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def _decode_cursor(cursor: str) -> tuple[datetime, uuid.UUID]:
    try:
        raw = base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4)).decode()
        when, _, chat_id = raw.partition("|")
        return datetime.fromisoformat(when), uuid.UUID(chat_id)
    except (binascii.Error, UnicodeDecodeError, ValueError):
        raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, "Invalid cursor") from None


@router.get("")
async def list_chats(
    session: CurrentSession,
    db: Database,
    limit: Annotated[int, Query(ge=1, le=_MAX_PAGE_SIZE)] = _DEFAULT_PAGE_SIZE,
    before: Annotated[str | None, Query(max_length=200)] = None,
    origin: Annotated[ChatOrigin | None, Query()] = None,
) -> ChatPage:
    query = select(Chat).where(Chat.user_id == session.user_id)
    if origin is ChatOrigin.HERE:
        query = query.where(Chat.imported_from.is_(None))
    elif origin is ChatOrigin.IMPORTED:
        query = query.where(Chat.imported_from.is_not(None))
    if before is not None:
        when, chat_id = _decode_cursor(before)
        query = query.where(
            or_(Chat.updated_at < when, and_(Chat.updated_at == when, Chat.id < chat_id))
        )
    rows = (
        await db.scalars(query.order_by(Chat.updated_at.desc(), Chat.id.desc()).limit(limit + 1))
    ).all()
    page = rows[:limit]
    next_cursor = _encode_cursor(page[-1]) if len(rows) > limit else None
    return ChatPage(chats=[_chat_response(chat) for chat in page], next_cursor=next_cursor)


@router.post("", status_code=status.HTTP_201_CREATED)
async def create_chat(
    body: CreateChatRequest, session: CurrentSession, db: Database
) -> ChatResponse:
    chat = Chat(
        user_id=session.user_id,
        title=body.title or DEFAULT_TITLE,
        provider=body.provider.value,
        model=body.model,
    )
    db.add(chat)
    await db.commit()
    return _chat_response(chat)


@router.patch("/{chat_id}")
async def update_chat(
    chat_id: uuid.UUID, body: UpdateChatRequest, session: CurrentSession, db: Database
) -> ChatResponse:
    values: dict[str, Any] = {}
    if body.title is not None:
        values["title"] = body.title
    if body.provider is not None:
        values["provider"] = body.provider.value
    if body.model is not None:
        values["model"] = body.model
    chat = await db.scalar(
        update(Chat)
        .where(Chat.id == chat_id, Chat.user_id == session.user_id)
        # The list is ordered by activity, so a rename alone doesn't move a chat to the top.
        .values(**values, updated_at=Chat.updated_at)
        .returning(Chat)
    )
    if chat is None:
        raise _chat_not_found()
    await db.commit()
    return _chat_response(chat)


@router.delete("/{chat_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_chat(chat_id: uuid.UUID, session: CurrentSession, db: Database) -> None:
    deleted = await db.scalar(
        delete(Chat).where(Chat.id == chat_id, Chat.user_id == session.user_id).returning(Chat.id)
    )
    if deleted is None:
        raise _chat_not_found()
    await db.commit()


# ----- Messages -----


@router.get("/{chat_id}/messages")
async def list_messages(
    chat_id: uuid.UUID, session: CurrentSession, db: Database
) -> list[MessageResponse]:
    """The version being shown, from the first message to the last."""
    chat = await _owned_chat(db, session.user_id, chat_id)
    await _mark_interrupted(db, chat.id)
    await db.commit()
    tree = await _load_tree(db, chat.id)
    return [tree.response(message) for message in tree.path_to(chat.active_message_id)]


@router.put("/{chat_id}/active/{message_id}")
async def show_version(
    chat_id: uuid.UUID, message_id: uuid.UUID, session: CurrentSession, db: Database
) -> list[MessageResponse]:
    """Show the version that contains this message, then returns the new path."""
    chat = await _owned_chat(db, session.user_id, chat_id)
    if await _replying_in_chat(db, chat.id):
        raise _reply_in_progress()
    tree = await _load_tree(db, chat.id)
    message = tree.by_id.get(message_id)
    if message is None:
        raise _message_not_found()
    leaf = tree.newest_leaf_under(message)
    await db.execute(
        update(Chat)
        .where(Chat.id == chat.id, Chat.user_id == session.user_id)
        .values(active_message_id=leaf.id, updated_at=Chat.updated_at)
    )
    await db.commit()
    return [tree.response(item) for item in tree.path_to(leaf.id)]


class _Kind(StrEnum):
    SEND = "send"
    REGENERATE = "regenerate"
    EDIT = "edit"


@dataclass(frozen=True)
class _Plan:
    """What to add, checked once before the reply starts and again when it's saved."""

    kind: _Kind
    user_id: uuid.UUID
    chat_id: uuid.UUID
    text: str | None = None
    # The message being regenerated or edited.
    target_id: uuid.UUID | None = None
    # The app's ID for the new message, if it gave one.
    message_id: uuid.UUID | None = None


def limit_sending(request: Request, session: CurrentSession) -> None:
    """Each send costs the person money at the provider, so slow down runaway clients."""
    enforce(request.app.state.chat_rate_limiter, str(session.user_id))


async def _check_can_reply(db: AsyncSession, plan: _Plan) -> tuple[Chat, Message | None]:
    """Raises a clear error for anything that would stop the reply. Read-only."""
    chat = await _owned_chat(db, plan.user_id, plan.chat_id)
    target = None
    if plan.target_id is not None:
        target = await db.scalar(
            select(Message).where(Message.chat_id == chat.id, Message.id == plan.target_id)
        )
        expected = MessageRole.ASSISTANT if plan.kind is _Kind.REGENERATE else MessageRole.USER
        if target is None or target.role != expected.value:
            raise _message_not_found()
    key = await db.scalar(
        select(ProviderKey.id).where(
            ProviderKey.user_id == plan.user_id, ProviderKey.provider == chat.provider
        )
    )
    if key is None:
        raise _error(
            status.HTTP_409_CONFLICT,
            ChatErrorCode.KEY_MISSING,
            "Add an API key for this provider to chat with it",
        )
    if await _replying_in_chat(db, chat.id):
        raise _reply_in_progress()
    if await _active_replies(db, plan.user_id) >= MAX_ACTIVE_REPLIES_PER_PERSON:
        raise _error(
            status.HTTP_429_TOO_MANY_REQUESTS,
            ChatErrorCode.TOO_MANY_REPLIES,
            "Too many replies are being written at once. Wait for one to finish.",
        )
    return chat, target


def _message_id_in_use() -> HTTPException:
    return _error(
        status.HTTP_409_CONFLICT,
        ChatErrorCode.MESSAGE_ID_IN_USE,
        "This message ID belongs to a different message",
    )


async def _already_sent(db: AsyncSession, plan: _Plan) -> Message | None:
    """The message this one repeats, if the app sent it before. Call after checking the chat."""
    if plan.message_id is None:
        return None
    existing = await db.scalar(select(Message).where(Message.id == plan.message_id))
    if existing is None:
        return None
    if (
        existing.chat_id != plan.chat_id
        or existing.role != MessageRole.USER.value
        or existing.content != plan.text
    ):
        raise _message_id_in_use()
    return existing


async def _reply_response(request: Request, plan: _Plan, db: AsyncSession) -> StreamingResponse:
    await _owned_chat(db, plan.user_id, plan.chat_id)
    # A repeat is answered from what was saved, so nothing that would stop a new reply applies.
    if await _already_sent(db, plan) is None:
        await _check_can_reply(db, plan)
    # The stream uses its own database sessions, so this one isn't held open while it runs.
    await db.close()
    return _EventStream(
        _reply_events(request.app.state, plan),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no"},
    )


@router.post("/{chat_id}/messages", dependencies=[Depends(limit_sending)])
async def send_message(
    chat_id: uuid.UUID,
    body: SendMessageRequest,
    request: Request,
    session: CurrentSession,
    db: Database,
) -> StreamingResponse:
    plan = _Plan(_Kind.SEND, session.user_id, chat_id, text=body.text, message_id=body.message_id)
    return await _reply_response(request, plan, db)


@router.post("/{chat_id}/messages/{message_id}/regenerate", dependencies=[Depends(limit_sending)])
async def regenerate_reply(
    chat_id: uuid.UUID,
    message_id: uuid.UUID,
    request: Request,
    session: CurrentSession,
    db: Database,
) -> StreamingResponse:
    plan = _Plan(_Kind.REGENERATE, session.user_id, chat_id, target_id=message_id)
    return await _reply_response(request, plan, db)


@router.post("/{chat_id}/messages/{message_id}/edit", dependencies=[Depends(limit_sending)])
async def edit_message(
    chat_id: uuid.UUID,
    message_id: uuid.UUID,
    body: SendMessageRequest,
    request: Request,
    session: CurrentSession,
    db: Database,
) -> StreamingResponse:
    plan = _Plan(
        _Kind.EDIT,
        session.user_id,
        chat_id,
        text=body.text,
        target_id=message_id,
        message_id=body.message_id,
    )
    return await _reply_response(request, plan, db)


# ----- Streaming a reply -----


class _EventStream(StreamingResponse):
    """Always closes the event generator, so a stopped reply is saved as stopped.

    Starlette leaves the generator suspended when the app disconnects, in which case its cleanup
    would only run whenever it happened to be garbage-collected.
    """

    async def stream_response(self, send: Send) -> None:
        async with aclosing(self.body_iterator):
            await super().stream_response(send)


def _event(name: str, data: dict[str, Any]) -> str:
    return f"event: {name}\ndata: {json.dumps(data, separators=(',', ':'), default=str)}\n\n"


@dataclass(frozen=True, repr=False)
class _Started:
    reply: Message
    user_message: Message | None
    reply_response: MessageResponse
    user_response: MessageResponse | None
    provider: Provider
    request: ChatRequest
    stored_key: EncryptedSecret

    def __repr__(self) -> str:
        return f"_Started(reply={self.reply.id})"


class _Refused(Exception):
    def __init__(self, code: ChatErrorCode) -> None:
        self.code = code


class _AlreadySent(Exception):
    def __init__(self, message_id: uuid.UUID) -> None:
        self.message_id = message_id


async def _start(db: AsyncSession, plan: _Plan) -> _Started:
    """Saves the new messages and marks the reply as streaming, in one transaction."""
    # Locking the chat first makes a second request for the same chat wait here, then see what
    # the first one added: its reply in progress, or the message it repeats.
    chat = await db.scalar(
        select(Chat).where(Chat.id == plan.chat_id, Chat.user_id == plan.user_id).with_for_update()
    )
    if chat is None:
        raise _Refused(ChatErrorCode.CHAT_NOT_FOUND)
    try:
        sent = await _already_sent(db, plan)
        if sent is not None:
            raise _AlreadySent(sent.id)
        await _check_can_reply(db, plan)
    except HTTPException as error:
        # Something changed since the request was checked, such as a reply starting elsewhere.
        raise _Refused(ChatErrorCode(error.detail["code"])) from None
    tree = await _load_tree(db, chat.id)
    is_first_message = not tree.by_id

    user_message = None
    if plan.kind is _Kind.REGENERATE:
        parent_id = tree.by_id[plan.target_id].parent_id
    else:
        user_parent = (
            chat.active_message_id
            if plan.kind is _Kind.SEND
            else tree.by_id[plan.target_id].parent_id
        )
        given_id = {} if plan.message_id is None else {"id": plan.message_id}
        user_message = Message(
            **given_id,
            chat_id=chat.id,
            parent_id=user_parent,
            role=MessageRole.USER.value,
            content=plan.text,
        )
        db.add(user_message)
        try:
            await db.flush()
        except IntegrityError:
            # The same ID was just used in another chat.
            await db.rollback()
            raise _Refused(ChatErrorCode.MESSAGE_ID_IN_USE) from None
        parent_id = user_message.id

    reply = Message(
        chat_id=chat.id,
        parent_id=parent_id,
        role=MessageRole.ASSISTANT.value,
        provider=chat.provider,
        model=chat.model,
        status=MessageStatus.STREAMING.value,
    )
    db.add(reply)
    await db.flush()

    chat.active_message_id = reply.id
    chat.updated_at = func.now()
    if is_first_message and chat.title == DEFAULT_TITLE and plan.text:
        chat.title = _title_from(plan.text)

    key_row = await db.scalar(
        select(ProviderKey).where(
            ProviderKey.user_id == plan.user_id, ProviderKey.provider == chat.provider
        )
    )
    await db.commit()

    tree = await _load_tree(db, chat.id)
    path = tree.path_to(parent_id)
    return _Started(
        reply=reply,
        user_message=user_message,
        reply_response=tree.response(tree.by_id[reply.id]),
        user_response=None if user_message is None else tree.response(tree.by_id[user_message.id]),
        provider=Provider(chat.provider),
        request=ChatRequest(model=chat.model, turns=_turns(path)),
        stored_key=EncryptedSecret(
            key_row.encrypted_key, key_row.wrapped_data_key, key_row.master_key_version
        ),
    )


@dataclass(frozen=True)
class _Outcome:
    status: MessageStatus
    error_code: str | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None


def _outcome_of(end: ReplyEnd) -> _Outcome:
    if end.reason is FinishReason.BLOCKED:
        state, code = MessageStatus.FAILED, ChatErrorCode.BLOCKED.value
    elif end.reason is FinishReason.LENGTH:
        state, code = MessageStatus.COMPLETE, ChatErrorCode.CUT_SHORT.value
    else:
        state, code = MessageStatus.COMPLETE, None
    return _Outcome(state, code, end.usage.input_tokens, end.usage.output_tokens)


async def _save(
    state: Any, plan: _Plan, started: _Started, text: str, outcome: _Outcome
) -> MessageResponse | None:
    """Saves the finished reply and its usage. None if the chat was deleted meanwhile."""
    async with state.session_factory() as db:
        saved = await db.scalar(
            update(Message)
            .where(Message.id == started.reply.id)
            .values(
                content=text,
                status=outcome.status.value,
                error_code=outcome.error_code,
                input_tokens=outcome.input_tokens,
                output_tokens=outcome.output_tokens,
            )
            .returning(Message)
        )
        await db.commit()
        if outcome.input_tokens or outcome.output_tokens:
            db.add(
                UsageEvent(
                    user_id=plan.user_id,
                    message_id=None if saved is None else saved.id,
                    provider=started.provider.value,
                    model=started.request.model,
                    input_tokens=outcome.input_tokens or 0,
                    output_tokens=outcome.output_tokens or 0,
                )
            )
            try:
                await db.commit()
            except IntegrityError:
                # The account was deleted while the reply was streaming.
                await db.rollback()
    if saved is None:
        return None
    return started.reply_response.model_copy(
        update={
            "content": saved.content,
            "status": MessageStatus(saved.status),
            "error_code": saved.error_code,
            "input_tokens": saved.input_tokens,
            "output_tokens": saved.output_tokens,
        }
    )


class _Running:
    """A reply being written. Its events are kept, numbered from 1, for anyone following it."""

    def __init__(self, user_id: uuid.UUID, chat_id: uuid.UUID, reply_id: uuid.UUID) -> None:
        self.user_id = user_id
        self.chat_id = chat_id
        self.reply_id = reply_id
        self.events: list[str] = []
        self.finished = False
        self.task: asyncio.Task[None] | None = None
        self._changed = asyncio.Event()

    def add(self, name: str, data: dict[str, Any]) -> None:
        self.events.append(_event(name, data | {"seq": len(self.events) + 1}))
        self._wake()

    def finish(self) -> None:
        self.finished = True
        self._wake()

    def _wake(self) -> None:
        self._changed.set()
        self._changed = asyncio.Event()

    async def follow(self, after: int = 0) -> AsyncIterator[str]:
        """The events after number ``after``, then each new one until the reply ends."""
        sent = max(after, 0)
        while True:
            while sent < len(self.events):
                yield self.events[sent]
                sent += 1
            if self.finished:
                return
            # Nothing can be added between the check above and here, since nothing awaits.
            await self._changed.wait()


class ReplyRunner:
    """Replies being written on this server.

    A reply runs in its own task, so it keeps going when the app disconnects, such as when the
    person switches apps. The app stops it with a request instead, and can follow it again from
    the last event it received. Entries are removed as soon as the reply is saved; after that the
    saved message is the record.

    This lives in memory, so it assumes one server process, like the rate limits.
    """

    def __init__(self) -> None:
        self._running: dict[uuid.UUID, _Running] = {}

    def get(self, user_id: uuid.UUID, reply_id: uuid.UUID) -> _Running | None:
        running = self._running.get(reply_id)
        return running if running is not None and running.user_id == user_id else None

    def start(self, running: _Running, work: Any) -> None:
        self._running[running.reply_id] = running

        async def run() -> None:
            try:
                await work
            finally:
                running.finish()
                self._running.pop(running.reply_id, None)

        running.task = asyncio.create_task(run())

    async def stop(self, running: _Running, timeout: float = 10) -> None:
        """Stops a reply and waits until it's saved."""
        if running.task is not None:
            running.task.cancel()
            await asyncio.wait({running.task}, timeout=timeout)

    async def stop_all(self) -> None:
        """For shutting down: every reply is saved as stopped."""
        for running in list(self._running.values()):
            await self.stop(running)


async def _replay(state: Any, plan: _Plan, message_id: uuid.UUID) -> AsyncIterator[str]:
    """The events for a message sent before. Nothing more reaches the provider."""
    async with state.session_factory() as db:
        await _mark_interrupted(db, plan.chat_id)
        await db.commit()
        tree = await _load_tree(db, plan.chat_id)
    user_message = tree.by_id.get(message_id)
    replies = tree.children.get(message_id, [])
    if user_message is None or not replies:
        # Deleted meanwhile, along with its chat.
        yield _event("error", {"reply_id": None, "code": ChatErrorCode.CHAT_NOT_FOUND.value})
        return
    # The reply made with the message, not a later regenerated one.
    first = replies[0]
    running = state.reply_runner.get(plan.user_id, first.id)
    if running is not None:
        # Still being written: follow it from the start, as if this were the first request.
        async for event in running.follow():
            yield event
        return
    reply = tree.response(first)
    reply_id = str(reply.id)
    yield _event(
        "start",
        {
            "reply_id": reply_id,
            "reply": reply.model_dump(mode="json"),
            "user_message": tree.response(user_message).model_dump(mode="json"),
        },
    )
    async for event in _saved_ending(reply):
        yield event


async def _saved_ending(reply: MessageResponse) -> AsyncIterator[str]:
    """The last event for a reply that isn't running here."""
    reply_id = str(reply.id)
    if reply.status == MessageStatus.STREAMING:
        # Written by a server process that has since stopped, or by another one.
        yield _event("error", {"reply_id": reply_id, "code": ChatErrorCode.REPLY_IN_PROGRESS.value})
        return
    name = "error" if reply.status == MessageStatus.FAILED else "done"
    yield _event(name, {"reply_id": reply_id, "reply": reply.model_dump(mode="json")})


async def _reply_events(state: Any, plan: _Plan) -> AsyncIterator[str]:
    try:
        async with state.session_factory() as db:
            started = await _start(db, plan)
    except _Refused as refused:
        yield _event("error", {"reply_id": None, "code": refused.code.value})
        return
    except _AlreadySent as sent:
        async for event in _replay(state, plan, sent.message_id):
            yield event
        return

    running = _Running(plan.user_id, plan.chat_id, started.reply.id)
    running.add(
        "start",
        {
            "reply_id": str(started.reply.id),
            "reply": started.reply_response.model_dump(mode="json"),
            "user_message": None
            if started.user_response is None
            else started.user_response.model_dump(mode="json"),
        },
    )
    state.reply_runner.start(running, _write_reply(state, plan, started, running))
    # Closing this connection only stops following. The reply goes on and is saved.
    async for event in running.follow():
        yield event


async def _write_reply(state: Any, plan: _Plan, started: _Started, running: _Running) -> None:
    """Streams the reply from the provider into ``running``, then saves it. Runs in its own task."""
    reply_id = str(started.reply.id)
    pieces: list[str] = []
    stream = None
    outcome = _Outcome(MessageStatus.FAILED, ChatErrorCode.SERVER_ERROR.value)
    try:
        api_key = state.vault.decrypt(
            started.stored_key, SecretContext(str(plan.user_id), started.provider.value)
        )
        stream = state.chat_streamer(started.provider, api_key, started.request)
        del api_key
        deadline = time.monotonic() + MAX_REPLY_SECONDS
        async for event in stream:
            if isinstance(event, TextPiece):
                pieces.append(event.text)
                running.add("text", {"reply_id": reply_id, "text": event.text})
                if time.monotonic() > deadline:
                    outcome = _Outcome(MessageStatus.STOPPED, ChatErrorCode.TIME_LIMIT.value)
                    break
            elif isinstance(event, ReplyEnd):
                outcome = _outcome_of(event)
                break
    except asyncio.CancelledError:
        # Stopped by the person, or the server is shutting down.
        outcome = _Outcome(MessageStatus.STOPPED)
    except ProviderError as error:
        outcome = _Outcome(MessageStatus.FAILED, error.code.value)
    except Exception as error:
        # The type only: the message could contain request details.
        logger.error("Reply failed: %s", type(error).__name__)
        outcome = _Outcome(MessageStatus.FAILED, ChatErrorCode.SERVER_ERROR.value)

    # Always saved, so nothing is left "in progress", even if cancelled again meanwhile.
    with anyio.CancelScope(shield=True):
        if stream is not None:
            with contextlib.suppress(Exception):
                await stream.aclose()
        result = await _save(state, plan, started, "".join(pieces), outcome)
    if result is None:
        running.add("error", {"reply_id": reply_id, "code": ChatErrorCode.CHAT_NOT_FOUND.value})
        return
    name = "error" if result.status == MessageStatus.FAILED else "done"
    running.add(name, {"reply_id": reply_id, "reply": result.model_dump(mode="json")})


# ----- Following and stopping a reply -----


async def _owned_reply(db: AsyncSession, chat_id: uuid.UUID, reply_id: uuid.UUID) -> Message:
    reply = await db.scalar(
        select(Message).where(
            Message.id == reply_id,
            Message.chat_id == chat_id,
            Message.role == MessageRole.ASSISTANT.value,
        )
    )
    if reply is None:
        raise _message_not_found()
    return reply


@router.get("/{chat_id}/replies/{reply_id}/events")
async def follow_reply(
    request: Request,
    chat_id: uuid.UUID,
    reply_id: uuid.UUID,
    session: CurrentSession,
    db: Database,
    after: Annotated[int, Query(ge=0)] = 0,
) -> StreamingResponse:
    """Picks up a reply's events after number ``after``, such as after a dropped connection.

    A reply that has already been saved gets just its last event, with the saved message.
    """
    chat = await _owned_chat(db, session.user_id, chat_id)
    running = request.app.state.reply_runner.get(session.user_id, reply_id)
    if running is not None and running.chat_id == chat.id:
        await db.close()
        return _EventStream(running.follow(after), media_type="text/event-stream")
    await _mark_interrupted(db, chat.id)
    await db.commit()
    await _owned_reply(db, chat.id, reply_id)
    tree = await _load_tree(db, chat.id)
    reply = tree.response(tree.by_id[reply_id])
    await db.close()
    return _EventStream(_saved_ending(reply), media_type="text/event-stream")


@router.post("/{chat_id}/replies/{reply_id}/stop")
async def stop_reply(
    request: Request,
    chat_id: uuid.UUID,
    reply_id: uuid.UUID,
    session: CurrentSession,
    db: Database,
) -> MessageResponse:
    """Stops a reply, keeping the text so far, and returns it as saved. Stopping twice is fine."""
    chat = await _owned_chat(db, session.user_id, chat_id)
    await _owned_reply(db, chat.id, reply_id)
    runner: ReplyRunner = request.app.state.reply_runner
    running = runner.get(session.user_id, reply_id)
    if running is not None and running.chat_id == chat.id:
        await runner.stop(running)
    # Read afresh: the reply was saved by another database session.
    db.expire_all()
    tree = await _load_tree(db, chat_id)
    return tree.response(tree.by_id[reply_id])
