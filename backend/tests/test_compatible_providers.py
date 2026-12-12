"""Groq, OpenRouter, DeepSeek, Mistral and xAI: chat streams, agent tool calls, model lists and key
checks, fed recorded-style answers instead of real provider calls."""

import json

import httpx
import pytest

from orchestrator_api.agent_models import (
    AgentMessage,
    AgentRequest,
    ToolCall,
    ToolSpec,
    create_model_caller,
)
from orchestrator_api.compatible_providers import COMPATIBLE_APIS
from orchestrator_api.models import Provider
from orchestrator_api.provider_checks import KeyCheckResult, create_key_checker
from orchestrator_api.provider_models import create_model_lister, default_model
from orchestrator_api.provider_streams import (
    ChatRequest,
    ChatTurn,
    FinishReason,
    ProviderError,
    ProviderErrorCode,
    ReplyEnd,
    Role,
    TextPiece,
    Usage,
    create_chat_streamer,
    is_model_name,
)

pytestmark = pytest.mark.anyio

KEY = "MARKER-compatible-key"
COMPATIBLE = list(COMPATIBLE_APIS)
REQUEST = ChatRequest(
    model="meta-llama/llama-3.3-70b-instruct:free",
    turns=(ChatTurn(Role.USER, "Hello"),),
    system="Be brief.",
    max_output_tokens=300,
)


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def sse(*payloads: object) -> bytes:
    lines = []
    for payload in payloads:
        data = payload if isinstance(payload, str) else json.dumps(payload)
        lines += [f"data: {data}", ""]
    return ("\n".join(lines) + "\n").encode()


class Recorder:
    def __init__(self, status: int = 200, content: bytes = b"", payload: object = None) -> None:
        self.status = status
        self.content = content
        self.payload = payload
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        if self.payload is not None:
            return httpx.Response(self.status, json=self.payload)
        return httpx.Response(self.status, content=self.content)

    @property
    def body(self) -> dict:
        return json.loads(self.requests[-1].content)


def chunk(content: str | None = None, finish: str | None = None, **extra: object) -> dict:
    delta = {} if content is None else {"content": content}
    return {"choices": [{"index": 0, "delta": delta, "finish_reason": finish}], **extra}


REPLY = sse(
    chunk("", role="assistant"),
    {"choices": [{"delta": {"reasoning": "thinking it over"}, "finish_reason": None}]},
    chunk("Hello"),
    chunk(" world"),
    chunk(None, "stop"),
    {"choices": [], "usage": {"prompt_tokens": 12, "completion_tokens": 4}},
    "[DONE]",
)


async def stream(provider: Provider, recorder: Recorder, request: ChatRequest = REQUEST) -> list:
    streamer = create_chat_streamer(httpx.MockTransport(recorder))
    return [event async for event in streamer(provider, KEY, request)]


async def stream_error(provider: Provider, recorder: Recorder) -> ProviderErrorCode:
    with pytest.raises(ProviderError) as caught:
        await stream(provider, recorder)
    return caught.value.code


# ----- Chat streams -----


@pytest.mark.parametrize("provider", COMPATIBLE)
async def test_streams_text_and_counts_tokens(provider: Provider) -> None:
    recorder = Recorder(content=REPLY)
    events = await stream(provider, recorder)

    assert "".join(e.text for e in events if isinstance(e, TextPiece)) == "Hello world"
    assert events[-1] == ReplyEnd(FinishReason.COMPLETE, Usage(12, 4))
    sent = recorder.requests[0]
    assert str(sent.url) == f"{COMPATIBLE_APIS[provider].base_url}/chat/completions"
    assert sent.headers["authorization"] == f"Bearer {KEY}"
    assert recorder.body["messages"][0] == {"role": "system", "content": "Be brief."}
    assert recorder.body["messages"][1] == {"role": "user", "content": "Hello"}
    assert recorder.body["max_tokens"] == 300
    assert recorder.body["stream"] is True


async def test_mistral_isnt_sent_fields_it_refuses() -> None:
    recorder = Recorder(content=REPLY)
    await stream(Provider.MISTRAL, recorder)
    assert "stream_options" not in recorder.body

    await stream(Provider.GROQ, recorder)
    assert recorder.body["stream_options"] == {"include_usage": True}


async def test_a_cut_off_reply_says_why() -> None:
    events = await stream(Provider.GROQ, Recorder(content=sse(chunk("Hi"), chunk(None, "length"))))
    assert events[-1].reason is FinishReason.LENGTH

    events = await stream(Provider.XAI, Recorder(content=sse(chunk(None, "content_filter"))))
    assert events[-1].reason is FinishReason.BLOCKED


async def test_a_stream_that_stops_early_is_a_network_error() -> None:
    assert await stream_error(Provider.DEEPSEEK, Recorder(content=sse(chunk("Hel")))) is (
        ProviderErrorCode.NETWORK_ERROR
    )


async def test_an_error_inside_the_stream_becomes_a_code() -> None:
    body = sse(chunk("Hi"), {"error": {"code": 429, "message": "Rate limit exceeded: free"}})
    assert await stream_error(Provider.OPENROUTER, Recorder(content=body)) is (
        ProviderErrorCode.RATE_LIMITED
    )
    body = sse({"error": {"code": "context_length_exceeded", "message": "too long"}})
    assert await stream_error(Provider.GROQ, Recorder(content=body)) is (
        ProviderErrorCode.CHAT_TOO_LONG
    )


@pytest.mark.parametrize(
    ("status", "code"),
    [
        (401, ProviderErrorCode.KEY_REJECTED),
        (402, ProviderErrorCode.OUT_OF_CREDIT),
        (404, ProviderErrorCode.MODEL_UNAVAILABLE),
        (429, ProviderErrorCode.RATE_LIMITED),
        (503, ProviderErrorCode.PROVIDER_UNAVAILABLE),
    ],
)
async def test_refused_requests_become_codes(status: int, code: ProviderErrorCode) -> None:
    recorder = Recorder(status=status, content=b'{"error": {"message": "MARKER-detail"}}')
    assert await stream_error(Provider.OPENROUTER, recorder) is code


# ----- Agent tool calls -----

ADD = ToolSpec(
    "helpers__add", "Adds.", {"type": "object", "properties": {"a": {"type": "integer"}}}
)
CONVERSATION = (
    AgentMessage("user", "Add 2 and 3"),
    AgentMessage("assistant", "Adding.", (ToolCall("c1", "helpers__add", {"a": 2}),)),
    AgentMessage("tool", "5", tool_call_id="c1", tool_name="helpers__add"),
    AgentMessage("tool", "Nope", tool_call_id="c2", tool_name="helpers__add", is_error=True),
)
TOOL_REPLY = {
    "choices": [
        {
            "message": {
                "role": "assistant",
                "content": None,
                "reasoning_content": "MARKER-reasoning",
                "tool_calls": [
                    {
                        "id": "call_9",
                        "type": "function",
                        "function": {"name": "helpers__add", "arguments": '{"a": 7}'},
                    }
                ],
            },
            "finish_reason": "tool_calls",
        }
    ],
    "usage": {"prompt_tokens": 30, "completion_tokens": 9},
}


async def call(provider: Provider, recorder: Recorder):
    caller = create_model_caller(httpx.MockTransport(recorder))
    request = AgentRequest("openai/gpt-oss-120b", "Be useful.", CONVERSATION, (ADD,))
    return await caller(provider, KEY, request)


@pytest.mark.parametrize("provider", COMPATIBLE)
async def test_agent_tool_calls(provider: Provider) -> None:
    recorder = Recorder(payload=TOOL_REPLY)
    reply = await call(provider, recorder)

    assert reply.tool_calls == (ToolCall("call_9", "helpers__add", {"a": 7}),)
    assert reply.text == ""
    assert reply.usage == Usage(30, 9)
    assert reply.reason is FinishReason.COMPLETE
    assert str(recorder.requests[0].url) == f"{COMPATIBLE_APIS[provider].base_url}/chat/completions"
    messages = recorder.body["messages"]
    assert messages[0] == {"role": "system", "content": "Be useful."}
    assert messages[2]["tool_calls"] == [
        {
            "id": "c1",
            "type": "function",
            "function": {"name": "helpers__add", "arguments": '{"a": 2}'},
        }
    ]
    assert messages[3]["role"] == "tool"
    assert messages[3]["tool_call_id"] == "c1"
    assert messages[4]["content"] == "Error: Nope"
    assert recorder.body["tools"][0]["function"]["name"] == "helpers__add"
    # Reasoning isn't kept, so it can't be sent back to a provider that refuses it.
    assert "MARKER-reasoning" not in json.dumps(reply.raw)


async def test_mistral_tool_results_carry_the_tool_name() -> None:
    recorder = Recorder(payload=TOOL_REPLY)
    await call(Provider.MISTRAL, recorder)
    assert recorder.body["messages"][3]["name"] == "helpers__add"

    await call(Provider.GROQ, recorder)
    assert "name" not in recorder.body["messages"][3]


async def test_agent_errors_become_codes() -> None:
    with pytest.raises(ProviderError) as caught:
        await call(Provider.DEEPSEEK, Recorder(status=402, payload={"error": {"message": "x"}}))
    assert caught.value.code is ProviderErrorCode.OUT_OF_CREDIT


# ----- Model lists and key checks -----


async def test_lists_chat_models_with_free_ones_first() -> None:
    recorder = Recorder(
        payload={
            "data": [
                {"id": "openai/gpt-oss-120b", "name": "gpt-oss-120b", "created": 300},
                {"id": "meta-llama/llama-3.3-70b-instruct:free", "created": 100},
                {"id": "whisper-large-v3", "created": 400},
                {"id": "mistral-embed", "created": 400},
                {
                    "id": "some/image-maker",
                    "created": 500,
                    "architecture": {"output_modalities": ["image"]},
                },
                {"id": "old-model", "active": False},
                {"id": "pixtral-ocr", "capabilities": {"completion_chat": True}},
                {"id": "codestral-2508", "capabilities": {"completion_chat": False}},
            ]
        }
    )
    models = await create_model_lister(httpx.MockTransport(recorder))(Provider.OPENROUTER, KEY)

    assert [m.id for m in models] == [
        "meta-llama/llama-3.3-70b-instruct:free",
        "openai/gpt-oss-120b",
    ]
    assert models[1].name == "gpt-oss-120b"
    assert str(recorder.requests[0].url) == "https://openrouter.ai/api/v1/models"
    assert default_model(Provider.OPENROUTER, models) == "meta-llama/llama-3.3-70b-instruct:free"


async def test_a_listed_default_is_preferred() -> None:
    recorder = Recorder(
        payload={"data": [{"id": "llama-3.1-8b-instant"}, {"id": "openai/gpt-oss-120b"}]}
    )
    models = await create_model_lister(httpx.MockTransport(recorder))(Provider.GROQ, KEY)
    assert default_model(Provider.GROQ, models) == "openai/gpt-oss-120b"


@pytest.mark.parametrize(
    ("status", "result"),
    [(200, KeyCheckResult.VALID), (401, KeyCheckResult.INVALID), (429, KeyCheckResult.UNKNOWN)],
)
@pytest.mark.parametrize("provider", COMPATIBLE)
async def test_key_checks(provider: Provider, status: int, result: KeyCheckResult) -> None:
    recorder = Recorder(status=status, payload={})
    assert await create_key_checker(httpx.MockTransport(recorder))(provider, KEY) is result
    assert str(recorder.requests[0].url) == COMPATIBLE_APIS[provider].key_check_url


async def test_openrouter_keys_are_checked_where_a_bad_key_fails() -> None:
    # Its model list answers anyone, so it would call every key valid.
    assert COMPATIBLE_APIS[Provider.OPENROUTER].key_check_url.endswith("/key")


# ----- Model names -----


@pytest.mark.parametrize(
    "name",
    ["gpt-6.1-sol", "openai/gpt-oss-120b", "meta-llama/llama-3.3-70b-instruct:free", "grok-4.1"],
)
def test_accepted_model_names(name: str) -> None:
    assert is_model_name(name)


@pytest.mark.parametrize("name", ["", "/etc", "a/../b", ".hidden", "a//b", "a b", "a?b", "x" * 201])
def test_refused_model_names(name: str) -> None:
    assert not is_model_name(name)


async def test_google_still_refuses_names_with_slashes() -> None:
    recorder = Recorder(content=b"")
    request = ChatRequest("models/gemini-x", (ChatTurn(Role.USER, "Hi"),))
    with pytest.raises(ProviderError) as caught:
        await stream(Provider.GOOGLE, recorder, request)
    assert caught.value.code is ProviderErrorCode.REQUEST_REJECTED
    assert recorder.requests == []
