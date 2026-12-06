"""Each provider's tool-calling format, and the checks on tool server addresses."""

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
from orchestrator_api.agent_tools import check_url, model_name
from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import FinishReason, ProviderError, ProviderErrorCode

KEY = "MARKER-agent-key"
ADD = ToolSpec(
    "helpers__add", "Adds.", {"type": "object", "properties": {"a": {"type": "integer"}}}
)

CONVERSATION = (
    AgentMessage("user", "Add 2 and 3"),
    AgentMessage("assistant", "Adding.", (ToolCall("c1", "helpers__add", {"a": 2}),)),
    AgentMessage("tool", "5", tool_call_id="c1", tool_name="helpers__add"),
    AgentMessage("tool", "Nope", tool_call_id="c2", tool_name="helpers__add", is_error=True),
)


class Recorder:
    def __init__(self, status: int, payload: object) -> None:
        self.status = status
        self.payload = payload
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        return httpx.Response(self.status, json=self.payload)

    @property
    def body(self) -> dict:
        return json.loads(self.requests[-1].content)


async def call(provider: Provider, recorder: Recorder, messages=CONVERSATION, tools=(ADD,)):
    caller = create_model_caller(httpx.MockTransport(recorder))
    return await caller(provider, KEY, AgentRequest("model-a", "Be useful.", messages, tools))


@pytest.mark.anyio
async def test_anthropic_tool_calls() -> None:
    recorder = Recorder(
        200,
        {
            "content": [
                {"type": "text", "text": "Let me check."},
                {"type": "tool_use", "id": "t9", "name": "helpers__add", "input": {"a": 1}},
            ],
            "stop_reason": "tool_use",
            "usage": {"input_tokens": 30, "output_tokens": 7},
        },
    )
    reply = await call(Provider.ANTHROPIC, recorder)
    request = recorder.requests[-1]
    assert str(request.url) == "https://api.anthropic.com/v1/messages"
    assert request.headers["x-api-key"] == KEY
    body = recorder.body
    assert body["system"] == "Be useful."
    assert body["tools"] == [
        {"name": "helpers__add", "description": "Adds.", "input_schema": ADD.input_schema}
    ]
    assert body["messages"][1] == {
        "role": "assistant",
        "content": [
            {"type": "text", "text": "Adding."},
            {"type": "tool_use", "id": "c1", "name": "helpers__add", "input": {"a": 2}},
        ],
    }
    # Both results go back together, in one user turn.
    assert body["messages"][2] == {
        "role": "user",
        "content": [
            {"type": "tool_result", "tool_use_id": "c1", "content": "5", "is_error": False},
            {"type": "tool_result", "tool_use_id": "c2", "content": "Nope", "is_error": True},
        ],
    }
    assert reply.text == "Let me check."
    assert reply.tool_calls == (ToolCall("t9", "helpers__add", {"a": 1}),)
    assert (reply.usage.input_tokens, reply.usage.output_tokens) == (30, 7)
    assert reply.raw[1]["type"] == "tool_use"


@pytest.mark.anyio
async def test_a_providers_own_record_is_sent_back_unchanged() -> None:
    raw = [{"type": "thinking", "thinking": "hmm", "signature": "sig"}]
    messages = (
        AgentMessage("user", "Hi"),
        AgentMessage("assistant", "", raw=raw, raw_provider="anthropic"),
        AgentMessage("user", "Go on"),
    )
    recorder = Recorder(200, {"content": [], "stop_reason": "end_turn", "usage": {}})
    await call(Provider.ANTHROPIC, recorder, messages)
    assert recorder.body["messages"][1]["content"] == raw


@pytest.mark.anyio
async def test_openai_tool_calls() -> None:
    reasoning = {"type": "reasoning", "id": "rs_1", "encrypted_content": "abc", "summary": []}
    recorder = Recorder(
        200,
        {
            "status": "completed",
            "output": [
                reasoning,
                {
                    "type": "function_call",
                    "call_id": "f1",
                    "name": "helpers__add",
                    "arguments": '{"a": 4}',
                },
            ],
            "usage": {"input_tokens": 12, "output_tokens": 3},
        },
    )
    reply = await call(Provider.OPENAI, recorder)
    request = recorder.requests[-1]
    assert str(request.url) == "https://api.openai.com/v1/responses"
    assert request.headers["authorization"] == f"Bearer {KEY}"
    body = recorder.body
    assert body["instructions"] == "Be useful."
    assert body["store"] is False
    assert body["include"] == ["reasoning.encrypted_content"]
    assert body["tools"][0] == {
        "type": "function",
        "name": "helpers__add",
        "description": "Adds.",
        "parameters": ADD.input_schema,
        "strict": False,
    }
    assert body["input"][1:] == [
        {"role": "assistant", "content": "Adding."},
        {"type": "function_call", "call_id": "c1", "name": "helpers__add", "arguments": '{"a": 2}'},
        {"type": "function_call_output", "call_id": "c1", "output": "5"},
        {"type": "function_call_output", "call_id": "c2", "output": "Nope"},
    ]
    assert reply.tool_calls == (ToolCall("f1", "helpers__add", {"a": 4}),)
    # Reasoning goes back with the next call.
    assert reply.raw[0] == reasoning


@pytest.mark.anyio
async def test_google_tool_calls() -> None:
    recorder = Recorder(
        200,
        {
            "candidates": [
                {
                    "content": {
                        "parts": [
                            {"text": "thinking", "thought": True},
                            {
                                "functionCall": {"name": "helpers__add", "args": {"a": 5}},
                                "thoughtSignature": "s",
                            },
                        ]
                    },
                    "finishReason": "STOP",
                }
            ],
            "usageMetadata": {
                "promptTokenCount": 9,
                "candidatesTokenCount": 2,
                "thoughtsTokenCount": 4,
            },
        },
    )
    reply = await call(Provider.GOOGLE, recorder)
    request = recorder.requests[-1]
    assert str(request.url) == (
        "https://generativelanguage.googleapis.com/v1beta/models/model-a:generateContent"
    )
    assert request.headers["x-goog-api-key"] == KEY
    body = recorder.body
    assert body["systemInstruction"] == {"parts": [{"text": "Be useful."}]}
    assert body["tools"][0]["functionDeclarations"][0]["parametersJsonSchema"] == ADD.input_schema
    assert body["contents"][1] == {
        "role": "model",
        "parts": [
            {"text": "Adding."},
            {"functionCall": {"name": "helpers__add", "args": {"a": 2}}},
        ],
    }
    assert body["contents"][2]["parts"] == [
        {"functionResponse": {"name": "helpers__add", "response": {"result": "5"}, "id": "c1"}},
        {"functionResponse": {"name": "helpers__add", "response": {"error": "Nope"}, "id": "c2"}},
    ]
    assert reply.text == ""
    assert reply.tool_calls == (ToolCall("call_1", "helpers__add", {"a": 5}),)
    assert (reply.usage.input_tokens, reply.usage.output_tokens) == (9, 6)
    # The thought signature is kept for the next call.
    assert reply.raw[1]["thoughtSignature"] == "s"


@pytest.mark.anyio
async def test_a_plain_answer_has_no_tool_calls() -> None:
    recorder = Recorder(
        200,
        {
            "content": [{"type": "text", "text": "Done."}],
            "stop_reason": "max_tokens",
            "usage": {"input_tokens": 1, "output_tokens": 1},
        },
    )
    reply = await call(Provider.ANTHROPIC, recorder, tools=())
    assert "tools" not in recorder.body
    assert (reply.text, reply.tool_calls, reply.reason) == ("Done.", (), FinishReason.LENGTH)


@pytest.mark.anyio
@pytest.mark.parametrize(
    ("status", "code"),
    [
        (401, ProviderErrorCode.KEY_REJECTED),
        (429, ProviderErrorCode.RATE_LIMITED),
        (500, ProviderErrorCode.PROVIDER_UNAVAILABLE),
    ],
)
async def test_errors_become_fixed_codes(status: int, code: ProviderErrorCode) -> None:
    recorder = Recorder(status, {"error": {"message": f"secret detail {KEY}"}})
    with pytest.raises(ProviderError) as raised:
        await call(Provider.ANTHROPIC, recorder)
    assert raised.value.code == code
    assert KEY not in str(raised.value)


@pytest.mark.anyio
async def test_a_bad_answer_is_a_provider_error() -> None:
    with pytest.raises(ProviderError) as raised:
        await call(Provider.OPENAI, Recorder(200, ["not", "an", "object"]))
    assert raised.value.code == ProviderErrorCode.PROVIDER_ERROR


@pytest.mark.anyio
async def test_unusual_model_names_are_refused_before_sending() -> None:
    recorder = Recorder(200, {})
    caller = create_model_caller(httpx.MockTransport(recorder))
    with pytest.raises(ProviderError):
        await caller(Provider.GOOGLE, KEY, AgentRequest("../x", "", CONVERSATION))
    assert recorder.requests == []


def test_message_state_round_trips() -> None:
    for message in CONVERSATION:
        assert AgentMessage.from_state(message.to_state()) == message


@pytest.mark.parametrize(
    "url",
    [
        "https://10.0.0.1/mcp",
        "https://127.0.0.1/mcp",
        "https://[::1]/mcp",
        "https://169.254.169.254/latest",
        "http://tools.example.com/mcp",
        "https://a:b@tools.example.com/mcp",
        "file:///etc/passwd",
    ],
)
def test_private_or_odd_addresses_are_refused_in_production(url: str) -> None:
    with pytest.raises(ValueError):
        check_url(url, allow_private=False)


def test_local_addresses_are_allowed_while_developing() -> None:
    assert check_url(" http://localhost:8000/mcp ", allow_private=True) == (
        "http://localhost:8000/mcp"
    )
    assert check_url("https://tools.example.com/mcp", allow_private=False)


def test_tool_names_are_safe_and_unique() -> None:
    taken: set[str] = set()
    assert model_name("My tools!", "search.web", taken) == "My_tools___search_web"
    assert model_name("My tools!", "search web", taken) == "My_tools___search_web_2"
    long = model_name("x" * 80, "y", taken)
    assert len(long) == 64
