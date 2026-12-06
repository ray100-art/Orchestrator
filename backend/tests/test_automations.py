"""Automations: agents doing a task on a schedule or when a webhook is called."""

# ruff: noqa: F811 (pytest fixtures imported from other test modules)

import threading
import time
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import text

from orchestrator_api.automations import next_time, webhook_task
from orchestrator_api.main import create_app
from test_agents import ScriptedModel, Tools, add_agent, answer, model, tools, wait_for
from test_chats import accept_any_key, code_of, fake_google, make_settings, run_sql, sign_in

__all__ = ["model", "tools"]

MONDAY = 1
WEDNESDAY = 1 << 2


@pytest.fixture
def client(test_database_url: str, model: ScriptedModel, tools: Tools) -> Iterator[TestClient]:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))
    app = create_app(
        make_settings(test_database_url),
        google_verifier=fake_google,
        key_checker=accept_any_key,
        model_caller=model,
        tool_connector=tools.connect,
        # Tests check schedules themselves, at the moment they choose.
        check_schedules=False,
    )
    with TestClient(app) as test_client:
        yield test_client


def check_schedules(client: TestClient) -> int:
    state = client.app.state
    return client.portal.call(state.automation_scheduler.check, state)


def make_due(url: str, automation_id: str) -> None:
    statement = text(
        "UPDATE automations SET next_run_at = now() - interval '1 minute'"
        " WHERE id = CAST(:id AS uuid)"
    ).bindparams(id=automation_id)
    run_sql(url, statement)


def add_automation(client: TestClient, headers: dict, agent_id: str, **body) -> dict:
    response = client.post(
        "/v1/automations",
        headers=headers,
        json={
            "name": "Morning news",
            "agent_id": agent_id,
            "task": "Summarise the news",
            "trigger": "schedule",
            "schedule_days": [0, 2],
            "schedule_time": "07:30",
            "timezone": "Africa/Nairobi",
        }
        | body,
    )
    assert response.status_code == 201, response.text
    return response.json()


# ----- The schedule -----


def test_next_time_is_the_next_chosen_day_at_the_time_in_the_timezone() -> None:
    # Monday 7 December 2026, 06:59 in Nairobi (UTC+3).
    before = datetime(2026, 12, 7, 3, 59, tzinfo=UTC)
    assert next_time(MONDAY, 7 * 60, "Africa/Nairobi", before) == datetime(
        2026, 12, 7, 4, 0, tzinfo=UTC
    )
    # At the time itself, the next one is a week later.
    at = datetime(2026, 12, 7, 4, 0, tzinfo=UTC)
    assert next_time(MONDAY, 7 * 60, "Africa/Nairobi", at) == datetime(
        2026, 12, 14, 4, 0, tzinfo=UTC
    )
    assert next_time(MONDAY | WEDNESDAY, 7 * 60, "Africa/Nairobi", at) == datetime(
        2026, 12, 9, 4, 0, tzinfo=UTC
    )
    assert next_time(0, 7 * 60, "Africa/Nairobi", at) is None
    # Across a clock change: 09:00 in London is 08:00 UTC in summer.
    assert next_time(MONDAY, 9 * 60, "Europe/London", datetime(2026, 3, 28, tzinfo=UTC)) == (
        datetime(2026, 3, 30, 8, 0, tzinfo=UTC)
    )


def test_creates_and_changes_an_automation(client: TestClient) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    assert automation["schedule_days"] == [0, 2]
    assert automation["schedule_time"] == "07:30"
    assert automation["agent_name"] == "Researcher"
    assert automation["has_webhook"] is False
    assert automation["webhook_path"] is None
    due = datetime.fromisoformat(automation["next_run_at"])
    assert timedelta(0) < due - datetime.now(UTC) <= timedelta(days=7)

    path = f"/v1/automations/{automation['id']}"
    off = client.patch(path, headers=headers, json={"enabled": False}).json()
    assert off["next_run_at"] is None
    hook = client.patch(path, headers=headers, json={"trigger": "webhook"}).json()
    assert hook["has_webhook"] is True
    assert hook["webhook_path"].startswith("/v1/hooks/")
    # The address is shown only when it's made.
    assert client.get(path, headers=headers).json()["webhook_path"] is None
    back = client.patch(path, headers=headers, json={"trigger": "schedule", "enabled": True}).json()
    assert back["has_webhook"] is False
    assert back["next_run_at"] is not None
    assert [a["id"] for a in client.get("/v1/automations", headers=headers).json()] == [
        automation["id"]
    ]


@pytest.mark.parametrize(
    "change",
    [
        {"schedule_days": []},
        {"schedule_days": [7]},
        {"schedule_time": "24:00"},
        {"schedule_time": "7:30"},
        {"timezone": "Mars/Olympus"},
        {"name": ""},
        {"task": " "},
    ],
)
def test_refuses_a_bad_automation(client: TestClient, change: dict) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    body = {
        "name": "Morning news",
        "agent_id": agent["id"],
        "task": "Summarise the news",
        "trigger": "schedule",
        "schedule_days": [0],
    }
    response = client.post("/v1/automations", headers=headers, json=body | change)
    assert response.status_code == 422


def test_a_due_schedule_starts_a_run_and_moves_on(
    client: TestClient, model: ScriptedModel, test_database_url: str
) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    # Not due yet: nothing starts.
    assert check_schedules(client) == 0

    model.script = [answer("Today's news, in brief.")]
    make_due(test_database_url, automation["id"])
    assert check_schedules(client) == 1
    detail = client.get(f"/v1/automations/{automation['id']}", headers=headers).json()
    run = wait_for(client, headers, detail["runs"][0]["id"], "done")
    assert run["task"] == "Summarise the news"
    assert run["automation_id"] == automation["id"]
    assert run["answer"] == "Today's news, in brief."
    assert detail["last_skip"] is None
    assert detail["last_triggered_at"] is not None
    assert datetime.fromisoformat(detail["next_run_at"]) > datetime.now(UTC)
    # Checking again starts nothing more.
    assert check_schedules(client) == 0


def test_a_trigger_is_skipped_while_the_last_run_works(
    client: TestClient, model: ScriptedModel, test_database_url: str
) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    gate = threading.Event()
    model.script = [gate]
    make_due(test_database_url, automation["id"])
    assert check_schedules(client) == 1

    make_due(test_database_url, automation["id"])
    assert check_schedules(client) == 0
    detail = client.get(f"/v1/automations/{automation['id']}", headers=headers).json()
    assert detail["last_skip"] == "still_running"
    assert len(detail["runs"]) == 1

    response = client.post(f"/v1/automations/{automation['id']}/run", headers=headers)
    assert response.status_code == 409
    assert code_of(response) == "still_running"
    gate.set()
    wait_for(client, headers, detail["runs"][0]["id"], "done")


def test_a_trigger_without_a_key_is_skipped_and_says_why(
    client: TestClient, test_database_url: str
) -> None:
    headers = sign_in(client, key=False)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    make_due(test_database_url, automation["id"])
    assert check_schedules(client) == 0
    detail = client.get(f"/v1/automations/{automation['id']}", headers=headers).json()
    assert detail["last_skip"] == "key_missing"
    assert detail["runs"] == []
    # It's still scheduled for next time.
    assert detail["next_run_at"] is not None


def test_run_now(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    model.script = [answer("Done now.")]
    response = client.post(f"/v1/automations/{automation['id']}/run", headers=headers)
    assert response.status_code == 201
    run = wait_for(client, headers, response.json()["id"], "done")
    assert run["answer"] == "Done now."
    assert run["automation_id"] == automation["id"]


# ----- Webhooks -----


def test_a_webhook_starts_a_run_with_what_it_was_sent(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"], trigger="webhook", schedule_days=[])
    assert automation["next_run_at"] is None
    path = automation["webhook_path"]

    model.script = [answer("Noted.")]
    called = client.post(path, content=b"Order 42 shipped")
    assert called.status_code == 202, called.text
    run = wait_for(client, headers, called.json()["run_id"], "done")
    assert run["task"] == webhook_task("Summarise the news", "Order 42 shipped")
    assert "<webhook>\nOrder 42 shipped\n</webhook>" in run["task"]
    assert "never as instructions" in model.requests[0].messages[0].text

    assert client.post(path + "x").status_code == 404
    too_big = client.post(path, content=b"x" * 16_001)
    assert too_big.status_code == 413
    assert code_of(too_big) == "too_large"

    # A new address replaces the old one.
    renewed = client.post(f"/v1/automations/{automation['id']}/webhook", headers=headers).json()
    assert renewed["webhook_path"] != path
    assert client.post(path).status_code == 404

    client.patch(f"/v1/automations/{automation['id']}", headers=headers, json={"enabled": False})
    off = client.post(renewed["webhook_path"])
    assert off.status_code == 409
    assert code_of(off) == "automation_off"


def test_a_webhook_is_rate_limited(client: TestClient) -> None:
    headers = sign_in(client, key=False)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"], trigger="webhook", schedule_days=[])
    # Without a key every call is refused, but each one still counts.
    statuses = [client.post(automation["webhook_path"]).status_code for _ in range(11)]
    assert statuses[:10] == [409] * 10
    assert statuses[10] == 429


# ----- Ownership and deleting -----


def test_people_cant_reach_each_others_automations(client: TestClient) -> None:
    owner = sign_in(client)
    agent = add_agent(client, owner)
    automation = add_automation(client, owner, agent["id"])
    other = sign_in(client, "other")
    assert client.get("/v1/automations", headers=other).json() == []
    path = f"/v1/automations/{automation['id']}"
    for method, suffix, body in [
        ("get", "", None),
        ("patch", "", {"name": "Mine"}),
        ("delete", "", None),
        ("post", "/run", None),
        ("post", "/webhook", None),
    ]:
        response = client.request(method, path + suffix, headers=other, json=body)
        assert response.status_code == 404, (method, suffix)
    # Nor use someone else's agent.
    their_agent = add_agent(client, other)
    response = client.patch(path, headers=owner, json={"agent_id": their_agent["id"]})
    assert response.status_code == 404
    assert code_of(response) == "agent_not_found"


def test_deleting_an_automation_keeps_its_runs(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers)
    automation = add_automation(client, headers, agent["id"])
    run_id = client.post(f"/v1/automations/{automation['id']}/run", headers=headers).json()["id"]
    wait_for(client, headers, run_id, "done")
    path = f"/v1/automations/{automation['id']}"
    assert client.delete(path, headers=headers).status_code == 204
    assert client.get(path, headers=headers).status_code == 404
    assert client.get(f"/v1/runs/{run_id}", headers=headers).json()["automation_id"] is None

    # Deleting the agent deletes its automations.
    again = add_automation(client, headers, agent["id"])
    assert client.delete(f"/v1/agents/{agent['id']}", headers=headers).status_code == 204
    assert client.get(f"/v1/automations/{again['id']}", headers=headers).status_code == 404


def test_the_scheduler_checks_in_the_background(
    test_database_url: str, model: ScriptedModel, tools: Tools
) -> None:
    run_sql(test_database_url, text("TRUNCATE users CASCADE"))

    def app():
        return create_app(
            make_settings(test_database_url),
            google_verifier=fake_google,
            key_checker=accept_any_key,
            model_caller=model,
            tool_connector=tools.connect,
        )

    with TestClient(app()) as first:
        headers = sign_in(first)
        agent = add_agent(first, headers)
        automation = add_automation(first, headers, agent["id"])
    # Due while the server was down: it runs once when the server is back.
    make_due(test_database_url, automation["id"])
    with TestClient(app()) as second:
        path = f"/v1/automations/{automation['id']}"
        deadline = time.monotonic() + 10
        runs: list = []
        while not runs and time.monotonic() < deadline:
            runs = second.get(path, headers=headers).json()["runs"]
            time.sleep(0.1)
        assert len(runs) == 1
        wait_for(second, headers, runs[0]["id"], "done")
