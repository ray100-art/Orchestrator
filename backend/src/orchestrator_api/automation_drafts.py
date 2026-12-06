"""Drafting an automation from a description, with the person's own key.

The model answers through one tool, ``propose_automation``, so its answer has a fixed shape on
every provider. Nothing is saved: the draft goes back to the app, where the person reviews and
changes it before saving it as a normal automation. When the description isn't enough, the model
answers in words instead, and that question is shown to the person.

Every field the model returns is checked again here, since a model can return anything.
"""

import re
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.agent_models import AgentMessage, AgentRequest, ModelCaller, ToolSpec
from orchestrator_api.models import Agent, AutomationTrigger, Provider, ProviderKey, UsageEvent
from orchestrator_api.vault import EncryptedSecret, SecretContext, Vault

PROPOSE_TOOL = "propose_automation"
MAX_REQUEST_CHARACTERS = 2_000
_MAX_AGENTS_SHOWN = 50
_MAX_OUTPUT_TOKENS = 1_500
_TIME = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")

_SYSTEM = """You help a person set up an automation in the Orchestrator app. An automation has
one of their agents do a task, either on a schedule (chosen weekdays at a time of day) or when
another service calls its webhook address.

Read their description and call propose_automation once with a complete draft. Write the task as
clear instructions to the agent, in the person's language. Pick the agent whose purpose fits best,
by its id; if none fits, leave agent_id empty. Days are numbers: 0 is Monday, 6 is Sunday. Times
are 24-hour HH:MM in the person's timezone. Use the webhook trigger only when the description says
something else starts it, such as "when an order comes in".

If the description is too unclear to draft, don't call the tool: ask one short question instead.
Today is {today}.

Their agents:
{agents}"""

_SCHEMA = {
    "type": "object",
    "properties": {
        "name": {"type": "string", "description": "A short name, at most 60 characters"},
        "task": {"type": "string", "description": "What the agent should do each time"},
        "agent_id": {"type": "string", "description": "The chosen agent's id, or empty"},
        "trigger": {"type": "string", "enum": ["schedule", "webhook"]},
        "schedule_days": {
            "type": "array",
            "items": {"type": "integer", "minimum": 0, "maximum": 6},
            "description": "For a schedule: 0 is Monday, 6 is Sunday",
        },
        "schedule_time": {"type": "string", "description": "For a schedule: HH:MM, 24-hour"},
        "explanation": {
            "type": "string",
            "description": "One or two sentences telling the person what this will do",
        },
    },
    "required": ["name", "task", "trigger"],
}


@dataclass(frozen=True)
class Draft:
    name: str
    task: str
    agent_id: uuid.UUID | None
    trigger: AutomationTrigger
    schedule_days: list[int]
    schedule_time: str
    explanation: str


@dataclass(frozen=True)
class DraftResult:
    draft: Draft | None
    # The model's question, when it couldn't draft.
    question: str | None


class NoKey(Exception):
    pass


def _agents_text(agents: list[Agent]) -> str:
    if not agents:
        return "None yet."
    lines = []
    for agent in agents[:_MAX_AGENTS_SHOWN]:
        purpose = " ".join(agent.instructions.split())[:200] or "no instructions"
        lines.append(f"- id {agent.id}: {agent.name} ({purpose})")
    return "\n".join(lines)


def _text(value: Any, most: int) -> str:
    return " ".join(str(value).replace("\x00", "").split())[:most] if value else ""


def _clean(arguments: dict[str, Any], agents: list[Agent]) -> Draft | None:
    name = _text(arguments.get("name"), 60)
    task = str(arguments.get("task") or "").replace("\x00", "").strip()[:8_000]
    if not name or not task:
        return None
    try:
        trigger = AutomationTrigger(arguments.get("trigger"))
    except ValueError:
        trigger = AutomationTrigger.SCHEDULE
    known = {str(agent.id): agent.id for agent in agents}
    agent_id = known.get(str(arguments.get("agent_id") or "").strip())
    raw_days = arguments.get("schedule_days")
    days = sorted(
        {d for d in raw_days if isinstance(d, int) and not isinstance(d, bool) and 0 <= d <= 6}
        if isinstance(raw_days, list)
        else set()
    )
    time = str(arguments.get("schedule_time") or "")
    if len(time) == 4 and time[1] == ":":
        time = "0" + time
    if not _TIME.match(time):
        time = "08:00"
    if trigger == AutomationTrigger.SCHEDULE and not days:
        days = [0, 1, 2, 3, 4]
    if trigger == AutomationTrigger.WEBHOOK:
        days = []
    return Draft(
        name=name,
        task=task,
        agent_id=agent_id,
        trigger=trigger,
        schedule_days=days,
        schedule_time=time,
        explanation=_text(arguments.get("explanation"), 400),
    )


async def draft_automation(
    db: AsyncSession,
    vault: Vault,
    model_caller: ModelCaller,
    user_id: uuid.UUID,
    provider: Provider,
    model: str,
    description: str,
) -> DraftResult:
    """Asks the model for a draft. Raises ``NoKey``, or ``ProviderError`` from the call."""
    key_row = await db.scalar(
        select(ProviderKey).where(
            ProviderKey.user_id == user_id, ProviderKey.provider == provider.value
        )
    )
    if key_row is None:
        raise NoKey
    agents = list(
        (
            await db.scalars(
                select(Agent).where(Agent.user_id == user_id).order_by(Agent.created_at)
            )
        ).all()
    )
    request = AgentRequest(
        model=model,
        system=_SYSTEM.format(
            today=datetime.now(UTC).date().isoformat(), agents=_agents_text(agents)
        ),
        messages=(AgentMessage("user", description),),
        tools=(
            ToolSpec(PROPOSE_TOOL, "Proposes the automation for the person to review.", _SCHEMA),
        ),
        max_output_tokens=_MAX_OUTPUT_TOKENS,
    )
    api_key = vault.decrypt(
        EncryptedSecret(
            key_row.encrypted_key, key_row.wrapped_data_key, key_row.master_key_version
        ),
        SecretContext(str(user_id), provider.value),
    )
    reply = await model_caller(provider, api_key, request)
    del api_key
    db.add(
        UsageEvent(
            user_id=user_id,
            provider=provider.value,
            model=model,
            input_tokens=reply.usage.input_tokens,
            output_tokens=reply.usage.output_tokens,
        )
    )
    await db.commit()
    for call in reply.tool_calls:
        if call.name == PROPOSE_TOOL:
            draft = _clean(call.arguments, agents)
            if draft is not None:
                return DraftResult(draft, None)
    question = reply.text.strip()[:1_000] or (
        "Could you say a bit more about what it should do, and when?"
    )
    return DraftResult(None, question)
