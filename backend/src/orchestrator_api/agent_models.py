"""One model call with tools, for agents, behind one interface for every supported provider.

Agents don't stream: a step is shown when it's finished. The conversation is held in a
provider-neutral form. Each model turn also keeps the provider's own record of it (``raw``), which
is sent back unchanged on the next call, so reasoning items and Gemini's thought signatures are
kept between steps.

Checked against provider docs on 2026-12-06:
- Anthropic: platform.claude.com/docs/en/agents-and-tools/tool-use/implement-tool-use
- OpenAI: developers.openai.com/api/docs/guides/function-calling (Responses API)
- Google: ai.google.dev/gemini-api/docs/function-calling
- OpenAI-compatible providers: see compatible_providers.py (Chat Completions function calling)
"""

import json
import logging
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any

import httpx

from orchestrator_api.compatible_providers import COMPATIBLE_APIS, CompatibleApi
from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import (
    _ANTHROPIC_STOP_REASONS,
    _ANTHROPIC_VERSION,
    FinishReason,
    ProviderError,
    ProviderErrorCode,
    Usage,
    _code_for_status,
    _google_status_code,
    _openai_status_code,
    compatible_error,
    compatible_usage,
    is_model_name,
    is_path_safe_model_name,
)

logger = logging.getLogger(__name__)

_TIMEOUT = httpx.Timeout(connect=10, read=180, write=30, pool=10)
_MAX_RESPONSE_BYTES = 4_000_000
DEFAULT_MAX_OUTPUT_TOKENS = 4096


@dataclass(frozen=True)
class ToolSpec:
    name: str
    description: str
    input_schema: dict[str, Any]


@dataclass(frozen=True, repr=False)
class ToolCall:
    id: str
    name: str
    arguments: dict[str, Any]

    def __repr__(self) -> str:
        return f"ToolCall(id={self.id}, name={self.name})"


@dataclass(frozen=True, repr=False)
class AgentMessage:
    """One entry of an agent's conversation. ``role`` is user, assistant or tool."""

    role: str
    text: str = ""
    tool_calls: tuple[ToolCall, ...] = ()
    # For a tool result: which call it answers, and whether the tool failed.
    tool_call_id: str | None = None
    tool_name: str | None = None
    is_error: bool = False
    # For a model turn: the provider's own record of it, and which provider made it.
    raw: Any = None
    raw_provider: str | None = None

    def __repr__(self) -> str:
        return f"AgentMessage(role={self.role}, length={len(self.text)})"

    def to_state(self) -> dict[str, Any]:
        return {
            "role": self.role,
            "text": self.text,
            "tool_calls": [
                {"id": c.id, "name": c.name, "arguments": c.arguments} for c in self.tool_calls
            ],
            "tool_call_id": self.tool_call_id,
            "tool_name": self.tool_name,
            "is_error": self.is_error,
            "raw": self.raw,
            "raw_provider": self.raw_provider,
        }

    @classmethod
    def from_state(cls, value: dict[str, Any]) -> "AgentMessage":
        return cls(
            role=value["role"],
            text=value.get("text", ""),
            tool_calls=tuple(
                ToolCall(c["id"], c["name"], c.get("arguments") or {})
                for c in value.get("tool_calls") or []
            ),
            tool_call_id=value.get("tool_call_id"),
            tool_name=value.get("tool_name"),
            is_error=bool(value.get("is_error")),
            raw=value.get("raw"),
            raw_provider=value.get("raw_provider"),
        )


@dataclass(frozen=True)
class AgentRequest:
    model: str
    system: str
    messages: tuple[AgentMessage, ...]
    tools: tuple[ToolSpec, ...] = ()
    max_output_tokens: int = DEFAULT_MAX_OUTPUT_TOKENS


@dataclass(frozen=True, repr=False)
class AgentReply:
    text: str
    tool_calls: tuple[ToolCall, ...]
    usage: Usage
    reason: FinishReason
    raw: Any = field(default=None)

    def __repr__(self) -> str:
        return f"AgentReply(length={len(self.text)}, tool_calls={len(self.tool_calls)})"


ModelCaller = Callable[[Provider, str, AgentRequest], Awaitable[AgentReply]]


def _int(value: object) -> int:
    return value if isinstance(value, int) and not isinstance(value, bool) else 0


def _arguments(value: object) -> dict[str, Any]:
    """Arguments the model gave, as an object. Anything else becomes an empty object."""
    if isinstance(value, str):
        try:
            value = json.loads(value) if value else {}
        except json.JSONDecodeError:
            return {}
    return value if isinstance(value, dict) else {}


def _tool_groups(messages: tuple[AgentMessage, ...]) -> list[list[AgentMessage]]:
    """The conversation with consecutive tool results gathered, since some providers need that."""
    groups: list[list[AgentMessage]] = []
    for message in messages:
        if message.role == "tool" and groups and groups[-1][0].role == "tool":
            groups[-1].append(message)
        else:
            groups.append([message])
    return groups


# ----- Anthropic -----


def _anthropic_body(request: AgentRequest) -> dict[str, Any]:
    messages: list[dict[str, Any]] = []
    for group in _tool_groups(request.messages):
        first = group[0]
        if first.role == "user":
            messages.append({"role": "user", "content": first.text})
        elif first.role == "assistant":
            if first.raw_provider == Provider.ANTHROPIC.value and isinstance(first.raw, list):
                content = first.raw
            else:
                content = [{"type": "text", "text": first.text}] if first.text else []
                content += [
                    {"type": "tool_use", "id": c.id, "name": c.name, "input": c.arguments}
                    for c in first.tool_calls
                ]
            messages.append({"role": "assistant", "content": content})
        else:
            messages.append(
                {
                    "role": "user",
                    "content": [
                        {
                            "type": "tool_result",
                            "tool_use_id": m.tool_call_id,
                            "content": m.text,
                            "is_error": m.is_error,
                        }
                        for m in group
                    ],
                }
            )
    body: dict[str, Any] = {
        "model": request.model,
        "max_tokens": request.max_output_tokens,
        "system": request.system,
        "messages": messages,
    }
    if request.tools:
        body["tools"] = [
            {"name": t.name, "description": t.description, "input_schema": t.input_schema}
            for t in request.tools
        ]
    return body


def _anthropic_reply(payload: dict[str, Any]) -> AgentReply:
    content = payload.get("content")
    if not isinstance(content, list):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    texts: list[str] = []
    calls: list[ToolCall] = []
    for block in content:
        if not isinstance(block, dict):
            continue
        if block.get("type") == "text" and isinstance(block.get("text"), str):
            texts.append(block["text"])
        elif block.get("type") == "tool_use":
            calls.append(
                ToolCall(
                    str(block.get("id")), str(block.get("name")), _arguments(block.get("input"))
                )
            )
    usage = payload.get("usage") or {}
    reason = _ANTHROPIC_STOP_REASONS.get(payload.get("stop_reason"), FinishReason.COMPLETE)
    return AgentReply(
        "".join(texts),
        tuple(calls),
        Usage(_int(usage.get("input_tokens")), _int(usage.get("output_tokens"))),
        reason,
        raw=content,
    )


# ----- OpenAI -----


def _openai_body(request: AgentRequest) -> dict[str, Any]:
    items: list[Any] = []
    for message in request.messages:
        if message.role == "user":
            items.append({"role": "user", "content": message.text})
        elif message.role == "assistant":
            if message.raw_provider == Provider.OPENAI.value and isinstance(message.raw, list):
                items.extend(message.raw)
                continue
            if message.text:
                items.append({"role": "assistant", "content": message.text})
            items.extend(
                {
                    "type": "function_call",
                    "call_id": c.id,
                    "name": c.name,
                    "arguments": json.dumps(c.arguments),
                }
                for c in message.tool_calls
            )
        else:
            items.append(
                {
                    "type": "function_call_output",
                    "call_id": message.tool_call_id,
                    "output": message.text,
                }
            )
    body: dict[str, Any] = {
        "model": request.model,
        "instructions": request.system,
        "input": items,
        "max_output_tokens": request.max_output_tokens,
        # Nothing is kept at OpenAI, so reasoning comes back encrypted to send with the next call.
        "store": False,
        "include": ["reasoning.encrypted_content"],
    }
    if request.tools:
        body["tools"] = [
            {
                "type": "function",
                "name": t.name,
                "description": t.description,
                "parameters": t.input_schema,
                "strict": False,
            }
            for t in request.tools
        ]
    return body


def _openai_reply(payload: dict[str, Any]) -> AgentReply:
    output = payload.get("output")
    if not isinstance(output, list):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    texts: list[str] = []
    calls: list[ToolCall] = []
    refused = False
    for item in output:
        if not isinstance(item, dict):
            continue
        if item.get("type") == "message":
            for part in item.get("content") or []:
                if not isinstance(part, dict):
                    continue
                if part.get("type") == "output_text" and isinstance(part.get("text"), str):
                    texts.append(part["text"])
                elif part.get("type") == "refusal" and isinstance(part.get("refusal"), str):
                    refused = True
                    texts.append(part["refusal"])
        elif item.get("type") == "function_call":
            calls.append(
                ToolCall(
                    str(item.get("call_id")),
                    str(item.get("name")),
                    _arguments(item.get("arguments")),
                )
            )
    usage = payload.get("usage") or {}
    if payload.get("status") == "incomplete":
        why = (payload.get("incomplete_details") or {}).get("reason")
        reason = FinishReason.BLOCKED if why == "content_filter" else FinishReason.LENGTH
    else:
        reason = FinishReason.BLOCKED if refused else FinishReason.COMPLETE
    return AgentReply(
        "".join(texts),
        tuple(calls),
        Usage(_int(usage.get("input_tokens")), _int(usage.get("output_tokens"))),
        reason,
        raw=output,
    )


# ----- Google -----


def _google_body(request: AgentRequest) -> dict[str, Any]:
    contents: list[dict[str, Any]] = []
    for group in _tool_groups(request.messages):
        first = group[0]
        if first.role == "user":
            contents.append({"role": "user", "parts": [{"text": first.text}]})
        elif first.role == "assistant":
            if first.raw_provider == Provider.GOOGLE.value and isinstance(first.raw, list):
                parts = first.raw
            else:
                parts = [{"text": first.text}] if first.text else []
                parts += [
                    {"functionCall": {"name": c.name, "args": c.arguments}}
                    for c in first.tool_calls
                ]
            contents.append({"role": "model", "parts": parts})
        else:
            parts = []
            for m in group:
                response: dict[str, Any] = {
                    "name": m.tool_name,
                    "response": {"error": m.text} if m.is_error else {"result": m.text},
                }
                if m.tool_call_id and not m.tool_call_id.startswith("call_"):
                    # An ID Google gave the call, sent back so it can match the answer.
                    response["id"] = m.tool_call_id
                parts.append({"functionResponse": response})
            contents.append({"role": "user", "parts": parts})
    body: dict[str, Any] = {
        "systemInstruction": {"parts": [{"text": request.system}]},
        "contents": contents,
        "generationConfig": {"maxOutputTokens": request.max_output_tokens},
    }
    if request.tools:
        body["tools"] = [
            {
                "functionDeclarations": [
                    {
                        "name": t.name,
                        "description": t.description,
                        "parametersJsonSchema": t.input_schema,
                    }
                    for t in request.tools
                ]
            }
        ]
    return body


_GOOGLE_LENGTH = {"MAX_TOKENS"}
_GOOGLE_COMPLETE = {"STOP", "FINISH_REASON_UNSPECIFIED", None}


def _google_reply(payload: dict[str, Any]) -> AgentReply:
    metadata = payload.get("usageMetadata") or {}
    usage = Usage(
        _int(metadata.get("promptTokenCount")),
        _int(metadata.get("candidatesTokenCount")) + _int(metadata.get("thoughtsTokenCount")),
    )
    if (payload.get("promptFeedback") or {}).get("blockReason"):
        return AgentReply("", (), usage, FinishReason.BLOCKED, raw=[])
    candidates = payload.get("candidates")
    if not isinstance(candidates, list) or not candidates or not isinstance(candidates[0], dict):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    candidate = candidates[0]
    parts = (candidate.get("content") or {}).get("parts") or []
    texts: list[str] = []
    calls: list[ToolCall] = []
    for part in parts:
        if not isinstance(part, dict):
            continue
        if isinstance(part.get("text"), str) and not part.get("thought"):
            texts.append(part["text"])
        call = part.get("functionCall")
        if isinstance(call, dict):
            call_id = (
                call.get("id") if isinstance(call.get("id"), str) else f"call_{len(calls) + 1}"
            )
            calls.append(ToolCall(call_id, str(call.get("name")), _arguments(call.get("args"))))
    finish = candidate.get("finishReason")
    if finish in _GOOGLE_COMPLETE:
        reason = FinishReason.COMPLETE
    elif finish in _GOOGLE_LENGTH:
        reason = FinishReason.LENGTH
    else:
        reason = FinishReason.BLOCKED
    return AgentReply("".join(texts), tuple(calls), usage, reason, raw=parts)


# ----- OpenAI-compatible (Groq, OpenRouter, DeepSeek, Mistral, xAI) -----


def _compatible_body(api: CompatibleApi) -> Callable[[AgentRequest], dict[str, Any]]:
    def body(request: AgentRequest) -> dict[str, Any]:
        # Rebuilt from the neutral form every time: these providers keep nothing between calls,
        # and some refuse their own reasoning fields when they're sent back.
        messages: list[dict[str, Any]] = [{"role": "system", "content": request.system}]
        for message in request.messages:
            if message.role == "user":
                messages.append({"role": "user", "content": message.text})
            elif message.role == "assistant":
                entry: dict[str, Any] = {"role": "assistant", "content": message.text}
                if message.tool_calls:
                    entry["tool_calls"] = [
                        {
                            "id": c.id,
                            "type": "function",
                            "function": {"name": c.name, "arguments": json.dumps(c.arguments)},
                        }
                        for c in message.tool_calls
                    ]
                messages.append(entry)
            else:
                result: dict[str, Any] = {
                    "role": "tool",
                    "tool_call_id": message.tool_call_id,
                    # These providers have no error flag on a result, so the text says it.
                    "content": f"Error: {message.text}" if message.is_error else message.text,
                }
                if api.names_tool_results and message.tool_name:
                    result["name"] = message.tool_name
                messages.append(result)
        body: dict[str, Any] = {
            "model": request.model,
            "messages": messages,
            "max_tokens": request.max_output_tokens,
        }
        if request.tools:
            body["tools"] = [
                {
                    "type": "function",
                    "function": {
                        "name": t.name,
                        "description": t.description,
                        "parameters": t.input_schema,
                    },
                }
                for t in request.tools
            ]
        return body

    return body


def _compatible_reply(payload: dict[str, Any]) -> AgentReply:
    if "error" in payload:
        raise ProviderError(compatible_error(payload.get("error")))
    choices = payload.get("choices")
    if not isinstance(choices, list) or not choices or not isinstance(choices[0], dict):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    choice = choices[0]
    message = choice.get("message") or {}
    if not isinstance(message, dict):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    text = message.get("content") if isinstance(message.get("content"), str) else ""
    calls: list[ToolCall] = []
    for item in message.get("tool_calls") or []:
        if not isinstance(item, dict) or not isinstance(item.get("function"), dict):
            continue
        function = item["function"]
        call_id = item.get("id") if isinstance(item.get("id"), str) else f"call_{len(calls) + 1}"
        calls.append(
            ToolCall(call_id, str(function.get("name")), _arguments(function.get("arguments")))
        )
    finish = choice.get("finish_reason")
    if finish == "length":
        reason = FinishReason.LENGTH
    elif finish == "content_filter":
        reason = FinishReason.BLOCKED
    else:
        reason = FinishReason.COMPLETE
    return AgentReply(text, tuple(calls), compatible_usage(payload.get("usage")), reason)


def _path_safe(model: str) -> str:
    if not is_path_safe_model_name(model):
        raise ProviderError(ProviderErrorCode.REQUEST_REJECTED)
    return model


# ----- Shared -----


@dataclass(frozen=True)
class _Adapter:
    url: Callable[[str], str]
    headers: Callable[[str], dict[str, str]]
    body: Callable[[AgentRequest], dict[str, Any]]
    reply: Callable[[dict[str, Any]], AgentReply]
    status_code: Callable[[int, str], ProviderErrorCode]


_ADAPTERS = {
    Provider.ANTHROPIC: _Adapter(
        lambda _: "https://api.anthropic.com/v1/messages",
        lambda key: {"x-api-key": key, "anthropic-version": _ANTHROPIC_VERSION},
        _anthropic_body,
        _anthropic_reply,
        _code_for_status,
    ),
    Provider.OPENAI: _Adapter(
        lambda _: "https://api.openai.com/v1/responses",
        lambda key: {"Authorization": f"Bearer {key}"},
        _openai_body,
        _openai_reply,
        _openai_status_code,
    ),
    Provider.GOOGLE: _Adapter(
        lambda model: (
            f"https://generativelanguage.googleapis.com/v1beta/models/{_path_safe(model)}"
            ":generateContent"
        ),
        lambda key: {"x-goog-api-key": key},
        _google_body,
        _google_reply,
        _google_status_code,
    ),
    **{
        provider: _Adapter(
            lambda _, api=api: f"{api.base_url}/chat/completions",
            lambda key: {"Authorization": f"Bearer {key}"},
            _compatible_body(api),
            _compatible_reply,
            _openai_status_code,
        )
        for provider, api in COMPATIBLE_APIS.items()
    },
}


def create_model_caller(transport: httpx.AsyncBaseTransport | None = None) -> ModelCaller:
    async def call(provider: Provider, api_key: str, request: AgentRequest) -> AgentReply:
        if not is_model_name(request.model) or not request.messages:
            raise ProviderError(ProviderErrorCode.REQUEST_REJECTED)
        adapter = _ADAPTERS[provider]
        try:
            # No redirects, so a key can only ever be sent to the address above.
            async with (
                httpx.AsyncClient(
                    transport=transport, timeout=_TIMEOUT, follow_redirects=False
                ) as client,
                client.stream(
                    "POST",
                    adapter.url(request.model),
                    headers=adapter.headers(api_key),
                    json=adapter.body(request),
                ) as response,
            ):
                body = bytearray()
                async for chunk in response.aiter_bytes():
                    body.extend(chunk)
                    if len(body) > _MAX_RESPONSE_BYTES:
                        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
                text = body.decode("utf-8", errors="replace")
                if response.status_code != 200:
                    raise ProviderError(adapter.status_code(response.status_code, text[:16_384]))
        except httpx.HTTPError as error:
            logger.warning("Agent call to %s failed: %s", provider.value, type(error).__name__)
            raise ProviderError(ProviderErrorCode.NETWORK_ERROR) from None
        except ProviderError as error:
            logger.warning("Agent call to %s ended with %s", provider.value, error.code.value)
            raise
        try:
            payload = json.loads(text)
        except json.JSONDecodeError:
            raise ProviderError(ProviderErrorCode.PROVIDER_ERROR) from None
        if not isinstance(payload, dict):
            raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
        return adapter.reply(payload)

    return call
