"""Reading ChatGPT and Claude exports. The samples follow the formats as currently understood."""

import io
import json
import zipfile

import pytest

from orchestrator_api import export_formats
from orchestrator_api.export_formats import (
    MAX_IMPORTED_MESSAGE_CHARACTERS,
    ExportError,
    ExportErrorCode,
    ExportSource,
    parse_export,
)


def chatgpt_node(key, parent, children, role=None, text=None, hidden=False, model=None, when=None):
    message = None
    if role is not None:
        metadata = {"is_visually_hidden_from_conversation": True} if hidden else {}
        if model:
            metadata["model_slug"] = model
        message = {
            "id": key,
            "author": {"role": role},
            "create_time": when,
            "content": {"content_type": "text", "parts": [text]},
            "metadata": metadata,
        }
    return {"id": key, "parent": parent, "children": children, "message": message}


def chatgpt_export() -> list:
    """One chat whose second answer was regenerated: root, system, question, two answers."""
    mapping = {
        "root": chatgpt_node("root", None, ["sys"]),
        "sys": chatgpt_node("sys", "root", ["q1"], "system", "You are helpful", hidden=True),
        "q1": chatgpt_node("q1", "sys", ["a1", "a2"], "user", "Best soil for tomatoes?", when=100),
        "a1": chatgpt_node("a1", "q1", [], "assistant", "Loamy soil.", model="gpt-4o", when=101),
        "a2": chatgpt_node("a2", "q1", ["tool"], "assistant", "Well-drained loam.", when=102),
        "tool": chatgpt_node("tool", "a2", ["q2"], "tool", "search results"),
        "q2": chatgpt_node("q2", "tool", [], "user", "And pH?", when=103),
    }
    return [
        {
            "title": "Tomato  soil",
            "create_time": 100.5,
            "update_time": 200.0,
            "mapping": mapping,
            "current_node": "q2",
            "conversation_id": "conv-1",
        },
        # Nothing but a system message: skipped.
        {
            "title": "Empty",
            "conversation_id": "conv-2",
            "mapping": {"r": chatgpt_node("r", None, [], "system", "x")},
        },
    ]


def claude_export() -> list:
    return [
        {
            "uuid": "c-1",
            "name": "",
            "created_at": "2026-05-01T10:00:00.000000Z",
            "updated_at": "2026-05-01T11:00:00Z",
            "chat_messages": [
                {
                    "uuid": "m1",
                    "sender": "human",
                    "text": "Hello",
                    "created_at": "2026-05-01T10:00:00Z",
                },
                {
                    "uuid": "m2",
                    "sender": "assistant",
                    "text": "ignored when content has text",
                    "content": [{"type": "text", "text": "Hi there"}, {"type": "tool_use"}],
                    "created_at": "2026-05-01T10:00:01Z",
                },
            ],
        }
    ]


def zipped(data: object, name: str = "conversations.json") -> bytes:
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("chat.html", "<html></html>")
        archive.writestr(name, json.dumps(data))
    return buffer.getvalue()


def test_chatgpt_keeps_versions_and_skips_hidden_messages() -> None:
    [chat] = parse_export(ExportSource.CHATGPT, zipped(chatgpt_export()))
    assert chat.source_id == "conv-1"
    assert chat.title == "Tomato soil"
    by_key = {message.key: message for message in chat.messages}
    assert list(by_key) == ["q1", "a1", "a2", "q2"]
    # The question's parent was a hidden system message, so it becomes the first message.
    assert by_key["q1"].parent_key is None
    assert by_key["a1"].parent_key == by_key["a2"].parent_key == "q1"
    # The tool message is skipped, and the next question attaches to the answer before it.
    assert by_key["q2"].parent_key == "a2"
    assert by_key["a1"].model == "gpt-4o"
    assert by_key["a2"].model is None
    assert chat.active_key == "q2"
    assert chat.created_at is not None and chat.created_at.year == 1970


def test_claude_reads_text_parts_in_order() -> None:
    [chat] = parse_export(ExportSource.CLAUDE, json.dumps(claude_export()).encode())
    assert chat.title == "Imported chat"
    assert [(m.role, m.text, m.parent_key) for m in chat.messages] == [
        ("user", "Hello", None),
        ("assistant", "Hi there", "m1"),
    ]
    assert chat.active_key == "m2"
    assert chat.updated_at.hour == 11


def test_the_file_can_sit_in_a_folder_inside_the_zip() -> None:
    body = zipped(claude_export(), "export-2026/conversations.json")
    assert len(parse_export(ExportSource.CLAUDE, body)) == 1


def test_text_is_cleaned_and_capped() -> None:
    export = claude_export()
    export[0]["chat_messages"][0]["text"] = "a\x00b" + "x" * MAX_IMPORTED_MESSAGE_CHARACTERS
    export[0]["chat_messages"][1]["content"] = []
    [chat] = parse_export(ExportSource.CLAUDE, json.dumps(export).encode())
    first = chat.messages[0].text
    assert first.startswith("abx")
    assert first.endswith("[Cut short when imported]")
    # With no text parts, the plain text is used.
    assert chat.messages[1].text == "ignored when content has text"


@pytest.mark.parametrize(
    ("body", "code"),
    [
        (b"not json", ExportErrorCode.NOT_AN_EXPORT),
        (b'{"not": "a list"}', ExportErrorCode.NOT_AN_EXPORT),
        (b"PK\x03\x04 broken zip", ExportErrorCode.DAMAGED),
        (b"[1, 2, 3]", ExportErrorCode.NOT_AN_EXPORT),
    ],
)
def test_files_that_arent_exports_are_refused(body: bytes, code: ExportErrorCode) -> None:
    with pytest.raises(ExportError) as raised:
        parse_export(ExportSource.CHATGPT, body)
    assert raised.value.code is code


def test_a_zip_without_conversations_is_refused() -> None:
    with pytest.raises(ExportError) as raised:
        parse_export(ExportSource.CHATGPT, zipped([], "other.json"))
    assert raised.value.code is ExportErrorCode.NOT_AN_EXPORT


def test_large_uploads_and_zip_bombs_are_refused(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(export_formats, "MAX_UPLOAD_BYTES", 10)
    with pytest.raises(ExportError) as raised:
        parse_export(ExportSource.CHATGPT, b"[" + b" " * 20 + b"]")
    assert raised.value.code is ExportErrorCode.TOO_LARGE

    monkeypatch.setattr(export_formats, "MAX_UPLOAD_BYTES", 10**9)
    monkeypatch.setattr(export_formats, "MAX_UNPACKED_BYTES", 1000)
    # Compresses to far less than it unpacks to.
    with pytest.raises(ExportError) as raised:
        parse_export(ExportSource.CHATGPT, zipped([" " * 5000]))
    assert raised.value.code is ExportErrorCode.TOO_LARGE


def test_malformed_entries_are_skipped() -> None:
    export = chatgpt_export()
    export.append({"conversation_id": "x" * 500, "mapping": {}})
    export.append({"conversation_id": "conv-3", "mapping": "not a dict"})
    export.append("not a chat")
    chats = parse_export(ExportSource.CHATGPT, json.dumps(export).encode())
    assert [chat.source_id for chat in chats] == ["conv-1"]


def test_a_cycle_in_the_tree_doesnt_hang() -> None:
    mapping = {
        "a": chatgpt_node("a", "b", ["b"], "user", "one"),
        "b": chatgpt_node("b", "a", ["a"], "assistant", "two"),
    }
    export = [{"conversation_id": "loop", "mapping": mapping, "current_node": "a"}]
    # Neither node is reachable from a root, so there's nothing to import.
    assert parse_export(ExportSource.CHATGPT, json.dumps(export).encode()) == []
