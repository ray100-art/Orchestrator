"""Teams: a lead agent hands parts of its task to member agents, each in a run of its own."""

# ruff: noqa: F811 (pytest fixtures imported from other test modules)

import threading
import time

from fastapi.testclient import TestClient
from sqlalchemy import text

from test_agents import (
    ScriptedModel,
    Tools,
    add_agent,
    add_server,
    answer,
    calls,
    client,
    make_app,
    model,
    start,
    tools,
    wait_for,
)
from test_chats import code_of, run_sql, sign_in

__all__ = ["client", "model", "tools"]


def team(client: TestClient, headers: dict, **writer: object) -> tuple[dict, dict]:
    member = add_agent(
        client, headers, name="Writer", instructions="Writes short, clear text.", **writer
    )
    lead = add_agent(client, headers, name="Lead", member_ids=[member["id"]])
    return lead, member


def wait_until(check, what: str) -> None:
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.05)
    raise AssertionError(f"Timed out waiting for {what}")


def test_an_agent_can_lead_a_team_of_its_owners_agents(client: TestClient) -> None:
    headers = sign_in(client)
    lead, member = team(client, headers)
    assert lead["member_ids"] == [member["id"]]
    assert member["member_ids"] == []

    own = client.patch(
        f"/v1/agents/{lead['id']}", headers=headers, json={"member_ids": [lead["id"]]}
    )
    assert own.status_code == 422

    other = sign_in(client, "other")
    theirs = add_agent(client, other, name="Theirs")
    response = client.patch(
        f"/v1/agents/{lead['id']}", headers=headers, json={"member_ids": [theirs["id"]]}
    )
    assert response.status_code == 404
    assert code_of(response) == "agent_not_found"

    # Deleting a member takes it out of the team.
    assert client.delete(f"/v1/agents/{member['id']}", headers=headers).status_code == 204
    assert client.get(f"/v1/agents/{lead['id']}", headers=headers).json()["member_ids"] == []


def test_the_lead_asks_a_member_and_uses_its_answer(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client)
    lead, member = team(client, headers)
    model.script = [
        calls(("c1", "ask__Writer", {"task": "Write a line about rain"})),
        answer("Rain taps the glass.", tokens=5),
        answer("Here it is: Rain taps the glass."),
    ]
    run = wait_for(client, headers, start(client, headers, lead["id"])["id"], "done")
    assert run["answer"] == "Here it is: Rain taps the glass."

    step = next(s for s in run["steps"] if s["kind"] == "tool")
    assert step["title"] == "Asked Writer"
    assert step["status"] == "done"
    assert step["result"] == "Rain taps the glass."

    # The member's run is its own, and opens from the lead's step.
    child = client.get(f"/v1/runs/{step['child_run_id']}", headers=headers).json()
    assert child["parent_run_id"] == run["id"]
    assert child["agent_name"] == "Writer"
    assert child["task"] == "Write a line about rain"
    assert child["status"] == "done"
    assert child["answer"] == "Rain taps the glass."
    # Only the lead's run is listed.
    assert [r["id"] for r in client.get("/v1/runs", headers=headers).json()] == [run["id"]]

    lead_request, member_request = model.requests[0], model.requests[1]
    assert [t.name for t in lead_request.tools] == ["ask__Writer"]
    assert "You lead a team" in lead_request.system
    assert "Writes short, clear text." in lead_request.tools[0].description
    assert member_request.tools == ()
    assert "member of a team" in member_request.system
    assert [m.text for m in member_request.messages] == ["Write a line about rain"]

    # Each agent's tokens count against its own budget.
    agents = {a["name"]: a for a in client.get("/v1/agents", headers=headers).json()}
    assert agents["Writer"]["tokens_used_this_month"] == 7
    assert agents["Lead"]["tokens_used_this_month"] == 24
    assert member["id"] == agents["Writer"]["id"]


def test_a_member_gets_no_tools_that_ask_first(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    asks = add_server(client, headers, name="Mail")
    free = add_server(client, headers, name="Maths", ask_first=False)
    lead, _ = team(client, headers, tool_server_ids=[asks["id"], free["id"]])
    model.script = [calls(("c1", "ask__Writer", {"task": "Add things"}))]
    wait_for(client, headers, start(client, headers, lead["id"])["id"], "done")
    member_tools = {t.name for t in model.requests[1].tools}
    assert member_tools == {"Maths__add", "Maths__send_email"}


def test_a_member_out_of_budget_is_reported_to_the_lead(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client)
    lead, member = team(client, headers, monthly_token_budget=5)
    # Uses up the member's budget.
    model.script = [answer("Hi.")]
    wait_for(client, headers, start(client, headers, member["id"])["id"], "done")

    model.script = [
        calls(("c1", "ask__Writer", {"task": "Write"})),
        answer("I wrote it myself."),
    ]
    run = wait_for(client, headers, start(client, headers, lead["id"])["id"], "done")
    step = next(s for s in run["steps"] if s["kind"] == "tool")
    assert step["status"] == "failed"
    assert step["result"] == "Writer couldn't finish: it has used its token budget for this month."
    assert run["answer"] == "I wrote it myself."


def test_a_bad_request_to_a_member_is_reported_to_the_lead(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client)
    lead, _ = team(client, headers)
    model.script = [calls(("c1", "ask__Writer", {"task": "  "})), answer("Fine.")]
    run = wait_for(client, headers, start(client, headers, lead["id"])["id"], "done")
    step = next(s for s in run["steps"] if s["kind"] == "tool")
    assert step["status"] == "failed"
    assert step["child_run_id"] is None
    assert len(model.requests) == 2


def test_stopping_a_members_run_stops_the_team(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    lead, _ = team(client, headers)
    gate = threading.Event()
    model.script = [calls(("c1", "ask__Writer", {"task": "Write"})), gate]
    run = start(client, headers, lead["id"])
    wait_until(lambda: len(model.requests) == 2, "the member to start")
    step = next(
        s
        for s in client.get(f"/v1/runs/{run['id']}", headers=headers).json()["steps"]
        if s["kind"] == "tool"
    )
    child_id = step["child_run_id"]

    response = client.delete(f"/v1/runs/{child_id}", headers=headers)
    assert response.status_code == 409
    assert code_of(response) == "part_of_team_run"

    stopped = client.post(f"/v1/runs/{child_id}/stop", headers=headers).json()
    assert stopped["status"] == "stopped"
    assert client.get(f"/v1/runs/{run['id']}", headers=headers).json()["status"] == "stopped"
    gate.set()

    # Deleting the lead's run deletes its members' runs too.
    assert client.delete(f"/v1/runs/{run['id']}", headers=headers).status_code == 204
    assert client.get(f"/v1/runs/{child_id}", headers=headers).status_code == 404


def test_a_team_carries_on_after_a_restart(
    test_database_url: str, model: ScriptedModel, tools: Tools
) -> None:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    gate = threading.Event()
    with TestClient(make_app(test_database_url, model, tools)) as first:
        headers = sign_in(first)
        lead, _ = team(first, headers)
        model.script = [calls(("c1", "ask__Writer", {"task": "Write"})), gate]
        run = start(first, headers, lead["id"])
        wait_until(lambda: len(model.requests) == 2, "the member to start")
    # The server stopped while the member worked. Both runs are still marked as working.
    statuses = run_sql(test_database_url, text("SELECT status FROM runs"), read=True)
    assert [row[0] for row in statuses] == ["running", "running"]

    later = ScriptedModel()
    later.script = [answer("Member's line."), answer("Lead's answer.")]
    with TestClient(make_app(test_database_url, later, tools)) as second:
        headers = sign_in(second, key=False)
        run = wait_for(second, headers, run["id"], "done")
    assert run["answer"] == "Lead's answer."
    # The same member run carried on, instead of a new one starting.
    count = run_sql(test_database_url, text("SELECT count(*) FROM runs"), read=True)
    assert count[0][0] == 2
    assert "member of a team" in later.requests[0].system
    assert later.requests[1].messages[-1].text == "Member's line."
