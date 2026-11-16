"""Chat tables against a real PostgreSQL database: the rules the database itself enforces."""

import uuid

import pytest
from sqlalchemy import func, inspect, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker

from orchestrator_api.models import (
    Chat,
    Message,
    MessageRole,
    MessageStatus,
    Provider,
    UsageEvent,
    User,
)

pytestmark = pytest.mark.anyio

MODEL = "test-model"


def make_user(subject: str = "subject-1") -> User:
    return User(id=uuid.uuid4(), google_subject=subject, email="person@example.com")


def make_chat(user: User, **overrides: object) -> Chat:
    values = {
        "id": uuid.uuid4(),
        "user_id": user.id,
        "title": "Trip ideas",
        "provider": Provider.ANTHROPIC.value,
        "model": MODEL,
    }
    return Chat(**(values | overrides))


def ask(chat: Chat, parent: Message | None = None, **overrides: object) -> Message:
    values = {
        "id": uuid.uuid4(),
        "chat_id": chat.id,
        "parent_id": parent.id if parent else None,
        "role": MessageRole.USER.value,
        "content": "Where should I go in May?",
    }
    return Message(**(values | overrides))


def reply(chat: Chat, parent: Message, **overrides: object) -> Message:
    values = {
        "id": uuid.uuid4(),
        "chat_id": chat.id,
        "parent_id": parent.id,
        "role": MessageRole.ASSISTANT.value,
        "content": "Somewhere warm.",
        "provider": Provider.ANTHROPIC.value,
        "model": MODEL,
    }
    return Message(**(values | overrides))


def usage(user: User, message: Message | None) -> UsageEvent:
    return UsageEvent(
        user_id=user.id,
        message_id=message.id if message else None,
        provider=Provider.ANTHROPIC.value,
        model=MODEL,
        input_tokens=12,
        output_tokens=34,
    )


async def save(engine: AsyncEngine, *rows: object) -> None:
    """Saves each row in order, in one transaction."""
    async with async_sessionmaker(engine, expire_on_commit=False)() as session, session.begin():
        for row in rows:
            session.add(row)
            await session.flush()


async def count(engine: AsyncEngine, model: type, *where: object) -> int:
    async with async_sessionmaker(engine)() as session:
        return await session.scalar(select(func.count()).select_from(model).where(*where))


async def show(engine: AsyncEngine, chat: Chat, message: Message) -> None:
    async with async_sessionmaker(engine)() as session, session.begin():
        await session.execute(
            update(Chat).where(Chat.id == chat.id).values(active_message_id=message.id)
        )


async def delete(engine: AsyncEngine, model: type, row_id: uuid.UUID) -> None:
    async with async_sessionmaker(engine)() as session, session.begin():
        await session.delete(await session.get(model, row_id))


@pytest.fixture
async def user(engine: AsyncEngine) -> User:
    person = make_user()
    await save(engine, person)
    return person


@pytest.fixture
async def chat(engine: AsyncEngine, user: User) -> Chat:
    conversation = make_chat(user)
    await save(engine, conversation)
    return conversation


async def test_migration_creates_the_chat_tables(engine: AsyncEngine) -> None:
    async with engine.connect() as connection:
        tables = await connection.run_sync(lambda sync: inspect(sync).get_table_names())
    assert {"chats", "messages", "usage_events"} <= set(tables)


async def test_a_conversation_is_saved_with_defaults(
    engine: AsyncEngine, user: User, chat: Chat
) -> None:
    question = ask(chat)
    answer = reply(chat, question, status=MessageStatus.STREAMING.value)
    await save(engine, question, answer, usage(user, answer))
    await show(engine, chat, answer)

    assert question.status == MessageStatus.COMPLETE
    assert question.created_at.tzinfo is not None
    assert answer.status == MessageStatus.STREAMING
    async with async_sessionmaker(engine)() as session:
        stored = await session.get(Chat, chat.id)
        assert stored.active_message_id == answer.id


async def test_regenerating_and_editing_add_siblings(engine: AsyncEngine, chat: Chat) -> None:
    question = ask(chat)
    first, regenerated = reply(chat, question), reply(chat, question, content="Somewhere cool.")
    edited = ask(chat, content="Where should I go in June?")
    await save(engine, question, first, regenerated, edited)

    assert await count(engine, Message, Message.parent_id == question.id) == 2
    assert await count(engine, Message, Message.parent_id.is_(None)) == 2


async def test_a_parent_must_be_in_the_same_chat(
    engine: AsyncEngine, user: User, chat: Chat
) -> None:
    other_chat = make_chat(user)
    question = ask(chat)
    await save(engine, other_chat, question)
    with pytest.raises(IntegrityError):
        await save(engine, reply(other_chat, question))


async def test_the_shown_message_must_be_in_the_same_chat(
    engine: AsyncEngine, user: User, chat: Chat
) -> None:
    other_chat = make_chat(user)
    elsewhere = ask(other_chat)
    await save(engine, other_chat, elsewhere)
    with pytest.raises(IntegrityError):
        await show(engine, chat, elsewhere)


async def test_the_shown_message_cant_be_deleted(engine: AsyncEngine, chat: Chat) -> None:
    question = ask(chat)
    await save(engine, question)
    await show(engine, chat, question)
    with pytest.raises(IntegrityError):
        await delete(engine, Message, question.id)


async def test_deleting_a_message_deletes_everything_after_it(
    engine: AsyncEngine, chat: Chat
) -> None:
    question = ask(chat)
    answer = reply(chat, question)
    follow_up = ask(chat, answer, content="And in June?")
    unrelated = ask(chat, content="Something else")
    await save(engine, question, answer, follow_up, unrelated)

    await delete(engine, Message, question.id)

    async with async_sessionmaker(engine)() as session:
        assert (await session.scalars(select(Message.id))).all() == [unrelated.id]


@pytest.mark.parametrize(
    "overrides",
    [
        pytest.param({"title": ""}, id="empty title"),
        pytest.param({"title": "x" * 201}, id="title too long"),
        pytest.param({"provider": "not-a-provider"}, id="unknown provider"),
    ],
)
async def test_invalid_chats_are_rejected(
    engine: AsyncEngine, user: User, overrides: dict[str, str]
) -> None:
    with pytest.raises(IntegrityError):
        await save(engine, make_chat(user, **overrides))


@pytest.mark.parametrize(
    "overrides",
    [
        pytest.param({"role": "system"}, id="unknown role"),
        pytest.param(
            {"provider": Provider.OPENAI.value, "model": MODEL}, id="question with provider"
        ),
        pytest.param({"status": MessageStatus.STREAMING.value}, id="streaming question"),
    ],
)
async def test_invalid_questions_are_rejected(
    engine: AsyncEngine, chat: Chat, overrides: dict[str, str]
) -> None:
    with pytest.raises(IntegrityError):
        await save(engine, ask(chat, **overrides))


@pytest.mark.parametrize(
    "overrides",
    [
        pytest.param({"provider": None}, id="reply without provider"),
        pytest.param({"model": None}, id="reply without model"),
        pytest.param({"provider": "not-a-provider"}, id="unknown provider"),
        pytest.param({"status": "thinking"}, id="unknown status"),
        pytest.param({"input_tokens": -1}, id="negative input tokens"),
        pytest.param({"output_tokens": -1}, id="negative output tokens"),
    ],
)
async def test_invalid_replies_are_rejected(
    engine: AsyncEngine, chat: Chat, overrides: dict[str, object]
) -> None:
    question = ask(chat)
    await save(engine, question)
    with pytest.raises(IntegrityError):
        await save(engine, reply(chat, question, **overrides))


async def test_deleting_a_chat_keeps_its_usage(engine: AsyncEngine, user: User, chat: Chat) -> None:
    question = ask(chat)
    answer = reply(chat, question)
    await save(engine, question, answer, usage(user, answer))
    await show(engine, chat, answer)

    await delete(engine, Chat, chat.id)

    assert await count(engine, Message) == 0
    async with async_sessionmaker(engine)() as session:
        kept = await session.scalar(select(UsageEvent))
    assert kept.message_id is None
    assert (kept.input_tokens, kept.output_tokens) == (12, 34)


async def test_deleting_a_user_removes_only_their_chats_and_usage(engine: AsyncEngine) -> None:
    leaving, staying = make_user("leaving"), make_user("staying")
    await save(engine, leaving, staying)
    rows = {}
    for person in (leaving, staying):
        conversation = make_chat(person)
        question = ask(conversation)
        answer = reply(conversation, question)
        await save(engine, conversation, question, answer, usage(person, answer))
        await show(engine, conversation, answer)
        rows[person.id] = conversation

    await delete(engine, User, leaving.id)

    assert await count(engine, Chat) == 1
    assert await count(engine, Chat, Chat.user_id == staying.id) == 1
    assert await count(engine, Message) == 2
    assert await count(engine, Message, Message.chat_id == rows[staying.id].id) == 2
    assert await count(engine, UsageEvent) == 1
    assert await count(engine, UsageEvent, UsageEvent.user_id == staying.id) == 1
