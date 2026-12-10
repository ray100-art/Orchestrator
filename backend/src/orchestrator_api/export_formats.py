"""Reading chat exports from other apps. Pure parsing: no database, no network.

Exports are untrusted files. Only ``conversations.json`` is read from a zip, its unpacked size is
capped, and every message is cleaned and capped before anything is saved.

The formats are not documented by the providers and can change. They were written from general
knowledge on 2026-12-06 and need checking against real exports (see docs/phase-3-plan.md).
"""

import io
import json
import os
import zipfile
from dataclasses import dataclass, field
from datetime import UTC, datetime
from enum import StrEnum
from typing import Any

# Parsing holds the whole file in memory several times over, so small hosts set a lower limit.
_MAX_IMPORT_MEGABYTES = int(os.environ.get("ORCHESTRATOR_MAX_IMPORT_MEGABYTES", "100"))
MAX_UPLOAD_BYTES = _MAX_IMPORT_MEGABYTES * 1024 * 1024
MAX_UNPACKED_BYTES = 3 * MAX_UPLOAD_BYTES
MAX_IMPORTED_MESSAGE_CHARACTERS = 100_000
MAX_TITLE_CHARACTERS = 200
_CONVERSATIONS_FILE = "conversations.json"


class ExportSource(StrEnum):
    CHATGPT = "chatgpt"
    CLAUDE = "claude"


class ExportErrorCode(StrEnum):
    TOO_LARGE = "export_too_large"
    NOT_AN_EXPORT = "not_an_export"
    DAMAGED = "export_damaged"


class ExportError(Exception):
    """The file can't be imported. Carries a fixed code, never the file's content."""

    def __init__(self, code: ExportErrorCode) -> None:
        super().__init__(code.value)
        self.code = code


@dataclass
class ImportedMessage:
    """One message. ``key`` and ``parent_key`` are the export's own IDs, linking the tree."""

    key: str
    parent_key: str | None
    role: str  # "user" or "assistant"
    text: str
    created_at: datetime | None
    # The model that wrote a reply, when the export says.
    model: str | None = None


@dataclass
class ImportedChat:
    source_id: str
    title: str
    created_at: datetime | None
    updated_at: datetime | None
    messages: list[ImportedMessage] = field(default_factory=list)
    # The message shown last in the other app. The newest leaf when unknown.
    active_key: str | None = None


def read_conversations(body: bytes) -> Any:
    """The parsed ``conversations.json``, from a zip or from the file itself."""
    if len(body) > MAX_UPLOAD_BYTES:
        raise ExportError(ExportErrorCode.TOO_LARGE)
    if body[:4] == b"PK\x03\x04":
        body = _from_zip(body)
    try:
        return json.loads(body.decode("utf-8-sig"))
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise ExportError(ExportErrorCode.NOT_AN_EXPORT) from None


def _from_zip(body: bytes) -> bytes:
    try:
        with zipfile.ZipFile(io.BytesIO(body)) as archive:
            # The file may sit in a folder. The shortest path wins, as the top-level one.
            names = [
                info
                for info in archive.infolist()
                if info.filename.rsplit("/", 1)[-1] == _CONVERSATIONS_FILE and not info.is_dir()
            ]
            if not names:
                raise ExportError(ExportErrorCode.NOT_AN_EXPORT)
            info = min(names, key=lambda item: len(item.filename))
            if info.file_size > MAX_UNPACKED_BYTES:
                raise ExportError(ExportErrorCode.TOO_LARGE)
            with archive.open(info) as handle:
                # The declared size can lie, so stop reading past the limit too.
                data = handle.read(MAX_UNPACKED_BYTES + 1)
            if len(data) > MAX_UNPACKED_BYTES:
                raise ExportError(ExportErrorCode.TOO_LARGE)
            return data
    except (zipfile.BadZipFile, zipfile.LargeZipFile, NotImplementedError, OSError, EOFError):
        raise ExportError(ExportErrorCode.DAMAGED) from None


def parse_export(source: ExportSource, body: bytes) -> list[ImportedChat]:
    data = read_conversations(body)
    if not isinstance(data, list):
        raise ExportError(ExportErrorCode.NOT_AN_EXPORT)
    parse = _parse_chatgpt if source is ExportSource.CHATGPT else _parse_claude
    chats = []
    for item in data:
        if not isinstance(item, dict):
            continue
        chat = parse(item)
        if chat is not None and chat.messages:
            chats.append(chat)
    if data and not chats and not any(isinstance(item, dict) for item in data):
        raise ExportError(ExportErrorCode.NOT_AN_EXPORT)
    return chats


# ----- Cleaning -----


def clean_text(value: object) -> str:
    if not isinstance(value, str):
        return ""
    text = value.replace("\x00", "")
    if len(text) > MAX_IMPORTED_MESSAGE_CHARACTERS:
        text = text[:MAX_IMPORTED_MESSAGE_CHARACTERS] + "\n\n[Cut short when imported]"
    return text


def _title(value: object) -> str:
    title = " ".join(clean_text(value).split())[:MAX_TITLE_CHARACTERS]
    return title or "Imported chat"


def _short_id(value: object) -> str | None:
    if isinstance(value, str | int) and not isinstance(value, bool):
        text = str(value).replace("\x00", "")
        if 0 < len(text) <= 200:
            return text
    return None


def _model_name(value: object) -> str | None:
    """A model name, if it's one the chat API would accept too."""
    if (
        isinstance(value, str)
        and 0 < len(value) <= 200
        and all(c.isalnum() or c in "-._" for c in value)
    ):
        return value
    return None


def _time(value: object) -> datetime | None:
    try:
        if isinstance(value, int | float) and not isinstance(value, bool):
            return datetime.fromtimestamp(float(value), UTC)
        if isinstance(value, str) and value:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            return parsed if parsed.tzinfo else parsed.replace(tzinfo=UTC)
    except (ValueError, OverflowError, OSError):
        return None
    return None


# ----- ChatGPT -----


def _chatgpt_text(message: dict) -> str:
    content = message.get("content")
    if not isinstance(content, dict):
        return ""
    kind = content.get("content_type")
    if kind in ("text", "multimodal_text"):
        parts = content.get("parts")
        if isinstance(parts, list):
            # Images and other files are objects; only the text is kept.
            return clean_text("\n\n".join(part for part in parts if isinstance(part, str)))
    if kind == "code":
        return clean_text(f"```\n{content.get('text') or ''}\n```")
    return ""


def _parse_chatgpt(item: dict) -> ImportedChat | None:
    source_id = _short_id(item.get("conversation_id") or item.get("id"))
    mapping = item.get("mapping")
    if source_id is None or not isinstance(mapping, dict):
        return None
    chat = ImportedChat(
        source_id=source_id,
        title=_title(item.get("title")),
        created_at=_time(item.get("create_time")),
        updated_at=_time(item.get("update_time")),
    )

    # Hidden nodes (system prompts, tools, empty roots) are skipped; their children attach to
    # the nearest kept ancestor, so the tree stays connected.
    kept: dict[str, ImportedMessage] = {}

    def nearest_kept(node_key: object, depth: int = 0) -> str | None:
        while isinstance(node_key, str) and depth < 10_000:
            if node_key in kept:
                return node_key
            node = mapping.get(node_key)
            if not isinstance(node, dict):
                return None
            node_key = node.get("parent")
            depth += 1
        return None

    # Parents before children: walk from the roots.
    order: list[str] = []
    children: dict[str | None, list[str]] = {}
    for key, node in mapping.items():
        if isinstance(node, dict):
            parent = node.get("parent")
            children.setdefault(parent if parent in mapping else None, []).append(key)
    stack = list(reversed(children.get(None, [])))
    seen: set[str] = set()
    while stack:
        key = stack.pop()
        if key in seen:
            continue
        seen.add(key)
        order.append(key)
        stack.extend(reversed(children.get(key, [])))

    for key in order:
        node = mapping[key]
        message = node.get("message")
        if not isinstance(message, dict):
            continue
        author = message.get("author")
        role = author.get("role") if isinstance(author, dict) else None
        metadata = message.get("metadata") if isinstance(message.get("metadata"), dict) else {}
        if role not in ("user", "assistant") or metadata.get(
            "is_visually_hidden_from_conversation"
        ):
            continue
        text = _chatgpt_text(message)
        if not text.strip():
            continue
        kept[key] = ImportedMessage(
            key=key,
            parent_key=nearest_kept(node.get("parent")),
            role=role,
            text=text,
            created_at=_time(message.get("create_time")),
            model=_model_name(metadata.get("model_slug")) if role == "assistant" else None,
        )
    chat.messages = list(kept.values())
    current = item.get("current_node")
    chat.active_key = nearest_kept(current) if isinstance(current, str) else None
    return chat


# ----- Claude -----


def _claude_text(message: dict) -> str:
    content = message.get("content")
    if isinstance(content, list):
        texts = [
            part.get("text")
            for part in content
            if isinstance(part, dict)
            and part.get("type") == "text"
            and isinstance(part.get("text"), str)
        ]
        if texts:
            return clean_text("\n\n".join(texts))
    return clean_text(message.get("text"))


def _parse_claude(item: dict) -> ImportedChat | None:
    source_id = _short_id(item.get("uuid"))
    messages = item.get("chat_messages")
    if source_id is None or not isinstance(messages, list):
        return None
    chat = ImportedChat(
        source_id=source_id,
        title=_title(item.get("name")),
        created_at=_time(item.get("created_at")),
        updated_at=_time(item.get("updated_at")),
    )
    previous: str | None = None
    for index, message in enumerate(messages):
        if not isinstance(message, dict):
            continue
        sender = message.get("sender")
        role = (
            {"human": "user", "assistant": "assistant"}.get(sender)
            if isinstance(sender, str)
            else None
        )
        text = _claude_text(message)
        if role is None or not text.strip():
            continue
        key = _short_id(message.get("uuid")) or f"{source_id}:{index}"
        chat.messages.append(
            ImportedMessage(key, previous, role, text, _time(message.get("created_at")))
        )
        previous = key
    chat.active_key = previous
    return chat
