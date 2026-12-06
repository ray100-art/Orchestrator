"""Endpoints for automations, and the public webhook address that triggers them."""

import re
import uuid
from datetime import UTC, datetime
from enum import StrEnum

from fastapi import APIRouter, Depends, HTTPException, Request, status
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.agent_runs import MAX_TASK_CHARACTERS
from orchestrator_api.agents_api import RunResponse, _error, _limit, _model, _run_response
from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.automation_drafts import MAX_REQUEST_CHARACTERS, NoKey, draft_automation
from orchestrator_api.automations import (
    hash_secret,
    new_webhook_secret,
    next_time,
    start_run,
    valid_timezone,
    webhook_task,
)
from orchestrator_api.models import Agent, Automation, AutomationTrigger, Provider, Run
from orchestrator_api.provider_streams import ProviderError
from orchestrator_api.rate_limit import enforce

automations_router = APIRouter(prefix="/v1/automations")
webhooks_router = APIRouter(prefix="/v1/hooks")

MAX_AUTOMATIONS_PER_PERSON = 20
MAX_WEBHOOK_BYTES = 16_000
WEBHOOK_PATH = "/v1/hooks/"
_TIME = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")
_HISTORY = 20


class AutomationErrorCode(StrEnum):
    AUTOMATION_NOT_FOUND = "automation_not_found"
    AGENT_NOT_FOUND = "agent_not_found"
    TOO_MANY_AUTOMATIONS = "too_many_automations"
    AUTOMATION_OFF = "automation_off"
    TOO_LARGE = "too_large"
    KEY_MISSING = "key_missing"


Limited = [Depends(_limit)]


def _clean_text(value: str, what: str, most: int) -> str:
    if "\x00" in value:
        raise ValueError(f"{what} can't contain NUL characters")
    value = value.strip()
    if not 1 <= len(value) <= most:
        raise ValueError(f"{what} must be 1 to {most} characters")
    return value


def _days(value: list[int]) -> list[int]:
    if any(not 0 <= day <= 6 for day in value):
        raise ValueError("Days are 0 (Monday) to 6 (Sunday)")
    return sorted(set(value))


def _time(value: str) -> str:
    if not _TIME.match(value):
        raise ValueError("Time must be HH:MM, from 00:00 to 23:59")
    return value


def _zone(value: str) -> str:
    if not valid_timezone(value):
        raise ValueError("Unknown timezone")
    return value


class AutomationResponse(BaseModel):
    id: uuid.UUID
    name: str
    agent_id: uuid.UUID
    agent_name: str
    task: str
    enabled: bool
    trigger: AutomationTrigger
    # 0 is Monday, 6 is Sunday.
    schedule_days: list[int]
    schedule_time: str
    timezone: str
    has_webhook: bool
    next_run_at: datetime | None
    last_triggered_at: datetime | None
    # Why the last trigger didn't start a run, or null when it did.
    last_skip: str | None
    created_at: datetime
    updated_at: datetime
    # Only when a new webhook address was just made: its path, shown this once.
    webhook_path: str | None = None


class AutomationDetailResponse(AutomationResponse):
    runs: list[RunResponse]


class CreateAutomationRequest(BaseModel):
    name: str
    agent_id: uuid.UUID
    task: str
    enabled: bool = True
    trigger: AutomationTrigger
    schedule_days: list[int] = Field(default_factory=list, max_length=7)
    schedule_time: str = "08:00"
    timezone: str = "UTC"

    _name = field_validator("name")(lambda v: _clean_text(v, "Name", 60))
    _task = field_validator("task")(lambda v: _clean_text(v, "Task", MAX_TASK_CHARACTERS))
    _days = field_validator("schedule_days")(_days)
    _time = field_validator("schedule_time")(_time)
    _zone = field_validator("timezone")(_zone)


class UpdateAutomationRequest(BaseModel):
    name: str | None = None
    agent_id: uuid.UUID | None = None
    task: str | None = None
    enabled: bool | None = None
    trigger: AutomationTrigger | None = None
    schedule_days: list[int] | None = Field(default=None, max_length=7)
    schedule_time: str | None = None
    timezone: str | None = None

    _name = field_validator("name")(lambda v: None if v is None else _clean_text(v, "Name", 60))
    _task = field_validator("task")(
        lambda v: None if v is None else _clean_text(v, "Task", MAX_TASK_CHARACTERS)
    )
    _days = field_validator("schedule_days")(lambda v: None if v is None else _days(v))
    _time = field_validator("schedule_time")(lambda v: None if v is None else _time(v))
    _zone = field_validator("timezone")(lambda v: None if v is None else _zone(v))


def _mask(days: list[int]) -> int:
    return sum(1 << day for day in days)


def _response(
    automation: Automation, agent_name: str, webhook_secret: str | None = None
) -> AutomationResponse:
    minute = automation.schedule_minute
    return AutomationResponse(
        id=automation.id,
        name=automation.name,
        agent_id=automation.agent_id,
        agent_name=agent_name,
        task=automation.task,
        enabled=automation.enabled,
        trigger=AutomationTrigger(automation.trigger),
        schedule_days=[day for day in range(7) if automation.schedule_days & (1 << day)],
        schedule_time=f"{minute // 60:02d}:{minute % 60:02d}",
        timezone=automation.timezone,
        has_webhook=automation.webhook_secret_hash is not None,
        next_run_at=automation.next_run_at,
        last_triggered_at=automation.last_triggered_at,
        last_skip=automation.last_skip,
        created_at=automation.created_at,
        updated_at=automation.updated_at,
        webhook_path=None if webhook_secret is None else WEBHOOK_PATH + webhook_secret,
    )


async def _owned(
    db: AsyncSession, user_id: uuid.UUID, automation_id: uuid.UUID
) -> tuple[Automation, str]:
    row = (
        await db.execute(
            select(Automation, Agent.name)
            .join(Agent, Agent.id == Automation.agent_id)
            .where(Automation.id == automation_id, Automation.user_id == user_id)
        )
    ).first()
    if row is None:
        raise _error(
            status.HTTP_404_NOT_FOUND,
            AutomationErrorCode.AUTOMATION_NOT_FOUND,
            "Automation not found",
        )
    return row[0], row[1]


async def _owned_agent(db: AsyncSession, user_id: uuid.UUID, agent_id: uuid.UUID) -> Agent:
    agent = await db.scalar(select(Agent).where(Agent.id == agent_id, Agent.user_id == user_id))
    if agent is None:
        raise _error(
            status.HTTP_404_NOT_FOUND, AutomationErrorCode.AGENT_NOT_FOUND, "Agent not found"
        )
    return agent


def _reschedule(automation: Automation) -> None:
    """Sets the next due time from now, or clears it when nothing should be scheduled."""
    scheduled = automation.enabled and automation.trigger == AutomationTrigger.SCHEDULE.value
    automation.next_run_at = (
        next_time(
            automation.schedule_days,
            automation.schedule_minute,
            automation.timezone,
            datetime.now(UTC),
        )
        if scheduled
        else None
    )


def _check_schedule(trigger: str, days: int) -> None:
    if trigger == AutomationTrigger.SCHEDULE.value and days == 0:
        raise HTTPException(
            status.HTTP_422_UNPROCESSABLE_CONTENT, "Pick at least one day for the schedule"
        )


@automations_router.get("")
async def list_automations(session: CurrentSession, db: Database) -> list[AutomationResponse]:
    rows = (
        await db.execute(
            select(Automation, Agent.name)
            .join(Agent, Agent.id == Automation.agent_id)
            .where(Automation.user_id == session.user_id)
            .order_by(Automation.created_at)
        )
    ).all()
    return [_response(automation, name) for automation, name in rows]


@automations_router.post("", status_code=status.HTTP_201_CREATED)
async def create_automation(
    body: CreateAutomationRequest, session: CurrentSession, db: Database
) -> AutomationResponse:
    count = await db.scalar(
        select(func.count()).select_from(Automation).where(Automation.user_id == session.user_id)
    )
    if (count or 0) >= MAX_AUTOMATIONS_PER_PERSON:
        raise _error(
            status.HTTP_409_CONFLICT,
            AutomationErrorCode.TOO_MANY_AUTOMATIONS,
            f"At most {MAX_AUTOMATIONS_PER_PERSON} automations",
        )
    agent = await _owned_agent(db, session.user_id, body.agent_id)
    hours, minutes = body.schedule_time.split(":")
    automation = Automation(
        user_id=session.user_id,
        agent_id=agent.id,
        name=body.name,
        task=body.task,
        enabled=body.enabled,
        trigger=body.trigger.value,
        schedule_days=_mask(body.schedule_days),
        schedule_minute=int(hours) * 60 + int(minutes),
        timezone=body.timezone,
    )
    _check_schedule(automation.trigger, automation.schedule_days)
    secret = None
    if body.trigger == AutomationTrigger.WEBHOOK:
        secret, automation.webhook_secret_hash = new_webhook_secret()
    _reschedule(automation)
    db.add(automation)
    await db.commit()
    return _response(automation, agent.name, secret)


class DraftRequest(BaseModel):
    description: str
    provider: Provider
    model: str

    _description = field_validator("description")(
        lambda v: _clean_text(v, "Description", MAX_REQUEST_CHARACTERS)
    )
    _model = field_validator("model")(_model)


class DraftBody(BaseModel):
    name: str
    task: str
    agent_id: uuid.UUID | None
    trigger: AutomationTrigger
    schedule_days: list[int]
    schedule_time: str
    explanation: str


class DraftResponse(BaseModel):
    # A draft to review, or the model's question when it couldn't make one.
    draft: DraftBody | None
    question: str | None


@automations_router.post("/draft", dependencies=Limited)
async def draft(
    request: Request, body: DraftRequest, session: CurrentSession, db: Database
) -> DraftResponse:
    """Drafts an automation from a description, with the person's key. Nothing is saved."""
    state = request.app.state
    try:
        result = await draft_automation(
            db,
            state.vault,
            state.model_caller,
            session.user_id,
            body.provider,
            body.model,
            body.description,
        )
    except NoKey as error:
        raise _error(
            status.HTTP_409_CONFLICT, AutomationErrorCode.KEY_MISSING, "Add a key for this provider"
        ) from error
    except ProviderError as error:
        raise _error(
            status.HTTP_502_BAD_GATEWAY, error.code.value, "The provider couldn't draft it"
        ) from error
    found = result.draft
    return DraftResponse(
        draft=None
        if found is None
        else DraftBody(
            name=found.name,
            task=found.task,
            agent_id=found.agent_id,
            trigger=found.trigger,
            schedule_days=found.schedule_days,
            schedule_time=found.schedule_time,
            explanation=found.explanation,
        ),
        question=result.question,
    )


@automations_router.get("/{automation_id}")
async def get_automation(
    automation_id: uuid.UUID, session: CurrentSession, db: Database
) -> AutomationDetailResponse:
    automation, agent_name = await _owned(db, session.user_id, automation_id)
    return await _detail(db, automation, agent_name)


async def _detail(
    db: AsyncSession, automation: Automation, agent_name: str, secret: str | None = None
) -> AutomationDetailResponse:
    rows = (
        await db.execute(
            select(Run, Agent.name)
            .join(Agent, Agent.id == Run.agent_id)
            .where(Run.automation_id == automation.id)
            .order_by(Run.created_at.desc())
            .limit(_HISTORY)
        )
    ).all()
    return AutomationDetailResponse(
        **_response(automation, agent_name, secret).model_dump(),
        runs=[_run_response(run, name) for run, name in rows],
    )


@automations_router.patch("/{automation_id}")
async def update_automation(
    automation_id: uuid.UUID,
    body: UpdateAutomationRequest,
    session: CurrentSession,
    db: Database,
) -> AutomationDetailResponse:
    automation, agent_name = await _owned(db, session.user_id, automation_id)
    if body.agent_id is not None:
        agent = await _owned_agent(db, session.user_id, body.agent_id)
        automation.agent_id = agent.id
        agent_name = agent.name
    for field in ("name", "task", "enabled", "timezone"):
        value = getattr(body, field)
        if value is not None:
            setattr(automation, field, value)
    if body.trigger is not None:
        automation.trigger = body.trigger.value
    if body.schedule_days is not None:
        automation.schedule_days = _mask(body.schedule_days)
    if body.schedule_time is not None:
        hours, minutes = body.schedule_time.split(":")
        automation.schedule_minute = int(hours) * 60 + int(minutes)
    _check_schedule(automation.trigger, automation.schedule_days)
    secret = None
    if automation.trigger == AutomationTrigger.WEBHOOK.value:
        if automation.webhook_secret_hash is None:
            secret, automation.webhook_secret_hash = new_webhook_secret()
    else:
        # The old address stops working when the trigger changes.
        automation.webhook_secret_hash = None
    _reschedule(automation)
    automation.updated_at = func.now()
    await db.commit()
    await db.refresh(automation)
    return await _detail(db, automation, agent_name, secret)


@automations_router.post("/{automation_id}/webhook", dependencies=Limited)
async def new_webhook_address(
    automation_id: uuid.UUID, session: CurrentSession, db: Database
) -> AutomationResponse:
    """Makes a new secret address. The old one stops working."""
    automation, agent_name = await _owned(db, session.user_id, automation_id)
    if automation.trigger != AutomationTrigger.WEBHOOK.value:
        raise HTTPException(status.HTTP_409_CONFLICT, "This automation isn't started by a webhook")
    secret, automation.webhook_secret_hash = new_webhook_secret()
    await db.commit()
    return _response(automation, agent_name, secret)


@automations_router.post(
    "/{automation_id}/run", status_code=status.HTTP_201_CREATED, dependencies=Limited
)
async def run_now(
    request: Request, automation_id: uuid.UUID, session: CurrentSession, db: Database
) -> RunResponse:
    automation, agent_name = await _owned(db, session.user_id, automation_id)
    started = await start_run(db, automation, automation.task)
    await db.commit()
    if started.run is None:
        raise _error(status.HTTP_409_CONFLICT, started.skip or "", "The run couldn't start")
    request.app.state.agent_runner.start(request.app.state, started.run.id)
    await db.refresh(started.run)
    return _run_response(started.run, agent_name)


@automations_router.delete("/{automation_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_automation(
    automation_id: uuid.UUID, session: CurrentSession, db: Database
) -> None:
    """Its past runs stay, without the link to it."""
    automation, _ = await _owned(db, session.user_id, automation_id)
    await db.delete(automation)
    await db.commit()


class WebhookAccepted(BaseModel):
    run_id: uuid.UUID


@webhooks_router.post("/{secret}", status_code=status.HTTP_202_ACCEPTED)
async def call_webhook(request: Request, secret: str, db: Database) -> WebhookAccepted:
    """Starts the automation whose address this is. Anyone with the address can call it."""
    automation = await db.scalar(
        select(Automation).where(Automation.webhook_secret_hash == hash_secret(secret))
    )
    if automation is None or automation.trigger != AutomationTrigger.WEBHOOK.value:
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Not found")
    enforce(request.app.state.webhook_rate_limiter, str(automation.id))
    if not automation.enabled:
        raise _error(
            status.HTTP_409_CONFLICT, AutomationErrorCode.AUTOMATION_OFF, "This automation is off"
        )
    declared = request.headers.get("content-length")
    if declared is not None and (not declared.isdigit() or int(declared) > MAX_WEBHOOK_BYTES):
        raise _error(status.HTTP_413_CONTENT_TOO_LARGE, AutomationErrorCode.TOO_LARGE, "Too large")
    body = bytearray()
    async for chunk in request.stream():
        body.extend(chunk)
        if len(body) > MAX_WEBHOOK_BYTES:
            raise _error(
                status.HTTP_413_CONTENT_TOO_LARGE, AutomationErrorCode.TOO_LARGE, "Too large"
            )
    received = body.decode("utf-8", errors="replace").replace("\x00", "")
    started = await start_run(db, automation, webhook_task(automation.task, received))
    await db.commit()
    if started.run is None:
        raise _error(status.HTTP_409_CONFLICT, started.skip or "", "The run couldn't start")
    request.app.state.agent_runner.start(request.app.state, started.run.id)
    return WebhookAccepted(run_id=started.run.id)
