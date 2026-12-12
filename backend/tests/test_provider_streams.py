"""The chat adapters, fed recorded-style event streams instead of real provider calls."""

import json
import logging
from collections.abc import AsyncIterator

import httpx
import pytest

from orchestrator_api.compatible_providers import COMPATIBLE_APIS
from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import (
    ChatRequest,
    ChatTurn,
    FinishReason,
    ProviderError,
    ProviderErrorCode,
    ReplyEnd,
    Role,
    StreamEvent,
    TextPiece,
    Usage,
    create_chat_streamer,
)

pytestmark = pytest.mark.anyio

KEY = "MARKER-provider-key-1234"
SECRET_TEXT = "MARKER-message-text"
REQUEST = ChatRequest(
    model="test-model-1",
    turns=(
        ChatTurn(Role.USER, "Hello"),
        ChatTurn(Role.ASSISTANT, "Hi there"),
        ChatTurn(Role.USER, SECRET_TEXT),
    ),
    system="Be brief.",
    max_output_tokens=500,
)


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def sse(*events: tuple[str | None, object]) -> bytes:
    lines = []
    for name, data in events:
        if name:
            lines.append(f"event: {name}")
        lines.append(f"data: {data if isinstance(data, str) else json.dumps(data)}")
        lines.append("")
    return ("\n".join(lines) + "\n").encode()


def streaming(body: bytes, status: int = 200) -> httpx.MockTransport:
    return httpx.MockTransport(lambda request: httpx.Response(status, content=body))


async def collect(
    provider: Provider, transport: httpx.AsyncBaseTransport, request: ChatRequest = REQUEST
) -> list[StreamEvent]:
    return [event async for event in create_chat_streamer(transport)(provider, KEY, request)]


async def error_code(
    provider: Provider, transport: httpx.AsyncBaseTransport
) -> tuple[ProviderErrorCode, list[StreamEvent]]:
    received: list[StreamEvent] = []
    with pytest.raises(ProviderError) as caught:
        async for event in create_chat_streamer(transport)(provider, KEY, REQUEST):
            received.append(event)
    return caught.value.code, received


def text(events: list[StreamEvent]) -> str:
    return "".join(event.text for event in events if isinstance(event, TextPiece))


# ----- Recorded-style streams -----

ANTHROPIC_REPLY = sse(
    (
        "message_start",
        {
            "type": "message_start",
            "message": {"usage": {"input_tokens": 25, "output_tokens": 1}, "content": []},
        },
    ),
    ("content_block_start", {"type": "content_block_start", "index": 0}),
    ("ping", {"type": "ping"}),
    (
        "content_block_delta",
        {"type": "content_block_delta", "delta": {"type": "thinking_delta", "thinking": "hmm"}},
    ),
    (
        "content_block_delta",
        {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "Hello"}},
    ),
    (
        "content_block_delta",
        {"type": "content_block_delta", "delta": {"type": "text_delta", "text": " world"}},
    ),
    ("content_block_stop", {"type": "content_block_stop", "index": 0}),
    (
        "message_delta",
        {
            "type": "message_delta",
            "delta": {"stop_reason": "end_turn"},
            "usage": {"output_tokens": 15},
        },
    ),
    ("message_stop", {"type": "message_stop"}),
)

OPENAI_REPLY = sse(
    (None, {"type": "response.created", "response": {"status": "in_progress"}}),
    (None, {"type": "response.output_text.delta", "delta": "Hello"}),
    (None, {"type": "response.output_text.delta", "delta": " world"}),
    (None, {"type": "response.output_text.done", "text": "Hello world"}),
    (
        None,
        {
            "type": "response.completed",
            "response": {"usage": {"input_tokens": 25, "output_tokens": 15}},
        },
    ),
)

GOOGLE_REPLY = sse(
    (None, {"candidates": [{"content": {"role": "model", "parts": [{"text": "Hello"}]}}]}),
    (
        None,
        {"candidates": [{"content": {"parts": [{"text": "planning", "thought": True}]}}]},
    ),
    (
        None,
        {
            "candidates": [
                {
                    "content": {"role": "model", "parts": [{"text": " world"}]},
                    "finishReason": "STOP",
                }
            ],
            "usageMetadata": {
                "promptTokenCount": 25,
                "candidatesTokenCount": 10,
                "thoughtsTokenCount": 5,
                "totalTokenCount": 40,
            },
        },
    ),
)

COMPATIBLE_REPLY = sse(
    (None, {"choices": [{"delta": {"content": "Hello"}, "finish_reason": None}]}),
    (None, {"choices": [{"delta": {"content": " world"}, "finish_reason": None}]}),
    (None, {"choices": [{"delta": {}, "finish_reason": "stop"}]}),
    (None, {"choices": [], "usage": {"prompt_tokens": 25, "completion_tokens": 15}}),
    (None, "[DONE]"),
)

REPLIES = {
    Provider.ANTHROPIC: ANTHROPIC_REPLY,
    Provider.OPENAI: OPENAI_REPLY,
    Provider.GOOGLE: GOOGLE_REPLY,
    **{provider: COMPATIBLE_REPLY for provider in COMPATIBLE_APIS},
}


# ----- Requests -----


async def test_anthropic_request() -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, content=ANTHROPIC_REPLY)

    await collect(Provider.ANTHROPIC, httpx.MockTransport(respond))
    request = seen[0]
    assert request.method == "POST"
    assert str(request.url) == "https://api.anthropic.com/v1/messages"
    assert request.headers["x-api-key"] == KEY
    assert request.headers["anthropic-version"] == "2026-10-21"
    assert json.loads(request.content) == {
        "model": "test-model-1",
        "max_tokens": 500,
        "messages": [
            {"role": "user", "content": "Hello"},
            {"role": "assistant", "content": "Hi there"},
            {"role": "user", "content": SECRET_TEXT},
        ],
        "system": "Be brief.",
        "stream": True,
    }


async def test_openai_request_is_not_stored_by_the_provider() -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, content=OPENAI_REPLY)

    await collect(Provider.OPENAI, httpx.MockTransport(respond))
    request = seen[0]
    assert str(request.url) == "https://api.openai.com/v1/responses"
    assert request.headers["authorization"] == f"Bearer {KEY}"
    assert json.loads(request.content) == {
        "model": "test-model-1",
        "input": [
            {"role": "user", "content": "Hello"},
            {"role": "assistant", "content": "Hi there"},
            {"role": "user", "content": SECRET_TEXT},
        ],
        "instructions": "Be brief.",
        "max_output_tokens": 500,
        "stream": True,
        "store": False,
    }


async def test_google_request_keeps_the_key_out_of_the_url() -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, content=GOOGLE_REPLY)

    await collect(Provider.GOOGLE, httpx.MockTransport(respond))
    request = seen[0]
    assert str(request.url) == (
        "https://generativelanguage.googleapis.com/v1beta/models/"
        "test-model-1:streamGenerateContent?alt=sse"
    )
    assert KEY not in str(request.url)
    assert request.headers["x-goog-api-key"] == KEY
    assert json.loads(request.content) == {
        "contents": [
            {"role": "user", "parts": [{"text": "Hello"}]},
            {"role": "model", "parts": [{"text": "Hi there"}]},
            {"role": "user", "parts": [{"text": SECRET_TEXT}]},
        ],
        "systemInstruction": {"parts": [{"text": "Be brief."}]},
        "generationConfig": {"maxOutputTokens": 500},
    }


@pytest.mark.parametrize("provider", list(Provider))
async def test_no_system_prompt_is_sent_when_there_is_none(provider: Provider) -> None:
    seen: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, content=REPLIES[provider])

    await collect(provider, httpx.MockTransport(respond), ChatRequest("m", REQUEST.turns))
    body = json.loads(seen[0].content)
    assert not {"system", "instructions", "systemInstruction"} & body.keys()


@pytest.mark.parametrize("model", ["", "../other", "model?key=x", "a/../b", "a" * 201])
@pytest.mark.parametrize("provider", list(Provider))
async def test_odd_model_names_are_refused_before_any_call(provider: Provider, model: str) -> None:
    def respond(request: httpx.Request) -> httpx.Response:
        raise AssertionError("no call should be made")

    with pytest.raises(ProviderError) as caught:
        await collect(provider, httpx.MockTransport(respond), ChatRequest(model, REQUEST.turns))
    assert caught.value.code is ProviderErrorCode.REQUEST_REJECTED


@pytest.mark.parametrize("model", ["model:generate", "models/other"])
async def test_google_refuses_names_that_change_its_path(model: str) -> None:
    # Google puts the model into the path. Other providers send it in the body, where OpenRouter
    # names like "meta-llama/llama-3.3-70b-instruct:free" are normal.
    def respond(request: httpx.Request) -> httpx.Response:
        raise AssertionError("no call should be made")

    with pytest.raises(ProviderError) as caught:
        await collect(
            Provider.GOOGLE, httpx.MockTransport(respond), ChatRequest(model, REQUEST.turns)
        )
    assert caught.value.code is ProviderErrorCode.REQUEST_REJECTED


async def test_an_empty_conversation_is_refused() -> None:
    with pytest.raises(ProviderError):
        await collect(Provider.OPENAI, streaming(OPENAI_REPLY), ChatRequest("m", ()))


@pytest.mark.parametrize("provider", list(Provider))
async def test_never_follows_a_redirect(provider: Provider) -> None:
    requests: list[httpx.Request] = []

    def respond(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(307, headers={"Location": "https://evil.example.com/"})

    code, _ = await error_code(provider, httpx.MockTransport(respond))
    assert code is ProviderErrorCode.PROVIDER_ERROR
    assert len(requests) == 1


# ----- Replies -----


@pytest.mark.parametrize(
    ("provider", "usage"),
    [
        (Provider.ANTHROPIC, Usage(25, 15)),
        (Provider.OPENAI, Usage(25, 15)),
        # Thinking tokens are billed as output.
        (Provider.GOOGLE, Usage(25, 15)),
    ],
)
async def test_streams_text_then_one_end_with_token_counts(
    provider: Provider, usage: Usage
) -> None:
    events = await collect(provider, streaming(REPLIES[provider]))
    assert events == [
        TextPiece("Hello"),
        TextPiece(" world"),
        ReplyEnd(FinishReason.COMPLETE, usage),
    ]


async def test_reads_events_split_across_network_chunks() -> None:
    body = ANTHROPIC_REPLY

    async def chunks() -> AsyncIterator[bytes]:
        for start in range(0, len(body), 7):
            yield body[start : start + 7]

    transport = httpx.MockTransport(lambda request: httpx.Response(200, content=chunks()))
    events = await collect(Provider.ANTHROPIC, transport)
    assert text(events) == "Hello world"


async def test_reads_windows_line_endings() -> None:
    body = OPENAI_REPLY.replace(b"\n", b"\r\n")
    assert text(await collect(Provider.OPENAI, streaming(body))) == "Hello world"


@pytest.mark.parametrize(
    ("stop_reason", "expected"),
    [
        ("end_turn", FinishReason.COMPLETE),
        ("stop_sequence", FinishReason.COMPLETE),
        ("max_tokens", FinishReason.LENGTH),
        ("model_context_window_exceeded", FinishReason.LENGTH),
        ("refusal", FinishReason.BLOCKED),
    ],
)
async def test_anthropic_stop_reasons(stop_reason: str, expected: FinishReason) -> None:
    body = sse(
        (
            "content_block_delta",
            {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "Hi"}},
        ),
        (
            "message_delta",
            {
                "type": "message_delta",
                "delta": {"stop_reason": stop_reason},
                "usage": {"output_tokens": 3},
            },
        ),
        ("message_stop", {"type": "message_stop"}),
    )
    events = await collect(Provider.ANTHROPIC, streaming(body))
    assert events[-1] == ReplyEnd(expected, Usage(0, 3))


@pytest.mark.parametrize(
    ("reason", "expected"),
    [
        ("max_output_tokens", FinishReason.LENGTH),
        ("content_filter", FinishReason.BLOCKED),
    ],
)
async def test_openai_incomplete_replies(reason: str, expected: FinishReason) -> None:
    body = sse(
        (None, {"type": "response.output_text.delta", "delta": "Partial"}),
        (
            None,
            {
                "type": "response.incomplete",
                "response": {
                    "incomplete_details": {"reason": reason},
                    "usage": {"input_tokens": 4, "output_tokens": 9},
                },
            },
        ),
    )
    events = await collect(Provider.OPENAI, streaming(body))
    assert events == [TextPiece("Partial"), ReplyEnd(expected, Usage(4, 9))]


async def test_openai_refusal_is_shown_and_marked_blocked() -> None:
    body = sse(
        (None, {"type": "response.refusal.delta", "delta": "I can't help with that."}),
        (
            None,
            {
                "type": "response.completed",
                "response": {"usage": {"input_tokens": 4, "output_tokens": 6}},
            },
        ),
    )
    events = await collect(Provider.OPENAI, streaming(body))
    assert events == [
        TextPiece("I can't help with that."),
        ReplyEnd(FinishReason.BLOCKED, Usage(4, 6)),
    ]


@pytest.mark.parametrize(
    ("finish", "expected"),
    [
        ("MAX_TOKENS", FinishReason.LENGTH),
        ("SAFETY", FinishReason.BLOCKED),
        ("RECITATION", FinishReason.BLOCKED),
        ("PROHIBITED_CONTENT", FinishReason.BLOCKED),
        ("SPII", FinishReason.BLOCKED),
    ],
)
async def test_google_finish_reasons(finish: str, expected: FinishReason) -> None:
    body = sse(
        (None, {"candidates": [{"content": {"parts": [{"text": "Hi"}]}, "finishReason": finish}]}),
    )
    events = await collect(Provider.GOOGLE, streaming(body))
    assert events == [TextPiece("Hi"), ReplyEnd(expected, Usage())]


async def test_google_blocked_prompt() -> None:
    body = sse(
        (
            None,
            {
                "promptFeedback": {"blockReason": "SAFETY"},
                "usageMetadata": {"promptTokenCount": 8},
            },
        ),
    )
    events = await collect(Provider.GOOGLE, streaming(body))
    assert events == [ReplyEnd(FinishReason.BLOCKED, Usage(8, 0))]


async def test_google_unknown_finish_reason_is_an_error() -> None:
    body = sse((None, {"candidates": [{"finishReason": "MALFORMED_RESPONSE"}]}))
    code, _ = await error_code(Provider.GOOGLE, streaming(body))
    assert code is ProviderErrorCode.PROVIDER_ERROR


# ----- Errors -----


@pytest.mark.parametrize(
    ("provider", "status", "body", "expected"),
    [
        (Provider.ANTHROPIC, 401, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.ANTHROPIC, 402, "", ProviderErrorCode.OUT_OF_CREDIT),
        (Provider.ANTHROPIC, 403, "", ProviderErrorCode.REQUEST_REJECTED),
        (Provider.ANTHROPIC, 404, "", ProviderErrorCode.MODEL_UNAVAILABLE),
        (Provider.ANTHROPIC, 413, "", ProviderErrorCode.CHAT_TOO_LONG),
        (
            Provider.ANTHROPIC,
            400,
            '{"type": "error", "error": {"type": "invalid_request_error",'
            ' "message": "prompt is too long: 210000 tokens > 200000 maximum"}}',
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
        (
            Provider.ANTHROPIC,
            400,
            '{"type": "error", "error": {"type": "invalid_request_error", "message": "x"}}',
            ProviderErrorCode.REQUEST_REJECTED,
        ),
        (
            Provider.OPENAI,
            400,
            '{"error": {"type": "invalid_request_error", "code": "context_length_exceeded",'
            ' "message": "Your input exceeds the context window of this model."}}',
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
        (
            Provider.GOOGLE,
            400,
            '{"error": {"code": 400, "status": "INVALID_ARGUMENT", "message": "The input token'
            ' count (1048577) exceeds the maximum number of tokens allowed (1048576)."}}',
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
        # The phrase only counts on a refused request, not on any other failure.
        (Provider.GOOGLE, 503, "input token count", ProviderErrorCode.PROVIDER_UNAVAILABLE),
        (Provider.ANTHROPIC, 429, "", ProviderErrorCode.RATE_LIMITED),
        (Provider.ANTHROPIC, 500, "", ProviderErrorCode.PROVIDER_UNAVAILABLE),
        (Provider.ANTHROPIC, 529, "", ProviderErrorCode.PROVIDER_UNAVAILABLE),
        (Provider.OPENAI, 401, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.OPENAI, 400, "", ProviderErrorCode.REQUEST_REJECTED),
        (Provider.OPENAI, 404, "", ProviderErrorCode.MODEL_UNAVAILABLE),
        (
            Provider.OPENAI,
            429,
            '{"error": {"code": "rate_limit_exceeded"}}',
            ProviderErrorCode.RATE_LIMITED,
        ),
        (
            Provider.OPENAI,
            429,
            '{"error": {"code": "insufficient_quota"}}',
            ProviderErrorCode.OUT_OF_CREDIT,
        ),
        (Provider.OPENAI, 503, "", ProviderErrorCode.PROVIDER_UNAVAILABLE),
        (Provider.GOOGLE, 400, '{"reason": "API_KEY_INVALID"}', ProviderErrorCode.KEY_REJECTED),
        (Provider.GOOGLE, 400, "bad argument", ProviderErrorCode.REQUEST_REJECTED),
        (Provider.GOOGLE, 403, "", ProviderErrorCode.KEY_REJECTED),
        (Provider.GOOGLE, 404, "", ProviderErrorCode.MODEL_UNAVAILABLE),
        (Provider.GOOGLE, 429, "", ProviderErrorCode.RATE_LIMITED),
        (Provider.GOOGLE, 503, "", ProviderErrorCode.PROVIDER_UNAVAILABLE),
    ],
)
async def test_error_statuses_become_fixed_codes(
    provider: Provider, status: int, body: str, expected: ProviderErrorCode
) -> None:
    code, events = await error_code(provider, streaming(body.encode(), status))
    assert code is expected
    assert events == []


@pytest.mark.parametrize(
    ("provider", "body", "expected"),
    [
        (
            Provider.ANTHROPIC,
            sse(
                ("error", {"type": "error", "error": {"type": "overloaded_error", "message": "x"}})
            ),
            ProviderErrorCode.PROVIDER_UNAVAILABLE,
        ),
        (
            Provider.ANTHROPIC,
            sse(("error", {"type": "error", "error": {"type": "rate_limit_error"}})),
            ProviderErrorCode.RATE_LIMITED,
        ),
        (
            Provider.OPENAI,
            sse(
                (None, {"type": "response.failed", "response": {"error": {"code": "server_error"}}})
            ),
            ProviderErrorCode.PROVIDER_UNAVAILABLE,
        ),
        (
            Provider.OPENAI,
            sse((None, {"type": "error", "code": "rate_limit_exceeded", "message": "x"})),
            ProviderErrorCode.RATE_LIMITED,
        ),
        (
            Provider.OPENAI,
            sse((None, {"type": "error", "code": "something_new"})),
            ProviderErrorCode.PROVIDER_ERROR,
        ),
        (
            Provider.GOOGLE,
            sse((None, {"error": {"code": 503, "status": "UNAVAILABLE"}})),
            ProviderErrorCode.PROVIDER_UNAVAILABLE,
        ),
        (
            Provider.ANTHROPIC,
            sse(
                (
                    "error",
                    {
                        "type": "error",
                        "error": {"type": "invalid_request_error", "message": "prompt is too long"},
                    },
                )
            ),
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
        (
            Provider.OPENAI,
            sse(
                (
                    None,
                    {
                        "type": "response.failed",
                        "response": {"error": {"code": "context_length_exceeded"}},
                    },
                )
            ),
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
        (
            Provider.GOOGLE,
            sse(
                (
                    None,
                    {
                        "error": {
                            "status": "INVALID_ARGUMENT",
                            "message": "The input token count (9) exceeds the maximum number"
                            " of tokens allowed (8).",
                        }
                    },
                )
            ),
            ProviderErrorCode.CHAT_TOO_LONG,
        ),
    ],
)
async def test_errors_in_the_middle_of_a_reply_keep_the_text_so_far(
    provider: Provider, body: bytes, expected: ProviderErrorCode
) -> None:
    start = REPLIES[provider].split(b"\n\n")
    # The first two pieces of text, then the error.
    prefix = {
        Provider.ANTHROPIC: b"\n\n".join(start[:5]),
        Provider.OPENAI: b"\n\n".join(start[:2]),
        Provider.GOOGLE: start[0],
    }[provider]
    code, events = await error_code(provider, streaming(prefix + b"\n\n" + body))
    assert code is expected
    assert text(events) == "Hello"


@pytest.mark.parametrize("provider", list(Provider))
async def test_a_reply_cut_off_without_an_end_is_a_network_error(provider: Provider) -> None:
    body = REPLIES[provider].split(b"\n\n")[0] + b"\n\n"
    code, _ = await error_code(provider, streaming(body))
    assert code is ProviderErrorCode.NETWORK_ERROR


@pytest.mark.parametrize("provider", list(Provider))
async def test_broken_json_is_a_provider_error(provider: Provider) -> None:
    code, _ = await error_code(provider, streaming(b"event: message_start\ndata: {not json\n\n"))
    assert code is ProviderErrorCode.PROVIDER_ERROR


@pytest.mark.parametrize(
    "error", [httpx.ConnectError, httpx.ReadTimeout, httpx.RemoteProtocolError]
)
async def test_network_failures(error: type[httpx.HTTPError]) -> None:
    def fail(request: httpx.Request) -> httpx.Response:
        raise error("failed")

    code, _ = await error_code(Provider.ANTHROPIC, httpx.MockTransport(fail))
    assert code is ProviderErrorCode.NETWORK_ERROR


async def test_going_offline_mid_reply_keeps_the_text_so_far() -> None:
    async def chunks() -> AsyncIterator[bytes]:
        yield OPENAI_REPLY.split(b"\n\n")[1] + b"\n\n"
        raise httpx.ReadError("connection lost")

    transport = httpx.MockTransport(lambda request: httpx.Response(200, content=chunks()))
    code, events = await error_code(Provider.OPENAI, transport)
    assert code is ProviderErrorCode.NETWORK_ERROR
    assert events == [TextPiece("Hello")]


# ----- Cancellation -----


class TrackedStream(httpx.AsyncByteStream):
    def __init__(self, body: bytes) -> None:
        self.body = body
        self.closed = False
        self.sent_everything = False

    async def __aiter__(self) -> AsyncIterator[bytes]:
        for event in self.body.split(b"\n\n"):
            yield event + b"\n\n"
        self.sent_everything = True

    async def aclose(self) -> None:
        self.closed = True


@pytest.mark.parametrize("provider", list(Provider))
async def test_stopping_early_closes_the_provider_connection(provider: Provider) -> None:
    tracked = TrackedStream(REPLIES[provider])
    transport = httpx.MockTransport(lambda request: httpx.Response(200, stream=tracked))
    stream = create_chat_streamer(transport)(provider, KEY, REQUEST)

    first = await anext(stream)
    await stream.aclose()

    assert first == TextPiece("Hello")
    assert tracked.closed
    assert not tracked.sent_everything


# ----- Privacy -----


async def test_keys_text_and_provider_messages_stay_out_of_logs(
    caplog: pytest.LogCaptureFixture,
) -> None:
    echo = f"echo {KEY} {SECRET_TEXT}".encode()
    with caplog.at_level(logging.DEBUG):
        for provider in Provider:
            await collect(provider, streaming(REPLIES[provider]))
            await error_code(provider, streaming(echo, 400))
            await error_code(
                provider,
                streaming(
                    sse(
                        (
                            "error",
                            {
                                "type": "error",
                                "error": {"type": "api_error", "message": SECRET_TEXT},
                            },
                        )
                    )
                ),
            )
    assert KEY not in caplog.text
    assert SECRET_TEXT not in caplog.text
    assert "request_rejected" in caplog.text


async def test_errors_and_events_never_carry_provider_text() -> None:
    error = ProviderError(ProviderErrorCode.KEY_REJECTED)
    assert str(error) == "key_rejected"
    assert SECRET_TEXT not in repr(TextPiece(SECRET_TEXT))
    assert SECRET_TEXT not in repr(ChatTurn(Role.USER, SECRET_TEXT))
    assert SECRET_TEXT not in repr(REQUEST)
