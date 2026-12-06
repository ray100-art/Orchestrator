"""Endpoints for tool servers, agents, their runs, and approvals."""

import uuid
from datetime import UTC, datetime
from enum import StrEnum
from typing import Annotated, Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import delete, func, select, update
from sqlalchemy.ext.asyncio import AsyncSession

from orchestrator_api.agent_runs import (
    MAX_ACTIVE_RUNS_PER_PERSON,
    MAX_TASK_CHARACTERS,
    MAX_TEAM_MEMBERS,
    AgentRunner,
    tokens_this_month,
)
from orchestrator_api.agent_tools import (
    ServerAccess,
    ToolServerError,
    check_resolves_publicly,
    check_url,
    list_server_tools,
)
from orchestrator_api.auth import CurrentSession, Database
from orchestrator_api.models import (
    Agent,
    AgentMember,
    AgentToolServer,
    Provider,
    ProviderKey,
    Run,
    RunStatus,
    RunStep,
    StepStatus,
    ToolServer,
)
from orchestrator_api.rate_limit import enforce
from orchestrator_api.vault import EncryptedSecret, SecretContext

tool_servers_router = APIRouter(prefix="/v1/tool-servers")
agents_router = APIRouter(prefix="/v1/agents")
runs_router = APIRouter(prefix="/v1/runs")
approvals_router = APIRouter(prefix="/v1/approvals")

MAX_TOOL_SERVERS_PER_PERSON = 20
MAX_AGENTS_PER_PERSON = 50
MAX_INSTRUCTIONS_CHARACTERS = 8_000
MAX_TOKEN_CHARACTERS = 4_000
DEFAULT_MONTHLY_TOKEN_BUDGET = 1_000_000
MAX_MONTHLY_TOKEN_BUDGET = 1_000_000_000
_RUNS_PAGE = 50


class AgentErrorCode(StrEnum):
    TOOL_SERVER_NOT_FOUND = "tool_server_not_found"
    AGENT_NOT_FOUND = "agent_not_found"
    RUN_NOT_FOUND = "run_not_found"
    TOO_MANY_TOOL_SERVERS = "too_many_tool_servers"
    TOO_MANY_AGENTS = "too_many_agents"
    TOO_MANY_RUNS = "too_many_runs"
    ADDRESS_NOT_ALLOWED = "address_not_allowed"
    SERVER_UNREACHABLE = "server_unreachable"
    SERVER_NOT_PUBLIC = "server_not_public"
    KEY_MISSING = "key_missing"
    BUDGET_REACHED = "budget_reached"
    NOT_WAITING = "not_waiting"
    RUN_IN_PROGRESS = "run_in_progress"
    PART_OF_TEAM_RUN = "part_of_team_run"


def _error(status_code: int, code: AgentErrorCode | str, message: str) -> HTTPException:
    return HTTPException(status_code, {"code": str(code), "message": message})


def _not_found(code: AgentErrorCode, what: str) -> HTTPException:
    return _error(status.HTTP_404_NOT_FOUND, code, f"{what} not found")


def _no_nul(value: str) -> str:
    if "\x00" in value:
        raise ValueError("Text contains a NUL character")
    return value


def _name(value: str) -> str:
    name = " ".join(_no_nul(value).split())
    if not 1 <= len(name) <= 60:
        raise ValueError("Name must be 1 to 60 characters")
    return name


def _model(value: str) -> str:
    if not 0 < len(value) <= 200 or not all(c.isalnum() or c in "-._" for c in value):
        raise ValueError("Model name is not valid")
    return value


def _limit(request: Request, session: CurrentSession) -> None:
    enforce(request.app.state.agent_rate_limiter, str(session.user_id))


Limited = [Depends(_limit)]


# ----- Tool servers -----


class ToolInfo(BaseModel):
    name: str
    description: str


class ToolServerResponse(BaseModel):
    id: uuid.UUID
    name: str
    url: str
    has_token: bool
    ask_first: bool
    tools: list[ToolInfo]
    tools_checked_at: datetime | None
    created_at: datetime


class CreateToolServerRequest(BaseModel):
    name: str
    url: str = Field(max_length=500)
    token: str | None = Field(default=None, max_length=MAX_TOKEN_CHARACTERS)
    ask_first: bool = True

    _name = field_validator("name")(_name)

    @field_validator("token")
    @classmethod
    def _token(cls, value: str | None) -> str | None:
        value = None if value is None else value.strip()
        if value and any(c in value for c in "\r\n\x00"):
            raise ValueError("Token must be on one line")
        return value or None


class UpdateToolServerRequest(BaseModel):
    name: str | None = None
    ask_first: bool | None = None

    @field_validator("name")
    @classmethod
    def _name(cls, value: str | None) -> str | None:
        return None if value is None else _name(value)


def _server_response(server: ToolServer) -> ToolServerResponse:
    return ToolServerResponse(
        id=server.id,
        name=server.name,
        url=server.url,
        has_token=server.encrypted_token is not None,
        ask_first=server.ask_first,
        tools=[
            ToolInfo(name=t["name"], description=t.get("description") or "") for t in server.tools
        ],
        tools_checked_at=server.tools_checked_at,
        created_at=server.created_at,
    )


def _allow_private(request: Request) -> bool:
    return request.app.state.environment != "production"


def _server_context(user_id: uuid.UUID, server_id: uuid.UUID) -> SecretContext:
    return SecretContext(str(user_id), f"tool-server:{server_id}")


async def _fetch_tools(request: Request, access: ServerAccess) -> list[dict[str, Any]]:
    if not _allow_private(request):
        try:
            await check_resolves_publicly(access.url)
        except ToolServerError as error:
            raise _server_error(error) from None
    try:
        tools = await list_server_tools(request.app.state.tool_connector, access)
    except ToolServerError as error:
        raise _server_error(error) from None
    return [
        {"name": t.name, "description": t.description, "input_schema": t.input_schema}
        for t in tools
    ]


def _server_error(error: ToolServerError) -> HTTPException:
    if error.code == AgentErrorCode.SERVER_NOT_PUBLIC:
        return _error(
            status.HTTP_422_UNPROCESSABLE_CONTENT,
            AgentErrorCode.SERVER_NOT_PUBLIC,
            "The address leads to a private network",
        )
    return _error(
        status.HTTP_502_BAD_GATEWAY,
        AgentErrorCode.SERVER_UNREACHABLE,
        "The server couldn't be reached, or isn't an MCP server",
    )


async def _owned_server(db: AsyncSession, user_id: uuid.UUID, server_id: uuid.UUID) -> ToolServer:
    server = await db.scalar(
        select(ToolServer).where(ToolServer.id == server_id, ToolServer.user_id == user_id)
    )
    if server is None:
        raise _not_found(AgentErrorCode.TOOL_SERVER_NOT_FOUND, "Tool server")
    return server


@tool_servers_router.get("")
async def list_tool_servers(session: CurrentSession, db: Database) -> list[ToolServerResponse]:
    servers = (
        await db.scalars(
            select(ToolServer)
            .where(ToolServer.user_id == session.user_id)
            .order_by(ToolServer.created_at)
        )
    ).all()
    return [_server_response(s) for s in servers]


@tool_servers_router.post("", status_code=status.HTTP_201_CREATED, dependencies=Limited)
async def add_tool_server(
    request: Request, body: CreateToolServerRequest, session: CurrentSession, db: Database
) -> ToolServerResponse:
    try:
        url = check_url(body.url, allow_private=_allow_private(request))
    except ValueError as error:
        raise _error(
            status.HTTP_422_UNPROCESSABLE_CONTENT, AgentErrorCode.ADDRESS_NOT_ALLOWED, str(error)
        ) from None
    count = await db.scalar(
        select(func.count()).select_from(ToolServer).where(ToolServer.user_id == session.user_id)
    )
    if (count or 0) >= MAX_TOOL_SERVERS_PER_PERSON:
        raise _error(
            status.HTTP_409_CONFLICT,
            AgentErrorCode.TOO_MANY_TOOL_SERVERS,
            f"At most {MAX_TOOL_SERVERS_PER_PERSON} tool servers",
        )
    # Nothing is held open while the server is contacted.
    await db.close()
    tools = await _fetch_tools(request, ServerAccess(url, body.token))
    server = ToolServer(
        id=uuid.uuid4(),
        user_id=session.user_id,
        name=body.name,
        url=url,
        ask_first=body.ask_first,
        tools=tools,
        tools_checked_at=datetime.now(UTC),
    )
    if body.token:
        secret = request.app.state.vault.encrypt(
            body.token, _server_context(session.user_id, server.id)
        )
        server.encrypted_token = secret.ciphertext
        server.wrapped_data_key = secret.wrapped_data_key
        server.master_key_version = secret.master_key_version
    db.add(server)
    await db.commit()
    return _server_response(server)


@tool_servers_router.patch("/{server_id}")
async def update_tool_server(
    server_id: uuid.UUID, body: UpdateToolServerRequest, session: CurrentSession, db: Database
) -> ToolServerResponse:
    server = await _owned_server(db, session.user_id, server_id)
    if body.name is not None:
        server.name = body.name
    if body.ask_first is not None:
        server.ask_first = body.ask_first
    await db.commit()
    return _server_response(server)


@tool_servers_router.post("/{server_id}/refresh", dependencies=Limited)
async def refresh_tool_server(
    request: Request, server_id: uuid.UUID, session: CurrentSession, db: Database
) -> ToolServerResponse:
    server = await _owned_server(db, session.user_id, server_id)
    token = None
    if server.encrypted_token is not None:
        token = request.app.state.vault.decrypt(
            EncryptedSecret(
                server.encrypted_token, server.wrapped_data_key, server.master_key_version
            ),
            _server_context(session.user_id, server.id),
        )
    url = server.url
    await db.close()
    tools = await _fetch_tools(request, ServerAccess(url, token))
    server = await _owned_server(db, session.user_id, server_id)
    server.tools = tools
    server.tools_checked_at = datetime.now(UTC)
    await db.commit()
    return _server_response(server)


@tool_servers_router.delete("/{server_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_tool_server(server_id: uuid.UUID, session: CurrentSession, db: Database) -> None:
    server = await _owned_server(db, session.user_id, server_id)
    await db.delete(server)
    await db.commit()


# ----- Agents -----


class AgentResponse(BaseModel):
    id: uuid.UUID
    name: str
    instructions: str
    provider: Provider
    model: str
    monthly_token_budget: int
    tokens_used_this_month: int
    search_chats: bool
    tool_server_ids: list[uuid.UUID]
    # The agents in its team, if it leads one.
    member_ids: list[uuid.UUID]
    created_at: datetime
    updated_at: datetime


def _instructions(value: str) -> str:
    value = _no_nul(value).strip()
    if len(value) > MAX_INSTRUCTIONS_CHARACTERS:
        raise ValueError(f"Instructions must be at most {MAX_INSTRUCTIONS_CHARACTERS} characters")
    return value


class CreateAgentRequest(BaseModel):
    name: str
    instructions: str = ""
    provider: Provider
    model: str
    monthly_token_budget: int = Field(
        default=DEFAULT_MONTHLY_TOKEN_BUDGET, ge=1, le=MAX_MONTHLY_TOKEN_BUDGET
    )
    search_chats: bool = False
    tool_server_ids: list[uuid.UUID] = Field(default_factory=list, max_length=20)
    member_ids: list[uuid.UUID] = Field(default_factory=list, max_length=MAX_TEAM_MEMBERS)

    _name = field_validator("name")(_name)
    _model = field_validator("model")(_model)
    _instructions = field_validator("instructions")(_instructions)


class UpdateAgentRequest(BaseModel):
    name: str | None = None
    instructions: str | None = None
    provider: Provider | None = None
    model: str | None = None
    monthly_token_budget: int | None = Field(default=None, ge=1, le=MAX_MONTHLY_TOKEN_BUDGET)
    search_chats: bool | None = None
    tool_server_ids: list[uuid.UUID] | None = Field(default=None, max_length=20)
    member_ids: list[uuid.UUID] | None = Field(default=None, max_length=MAX_TEAM_MEMBERS)

    @field_validator("name")
    @classmethod
    def _name(cls, value: str | None) -> str | None:
        return None if value is None else _name(value)

    @field_validator("model")
    @classmethod
    def _model(cls, value: str | None) -> str | None:
        return None if value is None else _model(value)

    @field_validator("instructions")
    @classmethod
    def _instructions(cls, value: str | None) -> str | None:
        return None if value is None else _instructions(value)


async def _owned_agent(db: AsyncSession, user_id: uuid.UUID, agent_id: uuid.UUID) -> Agent:
    agent = await db.scalar(select(Agent).where(Agent.id == agent_id, Agent.user_id == user_id))
    if agent is None:
        raise _not_found(AgentErrorCode.AGENT_NOT_FOUND, "Agent")
    return agent


async def _agent_responses(db: AsyncSession, agents: list[Agent]) -> list[AgentResponse]:
    ids = [a.id for a in agents]
    used = await tokens_this_month(db, ids)
    links: dict[uuid.UUID, list[uuid.UUID]] = {a: [] for a in ids}
    if ids:
        rows = await db.execute(
            select(AgentToolServer.agent_id, AgentToolServer.tool_server_id).where(
                AgentToolServer.agent_id.in_(ids)
            )
        )
        for agent_id, server_id in rows.all():
            links[agent_id].append(server_id)
    members: dict[uuid.UUID, list[uuid.UUID]] = {a: [] for a in ids}
    if ids:
        rows = await db.execute(
            select(AgentMember.agent_id, AgentMember.member_id).where(AgentMember.agent_id.in_(ids))
        )
        for agent_id, member_id in rows.all():
            members[agent_id].append(member_id)
    return [
        AgentResponse(
            id=a.id,
            name=a.name,
            instructions=a.instructions,
            provider=Provider(a.provider),
            model=a.model,
            monthly_token_budget=a.monthly_token_budget,
            tokens_used_this_month=used.get(a.id, 0),
            search_chats=a.search_chats,
            tool_server_ids=sorted(links[a.id]),
            member_ids=sorted(members[a.id]),
            created_at=a.created_at,
            updated_at=a.updated_at,
        )
        for a in agents
    ]


async def _set_servers(
    db: AsyncSession, user_id: uuid.UUID, agent_id: uuid.UUID, server_ids: list[uuid.UUID]
) -> None:
    wanted = set(server_ids)
    owned = set(
        (
            await db.scalars(
                select(ToolServer.id).where(
                    ToolServer.user_id == user_id, ToolServer.id.in_(wanted)
                )
            )
        ).all()
    )
    if owned != wanted:
        raise _not_found(AgentErrorCode.TOOL_SERVER_NOT_FOUND, "Tool server")
    await db.execute(delete(AgentToolServer).where(AgentToolServer.agent_id == agent_id))
    for server_id in sorted(wanted):
        db.add(AgentToolServer(agent_id=agent_id, tool_server_id=server_id))


async def _set_members(
    db: AsyncSession, user_id: uuid.UUID, agent_id: uuid.UUID, member_ids: list[uuid.UUID]
) -> None:
    wanted = set(member_ids)
    if agent_id in wanted:
        raise HTTPException(
            status.HTTP_422_UNPROCESSABLE_CONTENT, "An agent can't be in its own team"
        )
    owned = set(
        (
            await db.scalars(select(Agent.id).where(Agent.user_id == user_id, Agent.id.in_(wanted)))
        ).all()
    )
    if owned != wanted:
        raise _not_found(AgentErrorCode.AGENT_NOT_FOUND, "Team member")
    await db.execute(delete(AgentMember).where(AgentMember.agent_id == agent_id))
    for member_id in sorted(wanted):
        db.add(AgentMember(agent_id=agent_id, member_id=member_id))


@agents_router.get("")
async def list_agents(session: CurrentSession, db: Database) -> list[AgentResponse]:
    agents = (
        await db.scalars(
            select(Agent).where(Agent.user_id == session.user_id).order_by(Agent.created_at)
        )
    ).all()
    return await _agent_responses(db, list(agents))


@agents_router.post("", status_code=status.HTTP_201_CREATED)
async def create_agent(
    body: CreateAgentRequest, session: CurrentSession, db: Database
) -> AgentResponse:
    count = await db.scalar(
        select(func.count()).select_from(Agent).where(Agent.user_id == session.user_id)
    )
    if (count or 0) >= MAX_AGENTS_PER_PERSON:
        raise _error(
            status.HTTP_409_CONFLICT,
            AgentErrorCode.TOO_MANY_AGENTS,
            f"At most {MAX_AGENTS_PER_PERSON} agents",
        )
    agent = Agent(
        user_id=session.user_id,
        name=body.name,
        instructions=body.instructions,
        provider=body.provider.value,
        model=body.model,
        monthly_token_budget=body.monthly_token_budget,
        search_chats=body.search_chats,
    )
    db.add(agent)
    await db.flush()
    await _set_servers(db, session.user_id, agent.id, body.tool_server_ids)
    await _set_members(db, session.user_id, agent.id, body.member_ids)
    await db.commit()
    return (await _agent_responses(db, [agent]))[0]


@agents_router.get("/{agent_id}")
async def get_agent(agent_id: uuid.UUID, session: CurrentSession, db: Database) -> AgentResponse:
    agent = await _owned_agent(db, session.user_id, agent_id)
    return (await _agent_responses(db, [agent]))[0]


@agents_router.patch("/{agent_id}")
async def update_agent(
    agent_id: uuid.UUID, body: UpdateAgentRequest, session: CurrentSession, db: Database
) -> AgentResponse:
    agent = await _owned_agent(db, session.user_id, agent_id)
    if body.provider is not None and body.model is None:
        raise HTTPException(
            status.HTTP_422_UNPROCESSABLE_CONTENT, "Changing the provider needs a model"
        )
    for field in ("name", "instructions", "model", "monthly_token_budget", "search_chats"):
        value = getattr(body, field)
        if value is not None:
            setattr(agent, field, value)
    if body.provider is not None:
        agent.provider = body.provider.value
    if body.tool_server_ids is not None:
        await _set_servers(db, session.user_id, agent.id, body.tool_server_ids)
    if body.member_ids is not None:
        await _set_members(db, session.user_id, agent.id, body.member_ids)
    agent.updated_at = func.now()
    await db.commit()
    await db.refresh(agent)
    return (await _agent_responses(db, [agent]))[0]


@agents_router.delete("/{agent_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_agent(
    request: Request, agent_id: uuid.UUID, session: CurrentSession, db: Database
) -> None:
    agent = await _owned_agent(db, session.user_id, agent_id)
    runner: AgentRunner = request.app.state.agent_runner
    run_ids = (await db.scalars(select(Run.id).where(Run.agent_id == agent.id))).all()
    for run_id in run_ids:
        await runner.stop(run_id)
    await db.delete(agent)
    await db.commit()


# ----- Runs -----


class PendingCall(BaseModel):
    id: str
    title: str
    arguments: str


class StepResponse(BaseModel):
    id: int
    kind: str
    status: StepStatus
    title: str
    detail: str
    result: str | None
    # For a step that asked a team member: the member's run, to show its steps.
    child_run_id: uuid.UUID | None
    created_at: datetime


class RunResponse(BaseModel):
    id: uuid.UUID
    agent_id: uuid.UUID
    agent_name: str
    task: str
    status: RunStatus
    error_code: str | None
    answer: str | None
    pending_approval: list[PendingCall]
    model_calls: int
    input_tokens: int
    output_tokens: int
    created_at: datetime
    updated_at: datetime
    finished_at: datetime | None
    # Set for a team member's run: the run of the lead that asked it.
    parent_run_id: uuid.UUID | None


class RunDetailResponse(RunResponse):
    steps: list[StepResponse]


class StartRunRequest(BaseModel):
    task: str

    @field_validator("task")
    @classmethod
    def _task(cls, value: str) -> str:
        value = _no_nul(value).strip()
        if not 1 <= len(value) <= MAX_TASK_CHARACTERS:
            raise ValueError(f"Task must be 1 to {MAX_TASK_CHARACTERS} characters")
        return value


class ApprovalRequest(BaseModel):
    approved: bool


def _run_response(run: Run, agent_name: str) -> RunResponse:
    return RunResponse(
        id=run.id,
        agent_id=run.agent_id,
        agent_name=agent_name,
        task=run.task,
        status=RunStatus(run.status),
        error_code=run.error_code,
        answer=run.answer,
        pending_approval=[PendingCall(**c) for c in run.pending_approval or []]
        if run.status == RunStatus.WAITING
        else [],
        model_calls=run.model_calls,
        input_tokens=run.input_tokens,
        output_tokens=run.output_tokens,
        created_at=run.created_at,
        updated_at=run.updated_at,
        finished_at=run.finished_at,
        parent_run_id=run.parent_run_id,
    )


async def _owned_run(db: AsyncSession, user_id: uuid.UUID, run_id: uuid.UUID) -> tuple[Run, str]:
    row = (
        await db.execute(
            select(Run, Agent.name)
            .join(Agent, Agent.id == Run.agent_id)
            .where(Run.id == run_id, Run.user_id == user_id)
        )
    ).first()
    if row is None:
        raise _not_found(AgentErrorCode.RUN_NOT_FOUND, "Run")
    return row[0], row[1]


async def _detail(db: AsyncSession, run: Run, agent_name: str) -> RunDetailResponse:
    steps = (
        await db.scalars(select(RunStep).where(RunStep.run_id == run.id).order_by(RunStep.id))
    ).all()
    return RunDetailResponse(
        **_run_response(run, agent_name).model_dump(),
        steps=[
            StepResponse(
                id=s.id,
                kind=s.kind,
                status=StepStatus(s.status),
                title=s.title,
                detail=s.detail,
                result=s.result,
                child_run_id=s.child_run_id,
                created_at=s.created_at,
            )
            for s in steps
        ],
    )


async def _check_can_work(db: AsyncSession, user_id: uuid.UUID, agent: Agent) -> None:
    working = await db.scalar(
        select(func.count())
        .select_from(Run)
        .where(
            Run.user_id == user_id,
            Run.status == RunStatus.RUNNING.value,
            # A team counts once: its members work inside the lead's run.
            Run.parent_run_id.is_(None),
        )
    )
    if (working or 0) >= MAX_ACTIVE_RUNS_PER_PERSON:
        raise _error(
            status.HTTP_409_CONFLICT,
            AgentErrorCode.TOO_MANY_RUNS,
            f"At most {MAX_ACTIVE_RUNS_PER_PERSON} runs can work at once",
        )
    has_key = await db.scalar(
        select(ProviderKey.id).where(
            ProviderKey.user_id == user_id, ProviderKey.provider == agent.provider
        )
    )
    if has_key is None:
        raise _error(
            status.HTTP_409_CONFLICT, AgentErrorCode.KEY_MISSING, "Add a key for this provider"
        )
    used = (await tokens_this_month(db, [agent.id])).get(agent.id, 0)
    if used >= agent.monthly_token_budget:
        raise _error(
            status.HTTP_409_CONFLICT,
            AgentErrorCode.BUDGET_REACHED,
            "This agent has used its budget for this month",
        )


@agents_router.post("/{agent_id}/runs", status_code=status.HTTP_201_CREATED, dependencies=Limited)
async def start_run(
    request: Request,
    agent_id: uuid.UUID,
    body: StartRunRequest,
    session: CurrentSession,
    db: Database,
) -> RunDetailResponse:
    agent = await _owned_agent(db, session.user_id, agent_id)
    await _check_can_work(db, session.user_id, agent)
    run = Run(user_id=session.user_id, agent_id=agent.id, task=body.task)
    db.add(run)
    await db.commit()
    request.app.state.agent_runner.start(request.app.state, run.id, body.task)
    return await _detail(db, run, agent.name)


@runs_router.get("")
async def list_runs(
    session: CurrentSession,
    db: Database,
    agent_id: Annotated[uuid.UUID | None, Query()] = None,
) -> list[RunResponse]:
    query = (
        select(Run, Agent.name)
        .join(Agent, Agent.id == Run.agent_id)
        .where(Run.user_id == session.user_id, Run.parent_run_id.is_(None))
    )
    if agent_id is not None:
        query = query.where(Run.agent_id == agent_id)
    rows = (await db.execute(query.order_by(Run.created_at.desc()).limit(_RUNS_PAGE))).all()
    return [_run_response(run, name) for run, name in rows]


@runs_router.get("/{run_id}")
async def get_run(run_id: uuid.UUID, session: CurrentSession, db: Database) -> RunDetailResponse:
    run, name = await _owned_run(db, session.user_id, run_id)
    return await _detail(db, run, name)


@runs_router.post("/{run_id}/approval", dependencies=Limited)
async def answer_approval(
    request: Request,
    run_id: uuid.UUID,
    body: ApprovalRequest,
    session: CurrentSession,
    db: Database,
) -> RunDetailResponse:
    user_id = session.user_id
    run, name = await _owned_run(db, user_id, run_id)
    if run.status != RunStatus.WAITING:
        raise _error(status.HTTP_409_CONFLICT, AgentErrorCode.NOT_WAITING, "Nothing is waiting")
    agent = await _owned_agent(db, user_id, run.agent_id)
    if body.approved:
        await _check_can_work(db, user_id, agent)
    decisions = {call["id"]: body.approved for call in run.pending_approval or []}
    # Only one answer wins, even if two arrive together.
    changed = await db.execute(
        update(Run)
        .where(Run.id == run_id, Run.status == RunStatus.WAITING.value)
        .values(status=RunStatus.RUNNING.value, pending_approval=None)
    )
    if changed.rowcount != 1:
        raise _error(status.HTTP_409_CONFLICT, AgentErrorCode.NOT_WAITING, "Nothing is waiting")
    await db.execute(
        update(RunStep)
        .where(RunStep.run_id == run_id, RunStep.status == StepStatus.WAITING.value)
        .values(status=(StepStatus.RUNNING if body.approved else StepStatus.DECLINED).value)
    )
    await db.commit()
    request.app.state.agent_runner.resume(request.app.state, run_id, decisions)
    db.expire_all()
    run, name = await _owned_run(db, user_id, run_id)
    return await _detail(db, run, name)


@runs_router.post("/{run_id}/stop")
async def stop_run(
    request: Request, run_id: uuid.UUID, session: CurrentSession, db: Database
) -> RunDetailResponse:
    """Stops a run. Stopping one that has ended changes nothing.

    Stopping a team member's run stops the whole team, since the member works inside its lead's run.
    """
    user_id = session.user_id
    run, _ = await _owned_run(db, user_id, run_id)
    lead_id = run.parent_run_id or run_id
    runner: AgentRunner = request.app.state.agent_runner
    if runner.is_working(lead_id):
        await runner.stop(lead_id)
    # A run waiting for approval, or one this process isn't working on, is closed here.
    team = select(Run.id).where((Run.id == lead_id) | (Run.parent_run_id == lead_id))
    await db.execute(
        update(Run)
        .where(
            Run.id.in_(team),
            Run.status.in_([RunStatus.WAITING.value, RunStatus.RUNNING.value]),
        )
        .values(status=RunStatus.STOPPED.value, pending_approval=None, finished_at=func.now())
    )
    await db.execute(
        update(RunStep)
        .where(
            RunStep.run_id.in_(team),
            RunStep.status.in_([StepStatus.WAITING.value, StepStatus.RUNNING.value]),
        )
        .values(status=StepStatus.DECLINED.value)
    )
    await db.commit()
    db.expire_all()
    run, name = await _owned_run(db, user_id, run_id)
    return await _detail(db, run, name)


@runs_router.delete("/{run_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_run(
    request: Request, run_id: uuid.UUID, session: CurrentSession, db: Database
) -> None:
    run, _ = await _owned_run(db, session.user_id, run_id)
    if run.parent_run_id is not None:
        raise _error(
            status.HTTP_409_CONFLICT,
            AgentErrorCode.PART_OF_TEAM_RUN,
            "Delete the lead's run instead",
        )
    if run.status == RunStatus.RUNNING or request.app.state.agent_runner.is_working(run_id):
        raise _error(status.HTTP_409_CONFLICT, AgentErrorCode.RUN_IN_PROGRESS, "Stop the run first")
    # Its steps and saved state go with it.
    await db.delete(run)
    await db.commit()


@approvals_router.get("")
async def list_approvals(session: CurrentSession, db: Database) -> list[RunResponse]:
    rows = (
        await db.execute(
            select(Run, Agent.name)
            .join(Agent, Agent.id == Run.agent_id)
            .where(Run.user_id == session.user_id, Run.status == RunStatus.WAITING.value)
            .order_by(Run.updated_at)
        )
    ).all()
    return [_run_response(run, name) for run, name in rows]
