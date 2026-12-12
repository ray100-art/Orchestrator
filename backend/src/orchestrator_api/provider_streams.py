"""Streams a chat reply from any supported provider behind one interface.

Each adapter sends the conversation with streaming on and turns the provider's server-sent events
into text pieces and one closing event. Problems become a ProviderError with a fixed code, so the
provider's own error text, which can repeat request details, never reaches the app or the logs.

Checked against provider docs on 2026-11-16:
- Anthropic: platform.claude.com/docs/en/build-with-claude/streaming and /api/errors
- OpenAI: developers.openai.com/api/docs/guides/streaming-responses and the Responses API reference
- Google: aistudio.google.com/api-reference/generate-content
- OpenAI-compatible providers: see compatible_providers.py (Chat Completions streaming)
"""

import json
import logging
from collections.abc import AsyncIterator, Callable, Mapping
from dataclasses import dataclass
from enum import StrEnum
from typing import Any

import httpx

from orchestrator_api.compatible_providers import COMPATIBLE_APIS, CompatibleApi
from orchestrator_api.models import Provider

logger = logging.getLogger(__name__)

_ANTHROPIC_VERSION = "2026-10-21"
# A reply can pause for a while between pieces, for example while a model thinks.
_TIMEOUT = httpx.Timeout(connect=10, read=120, write=10, pool=10)
DEFAULT_MAX_OUTPUT_TOKENS = 4096


class Role(StrEnum):
    USER = "user"
    ASSISTANT = "assistant"


@dataclass(frozen=True, repr=False)
class ChatTurn:
    role: Role
    text: str

    def __repr__(self) -> str:
        # Message text is never logged, even by accident.
        return f"ChatTurn(role={self.role.value}, length={len(self.text)})"


@dataclass(frozen=True)
class ChatRequest:
    model: str
    turns: tuple[ChatTurn, ...]
    system: str | None = None
    max_output_tokens: int = DEFAULT_MAX_OUTPUT_TOKENS


@dataclass(frozen=True)
class Usage:
    input_tokens: int = 0
    output_tokens: int = 0


class FinishReason(StrEnum):
    COMPLETE = "complete"
    # The reply hit the output limit and was cut short.
    LENGTH = "length"
    # The provider refused or filtered the reply.
    BLOCKED = "blocked"


@dataclass(frozen=True, repr=False)
class TextPiece:
    text: str

    def __repr__(self) -> str:
        return f"TextPiece(length={len(self.text)})"


@dataclass(frozen=True)
class ReplyEnd:
    reason: FinishReason
    usage: Usage


StreamEvent = TextPiece | ReplyEnd


class ProviderErrorCode(StrEnum):
    KEY_REJECTED = "key_rejected"
    OUT_OF_CREDIT = "out_of_credit"
    RATE_LIMITED = "rate_limited"
    MODEL_UNAVAILABLE = "model_unavailable"
    REQUEST_REJECTED = "request_rejected"
    # The conversation is longer than the model accepts.
    CHAT_TOO_LONG = "chat_too_long"
    PROVIDER_UNAVAILABLE = "provider_unavailable"
    # The connection failed or ended before the reply was finished.
    NETWORK_ERROR = "network_error"
    # The provider answered in a way this adapter doesn't understand.
    PROVIDER_ERROR = "provider_error"


class ProviderError(Exception):
    """A reply failed. Carries only a fixed code, never the provider's message."""

    def __init__(self, code: ProviderErrorCode) -> None:
        super().__init__(code.value)
        self.code = code


ChatStreamer = Callable[[Provider, str, ChatRequest], AsyncIterator[StreamEvent]]


# ----- Server-sent events -----


@dataclass(frozen=True)
class _Event:
    name: str
    data: str


async def _read_events(response: httpx.Response) -> AsyncIterator[_Event]:
    name = ""
    data: list[str] = []
    async for line in response.aiter_lines():
        if line == "":
            if data:
                yield _Event(name or "message", "\n".join(data))
            name, data = "", []
        elif line.startswith(":"):
            continue
        else:
            field, _, value = line.partition(":")
            value = value.removeprefix(" ")
            if field == "event":
                name = value
            elif field == "data":
                data.append(value)
    if data:
        yield _Event(name or "message", "\n".join(data))


def _parse(event: _Event) -> dict[str, Any]:
    try:
        payload = json.loads(event.data)
    except json.JSONDecodeError:
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR) from None
    if not isinstance(payload, dict):
        raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
    return payload


def _int(value: object) -> int:
    return value if isinstance(value, int) and not isinstance(value, bool) else 0


# ----- HTTP errors before the stream starts -----


# How each provider says the conversation is too long, checked on 2026-11-16. Anthropic: 400
# "prompt is too long". OpenAI: code "context_length_exceeded". Google: 400 INVALID_ARGUMENT,
# "The input token count (N) exceeds the maximum number of tokens allowed (M)". None of these
# are documented as fixed, so they're matched loosely and only on a refused request.
_TOO_LONG_PHRASES = (
    "prompt is too long",
    "context_length_exceeded",
    "exceeds the context window",
    "input token count",
    "exceeds the maximum number of tokens",
)


def _says_too_long(text: str) -> bool:
    lowered = text.lower()
    return any(phrase in lowered for phrase in _TOO_LONG_PHRASES)


def _code_for_status(status: int, body: str = "") -> ProviderErrorCode:
    # Anthropic's 413 means the request was over its size limit, which only a very long chat
    # can reach, since each message is capped.
    if status == 413 or (status == 400 and _says_too_long(body)):
        return ProviderErrorCode.CHAT_TOO_LONG
    if status == 401:
        return ProviderErrorCode.KEY_REJECTED
    if status == 402:
        return ProviderErrorCode.OUT_OF_CREDIT
    if status == 404:
        return ProviderErrorCode.MODEL_UNAVAILABLE
    if status == 429:
        return ProviderErrorCode.RATE_LIMITED
    if status in (400, 403, 413, 422):
        return ProviderErrorCode.REQUEST_REJECTED
    if status >= 500:
        return ProviderErrorCode.PROVIDER_UNAVAILABLE
    return ProviderErrorCode.PROVIDER_ERROR


def _openai_status_code(status: int, body: str) -> ProviderErrorCode:
    # OpenAI uses 429 both for going too fast and for running out of credit.
    if status == 429 and "insufficient_quota" in body:
        return ProviderErrorCode.OUT_OF_CREDIT
    return _code_for_status(status, body)


def _google_status_code(status: int, body: str) -> ProviderErrorCode:
    # Google has used 400 with this reason for a bad key, and 403 for leaked or denied keys.
    if (status == 400 and "API_KEY_INVALID" in body) or status == 403:
        return ProviderErrorCode.KEY_REJECTED
    return _code_for_status(status, body)


# ----- Anthropic -----

_ANTHROPIC_ERROR_TYPES = {
    "authentication_error": ProviderErrorCode.KEY_REJECTED,
    "permission_error": ProviderErrorCode.REQUEST_REJECTED,
    "billing_error": ProviderErrorCode.OUT_OF_CREDIT,
    "not_found_error": ProviderErrorCode.MODEL_UNAVAILABLE,
    "invalid_request_error": ProviderErrorCode.REQUEST_REJECTED,
    "request_too_large": ProviderErrorCode.CHAT_TOO_LONG,
    "rate_limit_error": ProviderErrorCode.RATE_LIMITED,
    "api_error": ProviderErrorCode.PROVIDER_UNAVAILABLE,
    "timeout_error": ProviderErrorCode.PROVIDER_UNAVAILABLE,
    "overloaded_error": ProviderErrorCode.PROVIDER_UNAVAILABLE,
}

_ANTHROPIC_STOP_REASONS = {
    "max_tokens": FinishReason.LENGTH,
    "model_context_window_exceeded": FinishReason.LENGTH,
    "refusal": FinishReason.BLOCKED,
}


def _anthropic_request(api_key: str, request: ChatRequest) -> tuple[str, dict[str, str], dict]:
    body: dict[str, Any] = {
        "model": request.model,
        "max_tokens": request.max_output_tokens,
        "messages": [{"role": turn.role.value, "content": turn.text} for turn in request.turns],
        "stream": True,
    }
    if request.system:
        body["system"] = request.system
    headers = {"x-api-key": api_key, "anthropic-version": _ANTHROPIC_VERSION}
    return "https://api.anthropic.com/v1/messages", headers, body


async def _anthropic_events(events: AsyncIterator[_Event]) -> AsyncIterator[StreamEvent]:
    input_tokens = output_tokens = 0
    reason = FinishReason.COMPLETE
    async for event in events:
        if event.name == "ping":
            continue
        payload = _parse(event)
        kind = payload.get("type")
        if kind == "message_start":
            usage = (payload.get("message") or {}).get("usage") or {}
            input_tokens = _int(usage.get("input_tokens"))
            output_tokens = _int(usage.get("output_tokens"))
        elif kind == "content_block_delta":
            delta = payload.get("delta") or {}
            # Thinking and other block types aren't shown in chat.
            if delta.get("type") == "text_delta" and delta.get("text"):
                yield TextPiece(delta["text"])
        elif kind == "message_delta":
            stop_reason = (payload.get("delta") or {}).get("stop_reason")
            reason = _ANTHROPIC_STOP_REASONS.get(stop_reason, FinishReason.COMPLETE)
            # These counts are running totals, so the latest wins.
            usage = payload.get("usage") or {}
            input_tokens = _int(usage.get("input_tokens")) or input_tokens
            output_tokens = _int(usage.get("output_tokens")) or output_tokens
        elif kind == "message_stop":
            yield ReplyEnd(reason, Usage(input_tokens, output_tokens))
            return
        elif kind == "error":
            error = payload.get("error") or {}
            message = error.get("message")
            if isinstance(message, str) and _says_too_long(message):
                raise ProviderError(ProviderErrorCode.CHAT_TOO_LONG)
            raise ProviderError(
                _ANTHROPIC_ERROR_TYPES.get(error.get("type"), ProviderErrorCode.PROVIDER_ERROR)
            )
    raise ProviderError(ProviderErrorCode.NETWORK_ERROR)


# ----- OpenAI -----

_OPENAI_ERROR_CODES = {
    "invalid_api_key": ProviderErrorCode.KEY_REJECTED,
    "insufficient_quota": ProviderErrorCode.OUT_OF_CREDIT,
    "rate_limit_exceeded": ProviderErrorCode.RATE_LIMITED,
    "model_not_found": ProviderErrorCode.MODEL_UNAVAILABLE,
    "context_length_exceeded": ProviderErrorCode.CHAT_TOO_LONG,
    "server_error": ProviderErrorCode.PROVIDER_UNAVAILABLE,
    "vector_store_timeout": ProviderErrorCode.PROVIDER_UNAVAILABLE,
}


def _openai_request(api_key: str, request: ChatRequest) -> tuple[str, dict[str, str], dict]:
    body: dict[str, Any] = {
        "model": request.model,
        "input": [{"role": turn.role.value, "content": turn.text} for turn in request.turns],
        "max_output_tokens": request.max_output_tokens,
        "stream": True,
        # The conversation is kept by us, not by the provider.
        "store": False,
    }
    if request.system:
        body["instructions"] = request.system
    return "https://api.openai.com/v1/responses", {"Authorization": f"Bearer {api_key}"}, body


def _openai_usage(response: dict[str, Any]) -> Usage:
    usage = response.get("usage") or {}
    return Usage(_int(usage.get("input_tokens")), _int(usage.get("output_tokens")))


def _openai_error(error: object) -> ProviderErrorCode:
    code = error.get("code") if isinstance(error, dict) else None
    return _OPENAI_ERROR_CODES.get(code, ProviderErrorCode.PROVIDER_ERROR)


async def _openai_events(events: AsyncIterator[_Event]) -> AsyncIterator[StreamEvent]:
    refused = False
    async for event in events:
        payload = _parse(event)
        kind = payload.get("type")
        if kind == "response.output_text.delta":
            if payload.get("delta"):
                yield TextPiece(payload["delta"])
        elif kind == "response.refusal.delta":
            # The refusal is the model's own explanation, so it's shown like any reply.
            refused = True
            if payload.get("delta"):
                yield TextPiece(payload["delta"])
        elif kind == "response.completed":
            response = payload.get("response") or {}
            reason = FinishReason.BLOCKED if refused else FinishReason.COMPLETE
            yield ReplyEnd(reason, _openai_usage(response))
            return
        elif kind == "response.incomplete":
            response = payload.get("response") or {}
            why = (response.get("incomplete_details") or {}).get("reason")
            reason = FinishReason.BLOCKED if why == "content_filter" else FinishReason.LENGTH
            yield ReplyEnd(reason, _openai_usage(response))
            return
        elif kind == "response.failed":
            raise ProviderError(_openai_error((payload.get("response") or {}).get("error")))
        elif kind == "error":
            raise ProviderError(_openai_error(payload))
    raise ProviderError(ProviderErrorCode.NETWORK_ERROR)


# ----- Google -----

_GOOGLE_BLOCKED = {
    "SAFETY",
    "RECITATION",
    "BLOCKLIST",
    "PROHIBITED_CONTENT",
    "SPII",
    "IMAGE_SAFETY",
    "IMAGE_PROHIBITED_CONTENT",
    "IMAGE_RECITATION",
    "IMAGE_OTHER",
    "OTHER",
}

_GOOGLE_ERROR_STATUSES = {
    "UNAUTHENTICATED": ProviderErrorCode.KEY_REJECTED,
    "PERMISSION_DENIED": ProviderErrorCode.KEY_REJECTED,
    "RESOURCE_EXHAUSTED": ProviderErrorCode.RATE_LIMITED,
    "NOT_FOUND": ProviderErrorCode.MODEL_UNAVAILABLE,
    "INVALID_ARGUMENT": ProviderErrorCode.REQUEST_REJECTED,
    "FAILED_PRECONDITION": ProviderErrorCode.REQUEST_REJECTED,
    "INTERNAL": ProviderErrorCode.PROVIDER_UNAVAILABLE,
    "UNAVAILABLE": ProviderErrorCode.PROVIDER_UNAVAILABLE,
    "DEADLINE_EXCEEDED": ProviderErrorCode.PROVIDER_UNAVAILABLE,
}


def _google_request(api_key: str, request: ChatRequest) -> tuple[str, dict[str, str], dict]:
    roles = {Role.USER: "user", Role.ASSISTANT: "model"}
    body: dict[str, Any] = {
        "contents": [
            {"role": roles[turn.role], "parts": [{"text": turn.text}]} for turn in request.turns
        ],
        "generationConfig": {"maxOutputTokens": request.max_output_tokens},
    }
    if request.system:
        body["systemInstruction"] = {"parts": [{"text": request.system}]}
    # The model name goes into the path, so only plain model names are accepted.
    if not is_path_safe_model_name(request.model):
        raise ProviderError(ProviderErrorCode.REQUEST_REJECTED)
    url = (
        "https://generativelanguage.googleapis.com/v1beta/models/"
        f"{request.model}:streamGenerateContent?alt=sse"
    )
    # A header, not Google's ?key= example, because URLs end up in logs.
    return url, {"x-goog-api-key": api_key}, body


async def _google_events(events: AsyncIterator[_Event]) -> AsyncIterator[StreamEvent]:
    usage = Usage()
    async for event in events:
        payload = _parse(event)
        if "error" in payload:
            error = payload.get("error") or {}
            status = error.get("status")
            message = error.get("message")
            if isinstance(message, str) and _says_too_long(message):
                raise ProviderError(ProviderErrorCode.CHAT_TOO_LONG)
            raise ProviderError(
                _GOOGLE_ERROR_STATUSES.get(status, ProviderErrorCode.PROVIDER_ERROR)
            )
        metadata = payload.get("usageMetadata")
        if isinstance(metadata, dict):
            # Thinking is billed as output, so it counts here even though it isn't shown.
            usage = Usage(
                _int(metadata.get("promptTokenCount")),
                _int(metadata.get("candidatesTokenCount"))
                + _int(metadata.get("thoughtsTokenCount")),
            )
        if (payload.get("promptFeedback") or {}).get("blockReason"):
            yield ReplyEnd(FinishReason.BLOCKED, usage)
            return
        candidates = payload.get("candidates") or []
        candidate = candidates[0] if candidates and isinstance(candidates[0], dict) else {}
        for part in (candidate.get("content") or {}).get("parts") or []:
            if isinstance(part, dict) and part.get("text") and not part.get("thought"):
                yield TextPiece(part["text"])
        finish = candidate.get("finishReason")
        if finish and finish != "FINISH_REASON_UNSPECIFIED":
            # Usage normally comes with the finishing chunk.
            if finish == "STOP":
                yield ReplyEnd(FinishReason.COMPLETE, usage)
            elif finish == "MAX_TOKENS":
                yield ReplyEnd(FinishReason.LENGTH, usage)
            elif finish in _GOOGLE_BLOCKED:
                yield ReplyEnd(FinishReason.BLOCKED, usage)
            else:
                raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
            return
    raise ProviderError(ProviderErrorCode.NETWORK_ERROR)


# ----- OpenAI-compatible (Groq, OpenRouter, DeepSeek, Mistral, xAI) -----

_COMPATIBLE_FINISH = {
    "length": FinishReason.LENGTH,
    "content_filter": FinishReason.BLOCKED,
}


def compatible_error(error: object) -> ProviderErrorCode:
    """The code for an error object sent inside a reply, as OpenRouter and others do."""
    if not isinstance(error, dict):
        return ProviderErrorCode.PROVIDER_ERROR
    code = error.get("code")
    if isinstance(code, int) and not isinstance(code, bool):
        return _code_for_status(code, str(error.get("message") or ""))
    message = error.get("message")
    if isinstance(message, str) and _says_too_long(message):
        return ProviderErrorCode.CHAT_TOO_LONG
    if isinstance(code, str):
        return _OPENAI_ERROR_CODES.get(code, ProviderErrorCode.PROVIDER_ERROR)
    return ProviderErrorCode.PROVIDER_ERROR


def compatible_usage(usage: object) -> Usage:
    if not isinstance(usage, dict):
        return Usage()
    return Usage(_int(usage.get("prompt_tokens")), _int(usage.get("completion_tokens")))


def _compatible_request(api: CompatibleApi):
    def build(api_key: str, request: ChatRequest) -> tuple[str, dict[str, str], dict]:
        messages: list[dict[str, Any]] = []
        if request.system:
            messages.append({"role": "system", "content": request.system})
        messages += [{"role": turn.role.value, "content": turn.text} for turn in request.turns]
        body: dict[str, Any] = {
            "model": request.model,
            "messages": messages,
            "max_tokens": request.max_output_tokens,
            "stream": True,
        }
        if api.asks_for_stream_usage:
            body["stream_options"] = {"include_usage": True}
        return f"{api.base_url}/chat/completions", {"Authorization": f"Bearer {api_key}"}, body

    return build


async def _compatible_events(events: AsyncIterator[_Event]) -> AsyncIterator[StreamEvent]:
    reason: FinishReason | None = None
    usage = Usage()
    async for event in events:
        if event.data.strip() == "[DONE]":
            break
        payload = _parse(event)
        if "error" in payload:
            raise ProviderError(compatible_error(payload.get("error")))
        if payload.get("usage"):
            # Sent with the last piece, or in a piece of its own after it.
            usage = compatible_usage(payload.get("usage"))
        choices = payload.get("choices") or []
        choice = choices[0] if choices and isinstance(choices[0], dict) else {}
        delta = choice.get("delta") or {}
        # Reasoning comes in other fields and isn't shown in chat.
        content = delta.get("content") if isinstance(delta, dict) else None
        if isinstance(content, str) and content:
            yield TextPiece(content)
        finish = choice.get("finish_reason")
        if isinstance(finish, str) and finish:
            if finish == "error":
                raise ProviderError(ProviderErrorCode.PROVIDER_ERROR)
            reason = _COMPATIBLE_FINISH.get(finish, FinishReason.COMPLETE)
    if reason is None:
        # The connection ended before the provider said the reply was finished.
        raise ProviderError(ProviderErrorCode.NETWORK_ERROR)
    yield ReplyEnd(reason, usage)


# ----- Shared -----


@dataclass(frozen=True)
class _Adapter:
    build: Callable[[str, ChatRequest], tuple[str, Mapping[str, str], dict]]
    status_code: Callable[[int, str], ProviderErrorCode]
    events: Callable[[AsyncIterator[_Event]], AsyncIterator[StreamEvent]]


_ADAPTERS = {
    Provider.ANTHROPIC: _Adapter(_anthropic_request, _code_for_status, _anthropic_events),
    Provider.OPENAI: _Adapter(_openai_request, _openai_status_code, _openai_events),
    Provider.GOOGLE: _Adapter(_google_request, _google_status_code, _google_events),
    **{
        provider: _Adapter(_compatible_request(api), _openai_status_code, _compatible_events)
        for provider, api in COMPATIBLE_APIS.items()
    },
}

_MAX_ERROR_BODY_BYTES = 16_384


def is_model_name(model: str) -> bool:
    """A model name chats, agents and imports accept.

    OpenRouter and Groq name models like ``meta-llama/llama-3.3-70b-instruct:free``, so slashes
    and colons are allowed, but nothing that could step out of a path.
    """
    return (
        0 < len(model) <= 200
        and all(c.isalnum() or c in "-._/:" for c in model)
        and not model.startswith(("/", "."))
        and ".." not in model
        and "//" not in model
    )


def is_path_safe_model_name(model: str) -> bool:
    """The stricter rule for Google, which puts the model name into the request's path."""
    return 0 < len(model) <= 200 and all(c.isalnum() or c in "-._" for c in model)


def create_chat_streamer(transport: httpx.AsyncBaseTransport | None = None) -> ChatStreamer:
    async def stream(
        provider: Provider, api_key: str, request: ChatRequest
    ) -> AsyncIterator[StreamEvent]:
        if not is_model_name(request.model) or not request.turns:
            raise ProviderError(ProviderErrorCode.REQUEST_REJECTED)
        adapter = _ADAPTERS[provider]
        url, headers, body = adapter.build(api_key, request)
        try:
            # No redirects, so a key can only ever be sent to the address above.
            async with (
                httpx.AsyncClient(
                    transport=transport, timeout=_TIMEOUT, follow_redirects=False
                ) as client,
                client.stream("POST", url, headers=headers, json=body) as response,
            ):
                if response.status_code != 200:
                    error_body = await _read_limited(response)
                    raise ProviderError(adapter.status_code(response.status_code, error_body))
                async for event in adapter.events(_read_events(response)):
                    yield event
        except httpx.HTTPError as error:
            # The type only: error text could repeat request details.
            logger.warning("Chat stream from %s failed: %s", provider.value, type(error).__name__)
            raise ProviderError(ProviderErrorCode.NETWORK_ERROR) from None
        except ProviderError as error:
            logger.warning("Chat stream from %s ended with %s", provider.value, error.code.value)
            raise

    return stream


async def _read_limited(response: httpx.Response) -> str:
    collected = bytearray()
    async for chunk in response.aiter_bytes():
        collected.extend(chunk)
        if len(collected) >= _MAX_ERROR_BODY_BYTES:
            break
    return collected[:_MAX_ERROR_BODY_BYTES].decode("utf-8", errors="replace")
