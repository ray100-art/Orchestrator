"""The chat endpoints, against a real database and a scripted provider."""

import asyncio
import base64
import contextlib
import json
import logging
import uuid
from collections.abc import AsyncIterator, Iterator
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select, text, update
from sqlalchemy.ext.asyncio import create_async_engine
from sqlalchemy.pool import NullPool
from starlette.requests import ClientDisconnect

from orchestrator_api.config import Settings
from orchestrator_api.google_auth import GoogleIdentity
from orchestrator_api.main import create_app
from orchestrator_api.models import Message, Provider, UsageEvent
from orchestrator_api.provider_checks import KeyCheckResult
from orchestrator_api.provider_streams import (
    ChatRequest,
    FinishReason,
    ProviderError,
    ProviderErrorCode,
    ReplyEnd,
    Role,
    StreamEvent,
    TextPiece,
    Usage,
)
from orchestrator_api.rate_limit import RateLimiter

KEY = "MARKER-chat-key-1234"
SECRET_TEXT = "MARKER-private-question"


async def fake_google(token: str) -> GoogleIdentity:
    return GoogleIdentity(subject=token, email=f"{token}@example.com", name=None)


async def accept_any_key(provider: Provider, api_key: str) -> KeyCheckResult:
    return KeyCheckResult.VALID


class ScriptedProvider:
    """Plays back one script per call and records what it was asked."""

    def __init__(self) -> None:
        self.calls: list[tuple[Provider, str, ChatRequest]] = []
        self.scripts: list[list[StreamEvent | Exception]] = []
        self.closed = 0
        self.hang_after_script = False

    def next_reply(self, *events: StreamEvent | Exception) -> None:
        self.scripts.append(list(events))

    async def __call__(
        self, provider: Provider, api_key: str, request: ChatRequest
    ) -> AsyncIterator[StreamEvent]:
        self.calls.append((provider, api_key, request))
        script = (
            self.scripts.pop(0)
            if self.scripts
            else [TextPiece("Sure."), ReplyEnd(FinishReason.COMPLETE, Usage(10, 2))]
        )
        try:
            for item in script:
                if isinstance(item, Exception):
                    raise item
                yield item
            if self.hang_after_script:
                await asyncio.sleep(3600)
        finally:
            self.closed += 1


def run_sql(url: str, statement, *, read: bool = False):
    async def go():
        engine = create_async_engine(url, poolclass=NullPool)
        try:
            async with engine.begin() as connection:
                result = await connection.execute(statement)
                return result.all() if read else None
        finally:
            await engine.dispose()

    return asyncio.run(go())


def make_settings(url: str) -> Settings:
    return Settings(
        _env_file=None,
        environment="test",
        database_url=url,
        master_keys=f"1:{base64.b64encode(bytes(32)).decode()}",
        active_master_key_version=1,
        access_token_secret="test-access-token-secret-at-least-32-bytes",
    )


@pytest.fixture
def provider() -> ScriptedProvider:
    return ScriptedProvider()


@pytest.fixture
def client(test_database_url: str, provider: ScriptedProvider) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    app = create_app(
        make_settings(test_database_url),
        google_verifier=fake_google,
        key_checker=accept_any_key,
        chat_streamer=provider,
    )
    with TestClient(app) as test_client:
        yield test_client


def sign_in(client: TestClient, person: str = "person", key: bool = True) -> dict[str, str]:
    response = client.post("/v1/auth/google", json={"id_token": person})
    headers = {"Authorization": f"Bearer {response.json()['access_token']}"}
    if key:
        saved = client.put("/v1/provider-keys/anthropic", headers=headers, json={"api_key": KEY})
        assert saved.status_code == 200
    return headers


def new_chat(client: TestClient, headers: dict[str, str], **body: object) -> dict:
    response = client.post(
        "/v1/chats", headers=headers, json={"provider": "anthropic", "model": "model-a"} | body
    )
    assert response.status_code == 201, response.text
    return response.json()


def events(response) -> list[tuple[str, dict]]:
    assert response.status_code == 200, response.text
    assert response.headers["content-type"].startswith("text/event-stream")
    parsed = []
    for block in response.text.strip().split("\n\n"):
        lines = dict(line.split(": ", 1) for line in block.splitlines())
        parsed.append((lines["event"], json.loads(lines["data"])))
    return parsed


def send(client: TestClient, headers: dict[str, str], chat_id: str, message: str = "Hello"):
    return client.post(f"/v1/chats/{chat_id}/messages", headers=headers, json={"text": message})


def path(client: TestClient, headers: dict[str, str], chat_id: str) -> list[dict]:
    response = client.get(f"/v1/chats/{chat_id}/messages", headers=headers)
    assert response.status_code == 200, response.text
    return response.json()


def has(actual: dict, expected: dict) -> bool:
    return {key: actual.get(key) for key in expected} == expected


def code_of(response) -> str:
    return response.json()["detail"]["code"]


# ----- Chats -----


def test_creates_lists_renames_and_deletes_chats(client: TestClient) -> None:
    headers = sign_in(client)
    first = new_chat(client, headers)
    second = new_chat(client, headers, title="  Trip   plans ")
    assert first["title"] == "New chat"
    assert second["title"] == "Trip plans"

    listed = client.get("/v1/chats", headers=headers).json()
    assert [chat["id"] for chat in listed["chats"]] == [second["id"], first["id"]]
    assert listed["next_cursor"] is None

    renamed = client.patch(f"/v1/chats/{first['id']}", headers=headers, json={"title": "Recipes"})
    assert renamed.json()["title"] == "Recipes"
    # Renaming isn't activity, so the order stays the same.
    listed = client.get("/v1/chats", headers=headers).json()
    assert [chat["id"] for chat in listed["chats"]] == [second["id"], first["id"]]

    assert client.delete(f"/v1/chats/{first['id']}", headers=headers).status_code == 204
    listed = client.get("/v1/chats", headers=headers).json()
    assert [chat["id"] for chat in listed["chats"]] == [second["id"]]
    assert client.delete(f"/v1/chats/{first['id']}", headers=headers).status_code == 404


def test_lists_chats_in_pages(client: TestClient) -> None:
    headers = sign_in(client)
    created = [new_chat(client, headers)["id"] for _ in range(5)]
    seen: list[str] = []
    cursor = None
    while True:
        params = {"limit": 2} | ({"before": cursor} if cursor else {})
        page = client.get("/v1/chats", headers=headers, params=params).json()
        seen += [chat["id"] for chat in page["chats"]]
        cursor = page["next_cursor"]
        if cursor is None:
            break
    assert seen == created[::-1]


def test_a_bad_cursor_is_refused(client: TestClient) -> None:
    headers = sign_in(client)
    response = client.get("/v1/chats", headers=headers, params={"before": "not-a-cursor"})
    assert response.status_code == 422


def test_changing_the_provider_needs_a_model(client: TestClient) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    url = f"/v1/chats/{chat['id']}"
    assert client.patch(url, headers=headers, json={"provider": "openai"}).status_code == 422
    assert client.patch(url, headers=headers, json={}).status_code == 422
    changed = client.patch(url, headers=headers, json={"provider": "openai", "model": "gpt-x"})
    assert has(changed.json(), {"provider": "openai", "model": "gpt-x"})


@pytest.mark.parametrize(
    "body",
    [
        {"provider": "someone-else", "model": "m"},
        {"provider": "anthropic", "model": ""},
        {"provider": "anthropic", "model": "../models"},
        {"provider": "anthropic", "model": "m", "title": "   "},
        {"provider": "anthropic", "model": "m", "title": "x" * 201},
        {"provider": "anthropic", "model": "m", "title": "bad\x00title"},
    ],
)
def test_invalid_chats_are_refused(client: TestClient, body: dict) -> None:
    response = client.post("/v1/chats", headers=sign_in(client), json=body)
    assert response.status_code == 422


def test_deleting_a_chat_removes_its_messages_but_keeps_usage(
    client: TestClient, test_database_url: str
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"]))
    client.delete(f"/v1/chats/{chat['id']}", headers=headers)
    assert run_sql(test_database_url, select(func.count()).select_from(Message), read=True) == [
        (0,)
    ]
    usage = run_sql(test_database_url, select(UsageEvent.message_id), read=True)
    assert usage == [(None,)]


# ----- Sending -----


def test_streams_a_reply_and_saves_it(
    client: TestClient, provider: ScriptedProvider, test_database_url: str
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    provider.next_reply(
        TextPiece("Hi"), TextPiece(" there"), ReplyEnd(FinishReason.COMPLETE, Usage(12, 3))
    )

    received = events(send(client, headers, chat["id"], "What's up?\nMore detail here"))
    names = [name for name, _ in received]
    assert names == ["start", "text", "text", "done"]
    start = received[0][1]
    reply_id = start["reply_id"]
    assert all(data["reply_id"] == reply_id for _, data in received)
    assert start["user_message"]["content"] == "What's up?\nMore detail here"
    assert start["reply"]["status"] == "streaming"
    assert [data["text"] for name, data in received if name == "text"] == ["Hi", " there"]
    done = received[-1][1]["reply"]
    assert has(
        done,
        {
            "id": reply_id,
            "content": "Hi there",
            "status": "complete",
            "error_code": None,
            "provider": "anthropic",
            "model": "model-a",
            "input_tokens": 12,
            "output_tokens": 3,
        },
    )

    messages = path(client, headers, chat["id"])
    assert [(m["role"], m["content"]) for m in messages] == [
        ("user", "What's up?\nMore detail here"),
        ("assistant", "Hi there"),
    ]
    listed = client.get("/v1/chats", headers=headers).json()["chats"][0]
    assert listed["title"] == "What's up?"

    usage = run_sql(
        test_database_url,
        select(
            UsageEvent.provider, UsageEvent.model, UsageEvent.input_tokens, UsageEvent.output_tokens
        ),
        read=True,
    )
    assert usage == [("anthropic", "model-a", 12, 3)]
    called_provider, called_key, request = provider.calls[0]
    assert (called_provider, called_key, request.model) == (Provider.ANTHROPIC, KEY, "model-a")


def test_the_whole_conversation_is_sent_each_time(
    client: TestClient, provider: ScriptedProvider
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"], "One"))
    events(send(client, headers, chat["id"], "Two"))
    request = provider.calls[-1][2]
    assert [(turn.role, turn.text) for turn in request.turns] == [
        (Role.USER, "One"),
        (Role.ASSISTANT, "Sure."),
        (Role.USER, "Two"),
    ]
    assert len(path(client, headers, chat["id"])) == 4


def test_a_long_first_message_makes_a_short_title(client: TestClient) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"], "word " * 40))
    title = client.get("/v1/chats", headers=headers).json()["chats"][0]["title"]
    assert title.endswith("…")
    assert len(title) <= 60
    assert not title.startswith(" ")


def test_a_chosen_title_is_kept(client: TestClient) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers, title="My title")
    events(send(client, headers, chat["id"], "Something else"))
    assert client.get("/v1/chats", headers=headers).json()["chats"][0]["title"] == "My title"


def test_sending_moves_the_chat_to_the_top(client: TestClient) -> None:
    headers = sign_in(client)
    older = new_chat(client, headers)
    new_chat(client, headers)
    events(send(client, headers, older["id"]))
    assert client.get("/v1/chats", headers=headers).json()["chats"][0]["id"] == older["id"]


def test_a_missing_key_is_a_clear_error(client: TestClient, provider: ScriptedProvider) -> None:
    headers = sign_in(client, key=False)
    chat = new_chat(client, headers)
    response = send(client, headers, chat["id"])
    assert response.status_code == 409
    assert code_of(response) == "key_missing"
    assert provider.calls == []
    assert path(client, headers, chat["id"]) == []


@pytest.mark.parametrize(
    "body",
    [
        {"text": ""},
        {"text": "   \n "},
        {"text": "x" * 32_001},
        {"text": "bad\x00text"},
        {},
    ],
)
def test_invalid_messages_are_refused(client: TestClient, body: dict) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    response = client.post(f"/v1/chats/{chat['id']}/messages", headers=headers, json=body)
    assert response.status_code == 422
    assert "bad\x00text" not in response.text


# ----- How replies end -----


@pytest.mark.parametrize(
    ("end", "status", "error_code", "event"),
    [
        (ReplyEnd(FinishReason.LENGTH, Usage(5, 5)), "complete", "cut_short", "done"),
        (ReplyEnd(FinishReason.BLOCKED, Usage(5, 1)), "failed", "blocked", "error"),
        (ProviderError(ProviderErrorCode.RATE_LIMITED), "failed", "rate_limited", "error"),
        (ProviderError(ProviderErrorCode.NETWORK_ERROR), "failed", "network_error", "error"),
        (ProviderError(ProviderErrorCode.KEY_REJECTED), "failed", "key_rejected", "error"),
        (RuntimeError(f"boom {SECRET_TEXT}"), "failed", "server_error", "error"),
    ],
)
def test_replies_that_end_early_keep_their_text(
    client: TestClient,
    provider: ScriptedProvider,
    end: StreamEvent | Exception,
    status: str,
    error_code: str,
    event: str,
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    provider.next_reply(TextPiece("Partial"), end)

    received = events(send(client, headers, chat["id"]))
    name, data = received[-1]
    assert name == event
    assert has(data["reply"], {"content": "Partial", "status": status, "error_code": error_code})
    assert has(
        path(client, headers, chat["id"])[-1],
        {
            "content": "Partial",
            "status": status,
            "error_code": error_code,
        },
    )
    assert provider.closed == 1


def test_a_failed_reply_is_left_out_of_the_next_request(
    client: TestClient, provider: ScriptedProvider
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    provider.next_reply(ProviderError(ProviderErrorCode.PROVIDER_UNAVAILABLE))
    events(send(client, headers, chat["id"], "First"))
    events(send(client, headers, chat["id"], "Second"))
    request = provider.calls[-1][2]
    assert [(turn.role, turn.text) for turn in request.turns] == [
        (Role.USER, "First\n\nSecond"),
    ]


# ----- Versions -----


def test_regenerating_adds_a_version_and_switching_shows_the_other(
    client: TestClient, provider: ScriptedProvider
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    provider.next_reply(TextPiece("First answer"), ReplyEnd(FinishReason.COMPLETE, Usage(1, 1)))
    events(send(client, headers, chat["id"], "Question"))
    first_reply = path(client, headers, chat["id"])[-1]

    provider.next_reply(TextPiece("Second answer"), ReplyEnd(FinishReason.COMPLETE, Usage(1, 1)))
    received = events(
        client.post(
            f"/v1/chats/{chat['id']}/messages/{first_reply['id']}/regenerate", headers=headers
        )
    )
    assert received[0][1]["user_message"] is None
    assert has(received[0][1]["reply"], {"version": 2, "version_count": 2})
    # The old answer isn't part of what's sent.
    assert [turn.text for turn in provider.calls[-1][2].turns] == ["Question"]

    messages = path(client, headers, chat["id"])
    assert [m["content"] for m in messages] == ["Question", "Second answer"]
    assert has(messages[-1], {"version": 2, "version_count": 2})

    switched = client.put(f"/v1/chats/{chat['id']}/active/{first_reply['id']}", headers=headers)
    assert switched.status_code == 200
    assert [m["content"] for m in switched.json()] == ["Question", "First answer"]
    assert has(switched.json()[-1], {"version": 1, "version_count": 2})
    assert [m["content"] for m in path(client, headers, chat["id"])] == ["Question", "First answer"]


def test_editing_adds_a_version_of_the_question(
    client: TestClient, provider: ScriptedProvider
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"], "One"))
    events(send(client, headers, chat["id"], "Two"))
    second_question = path(client, headers, chat["id"])[2]

    received = events(
        client.post(
            f"/v1/chats/{chat['id']}/messages/{second_question['id']}/edit",
            headers=headers,
            json={"text": "Two, edited"},
        )
    )
    assert has(
        received[0][1]["user_message"],
        {
            "content": "Two, edited",
            "parent_id": second_question["parent_id"],
            "version": 2,
            "version_count": 2,
        },
    )
    assert [turn.text for turn in provider.calls[-1][2].turns] == ["One", "Sure.", "Two, edited"]
    assert [m["content"] for m in path(client, headers, chat["id"])] == [
        "One",
        "Sure.",
        "Two, edited",
        "Sure.",
    ]

    # Switching to the original question shows its own reply again.
    switched = client.put(
        f"/v1/chats/{chat['id']}/active/{second_question['id']}", headers=headers
    ).json()
    assert [m["content"] for m in switched] == ["One", "Sure.", "Two", "Sure."]


def test_the_first_message_can_be_edited(client: TestClient, provider: ScriptedProvider) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"], "Frist"))
    first = path(client, headers, chat["id"])[0]
    events(
        client.post(
            f"/v1/chats/{chat['id']}/messages/{first['id']}/edit",
            headers=headers,
            json={"text": "First"},
        )
    )
    messages = path(client, headers, chat["id"])
    assert has(messages[0], {"content": "First", "parent_id": None, "version": 2})


def test_regenerate_and_edit_need_the_right_kind_of_message(client: TestClient) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"]))
    question, answer = path(client, headers, chat["id"])
    base = f"/v1/chats/{chat['id']}/messages"
    assert client.post(f"{base}/{question['id']}/regenerate", headers=headers).status_code == 404
    edit = client.post(f"{base}/{answer['id']}/edit", headers=headers, json={"text": "x"})
    assert edit.status_code == 404
    assert code_of(edit) == "message_not_found"
    missing = client.post(f"{base}/{uuid.uuid4()}/regenerate", headers=headers)
    assert missing.status_code == 404


# ----- One reply at a time -----


def mark_streaming(url: str, message_id: str, age: timedelta = timedelta()) -> None:
    run_sql(
        url,
        update(Message)
        .where(Message.id == uuid.UUID(message_id))
        .values(status="streaming", created_at=datetime.now(UTC) - age),
    )


def test_only_one_reply_at_a_time_in_a_chat(client: TestClient, test_database_url: str) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"]))
    question, answer = path(client, headers, chat["id"])
    mark_streaming(test_database_url, answer["id"])

    for response in (
        send(client, headers, chat["id"]),
        client.post(f"/v1/chats/{chat['id']}/messages/{answer['id']}/regenerate", headers=headers),
        client.put(f"/v1/chats/{chat['id']}/active/{question['id']}", headers=headers),
    ):
        assert response.status_code == 409
        assert code_of(response) == "reply_in_progress"


def test_a_reply_cut_off_by_a_restart_is_marked_failed(
    client: TestClient, test_database_url: str
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    events(send(client, headers, chat["id"]))
    answer = path(client, headers, chat["id"])[-1]
    mark_streaming(test_database_url, answer["id"], age=timedelta(hours=1))

    assert has(
        path(client, headers, chat["id"])[-1],
        {
            "status": "failed",
            "error_code": "interrupted",
        },
    )
    assert send(client, headers, chat["id"]).status_code == 200


def test_replies_at_once_are_limited_per_person(client: TestClient, test_database_url: str) -> None:
    headers = sign_in(client)
    for _ in range(3):
        chat = new_chat(client, headers)
        events(send(client, headers, chat["id"]))
        mark_streaming(test_database_url, path(client, headers, chat["id"])[-1]["id"])
    response = send(client, headers, new_chat(client, headers)["id"])
    assert response.status_code == 429
    assert code_of(response) == "too_many_replies"


def test_sending_is_rate_limited(client: TestClient) -> None:
    # A frozen clock, so a slow machine can't let early sends drop out of the window.
    client.app.state.chat_rate_limiter = RateLimiter(limit=20, window_seconds=60, clock=lambda: 0.0)
    headers = sign_in(client)
    chat = new_chat(client, headers)
    statuses = [send(client, headers, chat["id"]).status_code for _ in range(21)]
    assert statuses[:20] == [200] * 20
    assert statuses[20] == 429


# ----- Other people's chats -----


def test_nobody_can_read_change_or_continue_another_persons_chat(
    client: TestClient, provider: ScriptedProvider
) -> None:
    owner = sign_in(client, "owner")
    chat = new_chat(client, owner, title="Private")
    events(send(client, owner, chat["id"], SECRET_TEXT))
    question, answer = path(client, owner, chat["id"])
    calls_before = len(provider.calls)

    other = sign_in(client, "other")
    base = f"/v1/chats/{chat['id']}"
    attempts = [
        client.get(f"{base}/messages", headers=other),
        client.patch(base, headers=other, json={"title": "Mine now"}),
        client.delete(base, headers=other),
        send(client, other, chat["id"]),
        client.post(f"{base}/messages/{answer['id']}/regenerate", headers=other),
        client.post(f"{base}/messages/{question['id']}/edit", headers=other, json={"text": "x"}),
        client.put(f"{base}/active/{question['id']}", headers=other),
    ]
    for response in attempts:
        assert response.status_code == 404, response.request.url
        assert code_of(response) == "chat_not_found"
        assert SECRET_TEXT not in response.text

    assert client.get("/v1/chats", headers=other).json()["chats"] == []
    assert len(provider.calls) == calls_before
    assert client.get("/v1/chats", headers=owner).json()["chats"][0]["title"] == "Private"
    assert [m["content"] for m in path(client, owner, chat["id"])] == [SECRET_TEXT, "Sure."]


def test_a_message_from_another_chat_cant_be_used(client: TestClient) -> None:
    headers = sign_in(client)
    first = new_chat(client, headers)
    second = new_chat(client, headers)
    events(send(client, headers, first["id"]))
    question, answer = path(client, headers, first["id"])
    base = f"/v1/chats/{second['id']}"
    assert client.put(f"{base}/active/{question['id']}", headers=headers).status_code == 404
    regenerate = client.post(f"{base}/messages/{answer['id']}/regenerate", headers=headers)
    assert regenerate.status_code == 404


def test_signed_out_requests_are_refused(client: TestClient) -> None:
    assert client.get("/v1/chats").status_code == 401
    assert client.post(f"/v1/chats/{uuid.uuid4()}/messages", json={"text": "x"}).status_code == 401


# ----- Stopping -----


def test_closing_the_connection_stops_the_reply_and_keeps_its_text(
    client: TestClient, provider: ScriptedProvider, test_database_url: str
) -> None:
    headers = sign_in(client)
    chat = new_chat(client, headers)
    provider.next_reply(TextPiece("Once upon"), TextPiece(" a time"))
    provider.hang_after_script = True

    async def send_then_hang_up() -> list[bytes]:
        # A separate app, so its database connections belong to this event loop.
        app = create_app(
            make_settings(test_database_url),
            google_verifier=fake_google,
            key_checker=accept_any_key,
            chat_streamer=provider,
        )
        body = json.dumps({"text": "Tell me a story"}).encode()
        received: list[bytes] = []
        requested = False

        async def receive() -> dict:
            nonlocal requested
            if not requested:
                requested = True
                return {"type": "http.request", "body": body, "more_body": False}
            await asyncio.sleep(3600)
            return {"type": "http.disconnect"}

        async def send_to_app(message: dict) -> None:
            if message["type"] == "http.response.body":
                received.append(message["body"])
                # Hang up once both pieces of text have arrived.
                if b" a time" in b"".join(received):
                    raise OSError("connection closed")

        scope = {
            "type": "http",
            "asgi": {"version": "3.0", "spec_version": "2.4"},
            "http_version": "1.1",
            "method": "POST",
            "scheme": "http",
            "path": f"/v1/chats/{chat['id']}/messages",
            "raw_path": f"/v1/chats/{chat['id']}/messages".encode(),
            "query_string": b"",
            "root_path": "",
            "headers": [
                (b"authorization", headers["Authorization"].encode()),
                (b"content-type", b"application/json"),
            ],
            "client": ("127.0.0.1", 1234),
            "server": ("testserver", 80),
        }
        try:
            # Starlette reports the hang-up as ClientDisconnect. The reply must be saved by then.
            with contextlib.suppress(ClientDisconnect):
                await asyncio.wait_for(app(scope, receive, send_to_app), timeout=120)
        finally:
            await app.state.session_factory.kw["bind"].dispose()
        return received

    received = asyncio.run(send_then_hang_up())
    assert b"Once upon" in b"".join(received)
    assert provider.closed == 1
    reply = path(client, headers, chat["id"])[-1]
    assert has(
        reply,
        {
            "content": "Once upon a time",
            "status": "stopped",
            "error_code": None,
        },
    )
    # The chat is free for the next message.
    provider.hang_after_script = False
    assert send(client, headers, chat["id"]).status_code == 200


# ----- Privacy -----


def test_message_text_and_keys_stay_out_of_logs(
    client: TestClient, provider: ScriptedProvider, caplog: pytest.LogCaptureFixture
) -> None:
    with caplog.at_level(logging.DEBUG):
        headers = sign_in(client)
        chat = new_chat(client, headers)
        provider.next_reply(TextPiece(SECRET_TEXT), RuntimeError(SECRET_TEXT))
        events(send(client, headers, chat["id"], SECRET_TEXT))
        events(send(client, headers, chat["id"], SECRET_TEXT))
        client.post(
            f"/v1/chats/{chat['id']}/messages", headers=headers, json={"text": "x" * 32_001}
        )
    assert SECRET_TEXT not in caplog.text
    assert KEY not in caplog.text
    assert "RuntimeError" in caplog.text
