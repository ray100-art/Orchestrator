"""Drafting an automation from a description. The model is scripted."""

# ruff: noqa: F811 (pytest fixtures imported from other test modules)

from fastapi.testclient import TestClient

from orchestrator_api.provider_streams import ProviderError, ProviderErrorCode
from test_agents import ScriptedModel, add_agent, answer, calls, model, tools
from test_automations import client
from test_chats import code_of, sign_in

__all__ = ["client", "model", "tools"]


def ask(client: TestClient, headers: dict, description: str = "Every weekday morning, news"):
    return client.post(
        "/v1/automations/draft",
        headers=headers,
        json={"description": description, "provider": "anthropic", "model": "model-a"},
    )


def test_a_description_becomes_a_draft_to_review(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    agent = add_agent(client, headers, name="News reader", instructions="Reads the news.")
    other = sign_in(client, "other")
    add_agent(client, other, name="Someone else's agent")
    proposal = {
        "name": "Morning news",
        "task": "Summarise the news in five lines.",
        "agent_id": agent["id"],
        "trigger": "schedule",
        "schedule_days": [0, 4, 9, True, 4],
        "schedule_time": "7:05",
        "explanation": "Every Monday and Friday at 07:05.",
    }
    model.script = [calls(("d1", "propose_automation", proposal))]
    response = ask(client, headers)
    assert response.status_code == 200, response.text
    draft = response.json()["draft"]
    assert draft == {
        "name": "Morning news",
        "task": "Summarise the news in five lines.",
        "agent_id": agent["id"],
        "trigger": "schedule",
        "schedule_days": [0, 4],
        "schedule_time": "07:05",
        "explanation": "Every Monday and Friday at 07:05.",
    }
    assert response.json()["question"] is None

    request = model.requests[0]
    assert [t.name for t in request.tools] == ["propose_automation"]
    assert f"id {agent['id']}: News reader (Reads the news.)" in request.system
    assert "Someone else" not in request.system
    assert request.messages[0].text == "Every weekday morning, news"
    # Nothing was saved.
    assert client.get("/v1/automations", headers=headers).json() == []


def test_unknown_agents_and_webhook_drafts_are_cleaned(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client)
    model.script = [
        calls(
            (
                "d1",
                "propose_automation",
                {
                    "name": "x" * 80,
                    "task": "Reply to the order",
                    "agent_id": "not-an-agent",
                    "trigger": "webhook",
                    "schedule_days": [1],
                    "schedule_time": "nonsense",
                },
            )
        )
    ]
    draft = ask(client, headers, "When an order comes in, reply").json()["draft"]
    assert draft["name"] == "x" * 60
    assert draft["agent_id"] is None
    assert draft["trigger"] == "webhook"
    assert draft["schedule_days"] == []
    assert draft["schedule_time"] == "08:00"
    assert draft["explanation"] == ""


def test_an_unclear_description_gets_a_question(client: TestClient, model: ScriptedModel) -> None:
    headers = sign_in(client)
    model.script = [answer("What should it do, and how often?")]
    body = ask(client, headers, "stuff").json()
    assert body == {"draft": None, "question": "What should it do, and how often?"}

    # A tool call missing what's needed counts as no draft.
    model.script = [calls(("d1", "propose_automation", {"name": "", "task": "", "trigger": "x"}))]
    assert ask(client, headers).json()["draft"] is None


def test_drafting_needs_a_key_and_reports_provider_errors(
    client: TestClient, model: ScriptedModel
) -> None:
    headers = sign_in(client, key=False)
    response = ask(client, headers)
    assert response.status_code == 409
    assert code_of(response) == "key_missing"

    headers = sign_in(client, "keyed")
    model.script = [ProviderError(ProviderErrorCode.KEY_REJECTED)]
    response = ask(client, headers)
    assert response.status_code == 502
    assert code_of(response) == "key_rejected"

    for description in ["", " ", "x" * 2_001]:
        assert ask(client, headers, description).status_code == 422
