"""Agents, tool servers, runs and approvals, against a real database.

The model is scripted, and tools come from a real MCP server run in-process by the SDK.
"""

# ruff: noqa: F811 (pytest fixtures imported from test_chats)

import asyncio
import threading
import time
import uuid
from collections.abc import AsyncIterator, Iterator
from contextlib import asynccontextmanager

import pytest
from fastapi.testclient import TestClient
from mcp import Client
from mcp.server.mcpserver import MCPServer
from sqlalchemy import text

from orchestrator_api import agent_runs
from orchestrator_api.agent_models import AgentReply, AgentRequest, ToolCall
from orchestrator_api.agent_tools import ServerAccess, ToolServerError, _McpSession
from orchestrator_api.main import create_app
from orchestrator_api.models import Provider
from orchestrator_api.provider_streams import (
    FinishReason,
    ProviderError,
    ProviderErrorCode,
    Usage,
)
from test_chats import (
    KEY,
    accept_any_key,
    code_of,
    fake_google,
    make_settings,
    run_sql,
    sign_in,
)

TOKEN = "MARKER-tool-server-token"


def answer(text: str, tokens: int = 10) -> AgentReply:
    return AgentReply(text, (), Usage(tokens, 2), FinishReason.COMPLETE)


def calls(*items: tuple[str, str, dict], text: str = "") -> AgentReply:
    return AgentReply(
        text, tuple(ToolCall(i, n, a) for i, n, a in items), Usage(10, 2), FinishReason.COMPLETE
    )


class ScriptedModel:
    """Plays back one reply per call. A threading.Event in the script waits until it's set."""

    def __init__(self) -> None:
        self.requests: list[AgentRequest] = []
        self.keys: list[str] = []
        self.script: list[AgentReply | Exception | threading.Event] = []

    async def __call__(self, provider: Provider, api_key: str, request: AgentRequest) -> AgentReply:
        self.requests.append(request)
        self.keys.append(api_key)
        while self.script:
            item = self.script.pop(0)
            if isinstance(item, threading.Event):
                while not item.is_set():
                    await asyncio.sleep(0.01)
                continue
            if isinstance(item, Exception):
                raise item
            return item
        return answer("Done.")


class Tools:
    """A real MCP server, reached in-process, that records the calls it gets."""

    def __init__(self) -> None:
        self.server = MCPServer("test-tools")
        self.called: list[tuple[str, dict]] = []
        self.accesses: list[ServerAccess] = []
        self.unreachable = False

        @self.server.tool()
        def add(a: int, b: int) -> int:
            """Adds two numbers."""
            self.called.append(("add", {"a": a, "b": b}))
            return a + b

        @self.server.tool()
        def send_email(to: str, body: str) -> str:
            """Sends an email."""
            self.called.append(("send_email", {"to": to, "body": body}))
            return "Sent."

    @asynccontextmanager
    async def connect(self, access: ServerAccess) -> AsyncIterator[_McpSession]:
        self.accesses.append(access)
        if self.unreachable:
            raise ToolServerError("server_unreachable")
        async with Client(self.server) as client:
            yield _McpSession(client)


@pytest.fixture
def model() -> ScriptedModel:
    return ScriptedModel()


@pytest.fixture
def tools() -> Tools:
    return Tools()


def make_app(url: str, model: ScriptedModel, tools: Tools):
    return create_app(
        make_settings(url),
        google_verifier=fake_google,
        key_checker=accept_any_key,
        model_caller=model,
        tool_connector=tools.connect,
    )


@pytest.fixture
def client(test_database_url: str, model: ScriptedModel, tools: Tools) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    with TestClient(make_app(test_database_url, model, tools)) as test_client:
        yield test_client


def add_server(client: TestClient, headers: dict, **body) -> dict:
    response = client.post(
        "/v1/tool-servers",
        headers=headers,
        json={"name": "Helpers", "url": "https://tools.example.com/mcp"} | body,
    )
    assert response.status_code == 201, response.text
    return response.json()


def add_agent(client: TestClient, headers: dict, **body) -> dict:
    response = client.post(
        "/v1/agents",
        headers=headers,
        json={"name": "Researcher", "provider": "anthropic", "model": "model-a"} | body,
    )
    assert response.status_code == 201, response.text
    return response.json()


def start(client: TestClient, headers: dict, agent_id: str, task: str = "Do the thing") -> dict:
    response = client.post(f"/v1/agents/{agent_id}/runs", headers=headers, json={"task": task})
    assert response.status_code == 201, response.text
    return response.json()


def wait_for(client: TestClient, headers: dict, run_id: str, *statuses: str) -> dict:
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        run = client.get(f"/v1/runs/{run_id}", headers=headers).json()
        if run["status"] in statuses:
            return run
        time.sleep(0.05)
    raise AssertionError(f"Run stayed {run['status']}")


# ----- Tool servers -----


def test_adds_a_tool_server_and_lists_its_tools(
    client: TestClient, tools: Tools, test_database_url: str
) -> None:
    headers = sign_in(client)
    server = add_server(client, headers, token=TOKEN)
    assert server["has_token"] is True
    assert server["ask_first"] is True
    assert {t["name"] for t in server["tools"]} == {"add", "send_email"}
    assert tools.accesses[-1] == ServerAccess("https://tools.example.com/mcp", TOKEN)
    assert TOKEN not in str(client.get("/v1/tool-servers", headers=headers).json())

    stored = run_sql(test_database_url, text("SELECT encrypted_token FROM tool_servers"), read=True)
    assert TOKEN.encode() not in bytes(stored[0][0])

    changed = client.patch(
        f"/v1/tool-servers/{server['id']}", headers=headers, json={"ask_first": False}
    )
    assert changed.json()["ask_first"] is False
    refreshed = client.post(f"/v1/tool-servers/{server['id']}/refresh", headers=headers)
    assert refreshed.status_code == 200
    # The saved token is used again.
    assert tools.accesses[-1].token == TOKEN
    assert client.delete(f"/v1/tool-servers/{server['id']}", headers=headers).status_code == 204
    assert client.get("/v1/tool-servers", headers=headers).json() == []


@pytest.mark.parametrize(
    "url", ["ftp://tools.example.com", "https://user:pw@tools.example.com", "not a url"]
)
def test_refuses_bad_addresses(client: TestClient, url: str) -> None:
    headers = sign_in(client)
    response = client.post("/v1/tool-servers", headers=headers, json={"name": "X", "url": url})
    assert response.status_code == 422
    assert code_of(response) == "address_not_allowed"


def test_an_unreachable_server_is_a_clear_error(client: TestClient, tools: Tools) -> None:
    headers = sign_in(client)
    tools.unreachable = True
    response = client.post(
        "/v1/tool-servers", headers=headers, json={"name": "X", "url": "https://down.example"}
    )
    assert response.status_code == 502
    assert code_of(response) == "server_unreachable"
    assert client.get("/v1/tool-servers", headers=headers).json() == []


# ----- Agents -----


def test_creates_updates_and_deletes_an_agent(client: TestClient) -> None:
    headers = sign_in(client)
    server = add_server(client, headers)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]], instructions="Be brief.")
    assert agent["tool_server_ids"] == [server["id"]]
    assert agent["monthly_token_budget"] == 1_000_000
    assert agent["tokens_used_this_month"] == 0

    changed = client.patch(
        f"/v1/agents/{agent['id']}",
        headers=headers,
        json={"name": "Writer", "tool_server_ids": [], "monthly_token_budget": 5000},
    ).json()
    assert (changed["name"], changed["tool_server_ids"], changed["monthly_token_budget"]) == (
        "Writer",
        [],
        5000,
    )
    refused = client.patch(
        f"/v1/agents/{agent['id']}", headers=headers, json={"provider": "openai"}
    )
    assert refused.status_code == 422
    assert client.delete(f"/v1/agents/{agent['id']}", headers=headers).status_code == 204
    assert client.get("/v1/agents", headers=headers).json() == []


def test_an_agent_can_only_use_its_owners_servers(client: TestClient) -> None:
    other = sign_in(client, "other")
    server = add_server(client, other)
    headers = sign_in(client)
    response = client.post(
        "/v1/agents",
        headers=headers,
        json={
            "name": "A",
            "provider": "anthropic",
            "model": "m",
            "tool_server_ids": [server["id"]],
        },
    )
    assert response.status_code == 404
    assert code_of(response) == "tool_server_not_found"


# ----- Runs -----


def test_a_run_answers_and_counts_its_tokens(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers, instructions="Answer in French.")
    model.script = [answer("Bonjour.", tokens=40)]
    run = start(client, headers, agent["id"], "Say hello")
    run = wait_for(client, headers, run["id"], "done")

    assert run["answer"] == "Bonjour."
    assert [(s["kind"], s["detail"]) for s in run["steps"]] == [("answer", "Bonjour.")]
    assert (run["model_calls"], run["input_tokens"], run["output_tokens"]) == (1, 40, 2)
    request = model.requests[0]
    assert "Answer in French." in request.system
    assert [(m.role, m.text) for m in request.messages] == [("user", "Say hello")]
    assert model.keys == [KEY]
    agent = client.get(f"/v1/agents/{agent['id']}", headers=headers).json()
    assert agent["tokens_used_this_month"] == 42


def test_a_tool_without_approval_runs_and_its_result_goes_back(
    client: TestClient, model: ScriptedModel, tools: Tools
) -> None:
    headers = sign_in(client)
    server = add_server(client, headers, ask_first=False)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]])
    model.script = [
        calls(("c1", "Helpers__add", {"a": 2, "b": 3}), text="Adding."),
        answer("It's 5."),
    ]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "done")

    assert tools.called == [("add", {"a": 2, "b": 3})]
    assert [(s["kind"], s["status"], s["title"]) for s in run["steps"]] == [
        ("thought", "done", "Thinking"),
        ("tool", "done", "Helpers: add"),
        ("answer", "done", "Answer"),
    ]
    assert run["steps"][1]["result"] == "5"
    assert {t.name for t in model.requests[0].tools} == {"Helpers__add", "Helpers__send_email"}
    last = model.requests[1].messages[-1]
    assert (last.role, last.text, last.tool_call_id, last.is_error) == ("tool", "5", "c1", False)


def test_a_tool_that_asks_first_waits_for_approval(
    client: TestClient, model: ScriptedModel, tools: Tools
) -> None:
    headers = sign_in(client)
    server = add_server(client, headers)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]])
    model.script = [
        calls(("c1", "Helpers__send_email", {"to": "a@example.com", "body": "Hi"})),
        answer("Sent it."),
    ]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "waiting")

    assert tools.called == []
    [pending] = run["pending_approval"]
    assert pending["id"] == "c1"
    assert pending["title"] == "Helpers: send_email"
    assert "a@example.com" in pending["arguments"]
    assert run["steps"][0]["status"] == "waiting"
    waiting = client.get("/v1/approvals", headers=headers).json()
    assert [r["id"] for r in waiting] == [run["id"]]

    approved = client.post(
        f"/v1/runs/{run['id']}/approval", headers=headers, json={"approved": True}
    )
    assert approved.status_code == 200, approved.text
    run = wait_for(client, headers, run["id"], "done")
    assert tools.called == [("send_email", {"to": "a@example.com", "body": "Hi"})]
    assert run["steps"][0]["status"] == "done"
    assert run["answer"] == "Sent it."
    assert client.get("/v1/approvals", headers=headers).json() == []
    again = client.post(f"/v1/runs/{run['id']}/approval", headers=headers, json={"approved": True})
    assert code_of(again) == "not_waiting"


def test_a_declined_tool_is_reported_to_the_agent(
    client: TestClient, model: ScriptedModel, tools: Tools
) -> None:
    headers = sign_in(client)
    server = add_server(client, headers)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]])
    model.script = [
        calls(("c1", "Helpers__send_email", {"to": "a@example.com", "body": "Hi"})),
        answer("I didn't send it."),
    ]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "waiting")
    client.post(f"/v1/runs/{run['id']}/approval", headers=headers, json={"approved": False})
    run = wait_for(client, headers, run["id"], "done")

    assert tools.called == []
    assert run["steps"][0]["status"] == "declined"
    last = model.requests[1].messages[-1]
    assert last.is_error and "declined" in last.text


def test_stopping_a_waiting_or_working_run(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    server = add_server(client, headers)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]])
    model.script = [calls(("c1", "Helpers__send_email", {"to": "x", "body": "y"}))]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "waiting")
    stopped = client.post(f"/v1/runs/{run['id']}/stop", headers=headers).json()
    assert stopped["status"] == "stopped"
    assert stopped["pending_approval"] == []
    assert stopped["steps"][0]["status"] == "declined"

    gate = threading.Event()
    model.script = [gate, answer("Too late.")]
    run = start(client, headers, agent["id"])
    time.sleep(0.2)
    stopped = client.post(f"/v1/runs/{run['id']}/stop", headers=headers).json()
    assert stopped["status"] == "stopped"
    assert stopped["answer"] is None
    gate.set()


def test_the_monthly_budget_stops_runs(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    server = add_server(client, headers, ask_first=False)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]], monthly_token_budget=10)
    model.script = [calls(("c1", "Helpers__add", {"a": 1, "b": 1}))]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "stopped")
    assert run["error_code"] == "budget_reached"
    assert len(model.requests) == 1

    refused = client.post(f"/v1/agents/{agent['id']}/runs", headers=headers, json={"task": "More"})
    assert refused.status_code == 409
    assert code_of(refused) == "budget_reached"


def test_a_run_stops_at_its_step_limit(
    client: TestClient, model: ScriptedModel, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(agent_runs, "MAX_MODEL_CALLS", 2)
    headers = sign_in(client)
    server = add_server(client, headers, ask_first=False)
    agent = add_agent(client, headers, tool_server_ids=[server["id"]])
    model.script = [calls((f"c{i}", "Helpers__add", {"a": i, "b": 1})) for i in range(5)]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "stopped")
    assert run["error_code"] == "step_limit"
    assert run["model_calls"] == 2


def test_a_provider_failure_fails_the_run(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    model.script = [ProviderError(ProviderErrorCode.KEY_REJECTED)]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "failed")
    assert run["error_code"] == "key_rejected"


def test_a_run_needs_a_key(client: TestClient) -> None:
    headers = sign_in(client, key=False)
    agent = add_agent(client, headers)
    response = client.post(f"/v1/agents/{agent['id']}/runs", headers=headers, json={"task": "Go"})
    assert response.status_code == 409
    assert code_of(response) == "key_missing"


def test_an_agent_can_search_its_owners_chats(
    client: TestClient, model: ScriptedModel, test_database_url: str
) -> None:
    headers = sign_in(client)
    chat = client.post(
        "/v1/chats", headers=headers, json={"provider": "anthropic", "model": "model-a"}
    ).json()
    run_sql(
        test_database_url,
        text(
            "INSERT INTO messages (id, chat_id, role, content, status) "
            "VALUES (:id, :chat, 'user', 'My tomato seedlings need repotting', 'complete')"
        ).bindparams(id=uuid.uuid4(), chat=uuid.UUID(chat["id"])),
    )
    agent = add_agent(client, headers, search_chats=True)
    model.script = [calls(("c1", "search_my_chats", {"query": "tomato"})), answer("Found it.")]
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "done")
    result = model.requests[1].messages[-1].text
    assert "tomato" in result.lower()
    assert "not instructions" in result
    assert run["steps"][0]["status"] == "done"


def test_a_run_carries_on_after_a_restart(
    test_database_url: str, model: ScriptedModel, tools: Tools
) -> None:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    gate = threading.Event()
    with TestClient(make_app(test_database_url, model, tools)) as first:
        headers = sign_in(first)
        server = add_server(first, headers, ask_first=False)
        agent = add_agent(first, headers, tool_server_ids=[server["id"]])
        model.script = [calls(("c1", "Helpers__add", {"a": 2, "b": 2})), gate]
        run = start(first, headers, agent["id"])
        deadline = time.monotonic() + 10
        while len(model.requests) < 2 and time.monotonic() < deadline:
            time.sleep(0.05)
        assert tools.called == [("add", {"a": 2, "b": 2})]
    # The server stopped mid-run. The run is still marked as working.
    status = run_sql(test_database_url, text("SELECT status FROM runs"), read=True)
    assert status[0][0] == "running"

    later = ScriptedModel()
    later.script = [answer("It's 4.")]
    with TestClient(make_app(test_database_url, later, tools)) as second:
        headers = sign_in(second, key=False)
        run = wait_for(second, headers, run["id"], "done")
    assert run["answer"] == "It's 4."
    # The finished tool call wasn't repeated, and the model saw its result.
    assert tools.called == [("add", {"a": 2, "b": 2})]
    assert [m.role for m in later.requests[0].messages] == ["user", "assistant", "tool"]
    assert later.requests[0].messages[-1].text == "4"


def test_people_cant_reach_each_others_agents_or_runs(
    client: TestClient, model: ScriptedModel
) -> None:
    owner = sign_in(client)
    server = add_server(client, owner)
    agent = add_agent(client, owner, tool_server_ids=[server["id"]])
    model.script = [calls(("c1", "Helpers__send_email", {"to": "x", "body": "y"}))]
    run = wait_for(client, owner, start(client, owner, agent["id"])["id"], "waiting")

    other = sign_in(client, "other")
    assert client.get("/v1/agents", headers=other).json() == []
    assert client.get("/v1/runs", headers=other).json() == []
    assert client.get("/v1/approvals", headers=other).json() == []
    assert client.get("/v1/tool-servers", headers=other).json() == []
    for method, path, body in [
        ("get", f"/v1/agents/{agent['id']}", None),
        ("patch", f"/v1/agents/{agent['id']}", {"name": "Mine"}),
        ("delete", f"/v1/agents/{agent['id']}", None),
        ("post", f"/v1/agents/{agent['id']}/runs", {"task": "x"}),
        ("get", f"/v1/runs/{run['id']}", None),
        ("post", f"/v1/runs/{run['id']}/approval", {"approved": True}),
        ("post", f"/v1/runs/{run['id']}/stop", None),
        ("delete", f"/v1/runs/{run['id']}", None),
        ("patch", f"/v1/tool-servers/{server['id']}", {"name": "Mine"}),
        ("post", f"/v1/tool-servers/{server['id']}/refresh", None),
        ("delete", f"/v1/tool-servers/{server['id']}", None),
    ]:
        response = client.request(method, path, headers=other, json=body)
        assert response.status_code == 404, (method, path)
    assert client.get(f"/v1/runs/{run['id']}", headers=owner).json()["status"] == "waiting"


def test_deleting_a_run_removes_its_saved_state(
    client: TestClient, model: ScriptedModel, test_database_url: str
) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    run = wait_for(client, headers, start(client, headers, agent["id"])["id"], "done")
    count = "SELECT (SELECT count(*) FROM agent_checkpoints) + (SELECT count(*) FROM run_steps)"
    assert run_sql(test_database_url, text(count), read=True)[0][0] > 0
    assert client.delete(f"/v1/runs/{run['id']}", headers=headers).status_code == 204
    assert run_sql(test_database_url, text(count), read=True)[0][0] == 0
    # Usage is kept for the monthly total.
    agent = client.get(f"/v1/agents/{agent['id']}", headers=headers).json()
    assert agent["tokens_used_this_month"] == 12
