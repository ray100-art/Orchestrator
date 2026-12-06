"""Importing exports and searching chats, against a real database."""

# The fixtures come from test_chats, and pytest passes them in by name.
# ruff: noqa: F811

import json

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select, text

from orchestrator_api import imports
from orchestrator_api.models import Chat, Message
from test_chats import (  # noqa: F401  (fixtures are found by name)
    ScriptedProvider,
    client,
    events,
    new_chat,
    path,
    provider,
    run_sql,
    send,
    sign_in,
)
from test_export_formats import chatgpt_export, claude_export, zipped


def import_file(client: TestClient, headers: dict, source: str, body: bytes):
    return client.post(f"/v1/imports?source={source}", headers=headers, content=body)


def test_imports_a_chatgpt_export_with_its_versions(client: TestClient) -> None:
    headers = sign_in(client)
    response = import_file(client, headers, "chatgpt", zipped(chatgpt_export()))
    assert response.status_code == 200, response.text
    assert response.json() == {"chats_added": 1, "chats_skipped": 0, "messages_added": 4}

    [chat] = client.get("/v1/chats?origin=imported", headers=headers).json()["chats"]
    assert chat["imported_from"] == "chatgpt"
    assert chat["title"] == "Tomato soil"
    assert chat["provider"] == "openai"
    assert client.get("/v1/chats?origin=here", headers=headers).json()["chats"] == []

    shown = path(client, headers, chat["id"])
    assert [m["content"] for m in shown] == [
        "Best soil for tomatoes?",
        "Well-drained loam.",
        "And pH?",
    ]
    # The regenerated answer is the second of two versions, as ChatGPT showed it.
    assert (shown[1]["version"], shown[1]["version_count"]) == (2, 2)
    older = client.put(
        f"/v1/chats/{chat['id']}/active/{shown[1]['sibling_ids'][0]}", headers=headers
    )
    assert [m["content"] for m in older.json()] == ["Best soil for tomatoes?", "Loamy soil."]
    assert older.json()[1]["model"] == "gpt-4o"


def test_importing_again_adds_only_new_chats(client: TestClient) -> None:
    headers = sign_in(client)
    import_file(client, headers, "claude", json.dumps(claude_export()).encode())
    export = claude_export()
    export.append(dict(export[0], uuid="c-2", name="Second"))
    again = import_file(client, headers, "claude", json.dumps(export).encode()).json()
    assert again == {"chats_added": 1, "chats_skipped": 1, "messages_added": 2}
    titles = [c["title"] for c in client.get("/v1/chats", headers=headers).json()["chats"]]
    assert sorted(titles) == ["Imported chat", "Second"]


def test_an_imported_chat_can_be_continued(client: TestClient, provider: ScriptedProvider) -> None:
    headers = sign_in(client)
    import_file(client, headers, "claude", json.dumps(claude_export()).encode())
    [chat] = client.get("/v1/chats", headers=headers).json()["chats"]
    assert events(send(client, headers, chat["id"], "Go on"))[-1][0] == "done"
    # The provider sees the imported conversation first.
    assert [turn.text for turn in provider.calls[-1][2].turns] == ["Hello", "Hi there", "Go on"]


def test_bad_files_get_clear_codes(client: TestClient) -> None:
    headers = sign_in(client)
    for body, status_code, code in (
        (b"not an export", 422, "not_an_export"),
        (b"PK\x03\x04 broken", 422, "export_damaged"),
    ):
        response = import_file(client, headers, "chatgpt", body)
        assert response.status_code == status_code
        assert response.json()["detail"]["code"] == code
    assert import_file(client, headers, "gemini", b"[]").status_code == 422
    assert client.get("/v1/chats", headers=headers).json()["chats"] == []


def test_an_upload_over_the_limit_is_refused_while_reading(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    headers = sign_in(client)
    monkeypatch.setattr(imports, "MAX_UPLOAD_BYTES", 100)
    response = import_file(client, headers, "chatgpt", b"[" + b" " * 200 + b"]")
    assert response.status_code == 413
    assert response.json()["detail"]["code"] == "export_too_large"


def test_imports_are_rate_limited(client: TestClient) -> None:
    headers = sign_in(client)
    codes = [import_file(client, headers, "claude", b"[]").status_code for _ in range(11)]
    assert codes[:10] == [200] * 10
    assert codes[10] == 429


def test_imported_text_stays_out_of_logs(client: TestClient, caplog) -> None:
    headers = sign_in(client)
    export = claude_export()
    export[0]["chat_messages"][0]["text"] = "MARKER-imported-secret"
    with caplog.at_level("DEBUG"):
        import_file(client, headers, "claude", json.dumps(export).encode())
        client.get("/v1/search?q=MARKER", headers=headers)
    assert "MARKER-imported-secret" not in caplog.text


def test_search_finds_titles_and_messages_by_prefix(client: TestClient) -> None:
    headers = sign_in(client)
    import_file(client, headers, "chatgpt", zipped(chatgpt_export()))
    garden = new_chat(client, headers, title="Garden plans")
    events(send(client, headers, garden["id"], "Which tomatoes grow fastest?"))

    hits = client.get("/v1/search?q=TOMAT", headers=headers).json()["hits"]
    assert len(hits) == 2
    # Title matches come first.
    assert hits[0]["title"] == "Tomato soil"
    assert hits[0]["title_highlights"] == [[0, 6]]
    message_hit = hits[1]
    assert message_hit["chat_id"] == garden["id"]
    assert message_hit["role"] == "user"
    snippet = message_hit["snippet"]
    start, end = snippet["highlights"][0]
    assert snippet["text"][start:end] == "tomatoes"

    # Every word must match.
    assert client.get("/v1/search?q=tomatoes+volcano", headers=headers).json()["hits"] == []
    # Only letters and digits are searched, so symbols can't break the query.
    for odd in ["&|!:*()'", "", "   "]:
        response = client.get("/v1/search", params={"q": odd}, headers=headers)
        assert response.status_code == 200
        assert response.json()["hits"] == []
    weird = client.get("/v1/search", params={"q": "tomat:* | !soil"}, headers=headers)
    assert weird.status_code == 200


def test_people_only_search_and_import_their_own_chats(client: TestClient) -> None:
    owner = sign_in(client)
    import_file(client, owner, "chatgpt", zipped(chatgpt_export()))
    stranger = sign_in(client, "stranger")
    assert client.get("/v1/search?q=tomato", headers=stranger).json()["hits"] == []
    # The same export imports separately for someone else.
    assert (
        import_file(client, stranger, "chatgpt", zipped(chatgpt_export())).json()["chats_added"]
        == 1
    )
    assert len(client.get("/v1/search?q=tomato", headers=owner).json()["hits"]) == 1
    assert client.post("/v1/imports?source=chatgpt", content=b"[]").status_code == 401
    assert client.get("/v1/search?q=x").status_code == 401


def test_deleting_the_account_deletes_imported_chats(
    client: TestClient, test_database_url: str
) -> None:
    # The deletion endpoint itself is tested in test_account_deletion.py. This checks that
    # removing the person's row takes their imported chats and messages with it.
    headers = sign_in(client, "leaver")
    import_file(client, headers, "chatgpt", zipped(chatgpt_export()))
    run_sql(test_database_url, text("DELETE FROM users WHERE email = 'leaver@example.com'"))
    counts = run_sql(
        test_database_url,
        select(
            select(func.count()).select_from(Chat).scalar_subquery(),
            select(func.count()).select_from(Message).scalar_subquery(),
        ),
        read=True,
    )
    assert counts == [(0, 0)]


def test_the_search_index_is_used_for_messages(client: TestClient, test_database_url: str) -> None:
    rows = run_sql(
        test_database_url,
        text("SELECT indexdef FROM pg_indexes WHERE indexname = 'ix_messages_content_search'"),
        read=True,
    )
    assert "gin" in rows[0][0].lower()
