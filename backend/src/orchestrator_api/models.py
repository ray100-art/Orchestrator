"""Database tables. Change these together with a new migration in ``migrations/versions``."""

import uuid
from datetime import datetime
from enum import StrEnum

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    DateTime,
    ForeignKey,
    ForeignKeyConstraint,
    Index,
    Integer,
    LargeBinary,
    MetaData,
    Text,
    UniqueConstraint,
    func,
    text,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Provider(StrEnum):
    ANTHROPIC = "anthropic"
    GOOGLE = "google"
    OPENAI = "openai"
    # These speak OpenAI's Chat Completions format. See compatible_providers.py.
    GROQ = "groq"
    OPENROUTER = "openrouter"
    DEEPSEEK = "deepseek"
    MISTRAL = "mistral"
    XAI = "xai"


class ProviderKeyStatus(StrEnum):
    UNCHECKED = "unchecked"
    VALID = "valid"
    INVALID = "invalid"


def _one_of(column: str, values: type[StrEnum]) -> str:
    allowed = ", ".join(f"'{value.value}'" for value in values)
    return f"{column} IN ({allowed})"


class Base(DeclarativeBase):
    # Predictable constraint names, so later migrations can refer to them.
    metadata = MetaData(
        naming_convention={
            "ix": "ix_%(column_0_label)s",
            "uq": "uq_%(table_name)s_%(column_0_name)s",
            "ck": "ck_%(table_name)s_%(constraint_name)s",
            "fk": "fk_%(table_name)s_%(column_0_name)s_%(referred_table_name)s",
            "pk": "pk_%(table_name)s",
        }
    )
    # Load database-set values on write, because async sessions can't load them later on access.
    __mapper_args__ = {"eager_defaults": True}


class _TimestampMixin:
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), server_default=func.now(), onupdate=func.now()
    )


class User(_TimestampMixin, Base):
    __tablename__ = "users"

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    # Google's permanent ID for the person. Emails can change, so they aren't used as identity.
    google_subject: Mapped[str] = mapped_column(Text, unique=True)
    email: Mapped[str] = mapped_column(Text)
    name: Mapped[str | None] = mapped_column(Text)


class Session(Base):
    __tablename__ = "sessions"

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("users.id", ondelete="CASCADE"), index=True
    )
    # Only a hash is stored, so a database leak doesn't reveal usable refresh tokens.
    refresh_token_hash: Mapped[bytes] = mapped_column(LargeBinary, unique=True)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    revoked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class ImportSource(StrEnum):
    CHATGPT = "chatgpt"
    CLAUDE = "claude"


class MessageRole(StrEnum):
    USER = "user"
    ASSISTANT = "assistant"


class MessageStatus(StrEnum):
    # Only replies stream. Saving must always end in one of the other states.
    STREAMING = "streaming"
    COMPLETE = "complete"
    STOPPED = "stopped"
    FAILED = "failed"


class ProviderKey(_TimestampMixin, Base):
    __tablename__ = "provider_keys"
    __table_args__ = (
        # This constraint's index also serves lookups by user_id.
        UniqueConstraint("user_id", "provider", name="uq_provider_keys_user_id_provider"),
        CheckConstraint(_one_of("provider", Provider), name="provider_known"),
        CheckConstraint(_one_of("status", ProviderKeyStatus), name="status_known"),
        CheckConstraint("char_length(last_four) = 4", name="last_four_length"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    provider: Mapped[str] = mapped_column(Text)
    # These three hold a vault.EncryptedSecret. Only the vault can read them.
    encrypted_key: Mapped[bytes] = mapped_column(LargeBinary)
    wrapped_data_key: Mapped[bytes] = mapped_column(LargeBinary)
    master_key_version: Mapped[int] = mapped_column(Integer)
    last_four: Mapped[str] = mapped_column(Text)
    status: Mapped[str] = mapped_column(Text, default=ProviderKeyStatus.UNCHECKED.value)
    last_checked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class Chat(_TimestampMixin, Base):
    __tablename__ = "chats"
    __table_args__ = (
        CheckConstraint(_one_of("provider", Provider), name="provider_known"),
        CheckConstraint("char_length(title) BETWEEN 1 AND 200", name="title_length"),
        # The version being shown must be a message of this same chat. Deleting that message is
        # refused while it's shown, and deleting the chat removes both together.
        ForeignKeyConstraint(
            ["id", "active_message_id"],
            ["messages.chat_id", "messages.id"],
            name="fk_chats_active_message_messages",
            use_alter=True,
        ),
        Index("ix_chats_user_id_updated_at", "user_id", "updated_at"),
        CheckConstraint(
            f"imported_from IS NULL OR {_one_of('imported_from', ImportSource)}",
            name="imported_from_known",
        ),
        CheckConstraint("(imported_from IS NULL) = (source_id IS NULL)", name="import_shape"),
        # Importing the same export again finds the chats it already added.
        UniqueConstraint(
            "user_id", "imported_from", "source_id", name="uq_chats_user_id_imported_from_source_id"
        ),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    title: Mapped[str] = mapped_column(Text)
    # What the next message uses. Each reply also records what actually answered it.
    provider: Mapped[str] = mapped_column(Text)
    model: Mapped[str] = mapped_column(Text)
    # The last message of the version being shown. Null until the first message.
    active_message_id: Mapped[uuid.UUID | None] = mapped_column()
    # Set for chats brought in from another app's export: which app, and its ID for the chat.
    imported_from: Mapped[str | None] = mapped_column(Text)
    source_id: Mapped[str | None] = mapped_column(Text)


class Message(Base):
    """A node in a chat's tree. Regenerating or editing adds a sibling, never overwrites."""

    __tablename__ = "messages"
    __table_args__ = (
        # Lets other rows refer to a message together with its chat, as below and in chats.
        UniqueConstraint("chat_id", "id", name="uq_messages_chat_id_id"),
        # A parent must be in the same chat. Deleting a message deletes everything after it.
        ForeignKeyConstraint(
            ["chat_id", "parent_id"],
            ["messages.chat_id", "messages.id"],
            name="fk_messages_parent_messages",
            ondelete="CASCADE",
        ),
        CheckConstraint(_one_of("role", MessageRole), name="role_known"),
        CheckConstraint(_one_of("status", MessageStatus), name="status_known"),
        CheckConstraint(
            f"provider IS NULL OR {_one_of('provider', Provider)}", name="provider_known"
        ),
        # Only replies have a provider, a model and a status other than complete.
        CheckConstraint(
            "role = 'assistant' OR (provider IS NULL AND model IS NULL AND status = 'complete')",
            name="user_message_shape",
        ),
        CheckConstraint(
            "role = 'user' OR (provider IS NOT NULL AND model IS NOT NULL)",
            name="reply_has_provider",
        ),
        CheckConstraint(
            "(input_tokens IS NULL OR input_tokens >= 0)"
            " AND (output_tokens IS NULL OR output_tokens >= 0)",
            name="tokens_not_negative",
        ),
        Index("ix_messages_chat_id_created_at", "chat_id", "created_at"),
        # Full-text search. The simple dictionary doesn't stem, so every language works alike.
        Index(
            "ix_messages_content_search",
            text("to_tsvector('simple'::regconfig, content)"),
            postgresql_using="gin",
        ),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    chat_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("chats.id", ondelete="CASCADE"))
    parent_id: Mapped[uuid.UUID | None] = mapped_column()
    role: Mapped[str] = mapped_column(Text)
    content: Mapped[str] = mapped_column(Text, default="")
    provider: Mapped[str | None] = mapped_column(Text)
    model: Mapped[str | None] = mapped_column(Text)
    status: Mapped[str] = mapped_column(Text, default=MessageStatus.COMPLETE.value)
    # A fixed code, such as "rate_limited", never the provider's own error text.
    error_code: Mapped[str | None] = mapped_column(Text)
    input_tokens: Mapped[int | None] = mapped_column(Integer)
    output_tokens: Mapped[int | None] = mapped_column(Integer)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class UsageEvent(Base):
    """Tokens used by one provider call. Kept if its chat is deleted, so monthly totals add up."""

    __tablename__ = "usage_events"
    __table_args__ = (
        CheckConstraint(_one_of("provider", Provider), name="provider_known"),
        CheckConstraint("input_tokens >= 0 AND output_tokens >= 0", name="tokens_not_negative"),
        Index("ix_usage_events_user_id_created_at", "user_id", "created_at"),
        Index("ix_usage_events_agent_id_created_at", "agent_id", "created_at"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    message_id: Mapped[uuid.UUID | None] = mapped_column(
        ForeignKey("messages.id", ondelete="SET NULL")
    )
    # Set for an agent's model calls, so its monthly budget can be counted.
    agent_id: Mapped[uuid.UUID | None] = mapped_column(ForeignKey("agents.id", ondelete="SET NULL"))
    run_id: Mapped[uuid.UUID | None] = mapped_column(ForeignKey("runs.id", ondelete="SET NULL"))
    provider: Mapped[str] = mapped_column(Text)
    model: Mapped[str] = mapped_column(Text)
    input_tokens: Mapped[int] = mapped_column(Integer)
    output_tokens: Mapped[int] = mapped_column(Integer)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class RunStatus(StrEnum):
    RUNNING = "running"
    # Paused until the person approves or declines tool calls.
    WAITING = "waiting"
    DONE = "done"
    FAILED = "failed"
    STOPPED = "stopped"


class StepKind(StrEnum):
    # What the model said on the way, before using tools.
    THOUGHT = "thought"
    TOOL = "tool"
    ANSWER = "answer"


class StepStatus(StrEnum):
    RUNNING = "running"
    WAITING = "waiting"
    DONE = "done"
    DECLINED = "declined"
    FAILED = "failed"


class AutomationTrigger(StrEnum):
    SCHEDULE = "schedule"
    WEBHOOK = "webhook"


class ToolServer(_TimestampMixin, Base):
    """An MCP server a person added. Its tools are listed when it's added or refreshed."""

    __tablename__ = "tool_servers"
    __table_args__ = (
        CheckConstraint("char_length(name) BETWEEN 1 AND 60", name="name_length"),
        CheckConstraint(
            "(encrypted_token IS NULL) = (wrapped_data_key IS NULL)"
            " AND (encrypted_token IS NULL) = (master_key_version IS NULL)",
            name="token_shape",
        ),
        Index("ix_tool_servers_user_id", "user_id"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    name: Mapped[str] = mapped_column(Text)
    url: Mapped[str] = mapped_column(Text)
    # An optional bearer token, held like provider keys: only the vault can read it.
    encrypted_token: Mapped[bytes | None] = mapped_column(LargeBinary)
    wrapped_data_key: Mapped[bytes | None] = mapped_column(LargeBinary)
    master_key_version: Mapped[int | None] = mapped_column(Integer)
    # Tools on this server run only after the person approves each call.
    ask_first: Mapped[bool] = mapped_column(Boolean, default=True)
    # The tools last listed: name, description and input schema of each.
    tools: Mapped[list] = mapped_column(JSONB, default=list)
    tools_checked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class Agent(_TimestampMixin, Base):
    __tablename__ = "agents"
    __table_args__ = (
        CheckConstraint(_one_of("provider", Provider), name="provider_known"),
        CheckConstraint("char_length(name) BETWEEN 1 AND 60", name="name_length"),
        CheckConstraint("monthly_token_budget > 0", name="budget_positive"),
        Index("ix_agents_user_id", "user_id"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    name: Mapped[str] = mapped_column(Text)
    instructions: Mapped[str] = mapped_column(Text, default="")
    provider: Mapped[str] = mapped_column(Text)
    model: Mapped[str] = mapped_column(Text)
    # Input and output tokens together, counted from the start of each calendar month (UTC).
    monthly_token_budget: Mapped[int] = mapped_column(Integer)
    # Whether it may use the built-in search over the person's own chats.
    search_chats: Mapped[bool] = mapped_column(Boolean, default=False)


class AgentToolServer(Base):
    __tablename__ = "agent_tool_servers"

    agent_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("agents.id", ondelete="CASCADE"), primary_key=True
    )
    tool_server_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("tool_servers.id", ondelete="CASCADE"), primary_key=True
    )


class AgentMember(Base):
    """An agent in another agent's team. The lead can hand a member part of its task."""

    __tablename__ = "agent_members"
    __table_args__ = (CheckConstraint("agent_id <> member_id", name="not_self"),)

    agent_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("agents.id", ondelete="CASCADE"), primary_key=True
    )
    member_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("agents.id", ondelete="CASCADE"), primary_key=True
    )


class Automation(_TimestampMixin, Base):
    """A task an agent does when a trigger fires: on a schedule, or when a webhook is called."""

    __tablename__ = "automations"
    __table_args__ = (
        CheckConstraint(_one_of("trigger", AutomationTrigger), name="trigger_known"),
        CheckConstraint("char_length(name) BETWEEN 1 AND 60", name="name_length"),
        CheckConstraint("schedule_days BETWEEN 0 AND 127", name="days_valid"),
        CheckConstraint("schedule_minute BETWEEN 0 AND 1439", name="minute_valid"),
        Index("ix_automations_user_id", "user_id"),
        # The scheduler looks for automations that are due.
        Index("ix_automations_next_run_at", "next_run_at"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    agent_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("agents.id", ondelete="CASCADE"))
    name: Mapped[str] = mapped_column(Text)
    task: Mapped[str] = mapped_column(Text)
    enabled: Mapped[bool] = mapped_column(Boolean, default=True)
    trigger: Mapped[str] = mapped_column(Text)
    # For a schedule: the weekdays as bits (1 is Monday, 64 is Sunday), and the time of day in
    # minutes after midnight, in the person's timezone.
    schedule_days: Mapped[int] = mapped_column(Integer, default=0)
    schedule_minute: Mapped[int] = mapped_column(Integer, default=0)
    timezone: Mapped[str] = mapped_column(Text, default="UTC")
    # For a webhook: a hash of the secret in its address. The secret itself isn't kept.
    webhook_secret_hash: Mapped[bytes | None] = mapped_column(LargeBinary, unique=True)
    # When the schedule is next due, or null when nothing is scheduled.
    next_run_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    last_triggered_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    # Why the last trigger didn't start a run, as a fixed code, or null when it did.
    last_skip: Mapped[str | None] = mapped_column(Text)


class Run(_TimestampMixin, Base):
    """One task given to an agent. Its execution state is in the agent_checkpoint tables."""

    __tablename__ = "runs"
    __table_args__ = (
        CheckConstraint(_one_of("status", RunStatus), name="status_known"),
        CheckConstraint("input_tokens >= 0 AND output_tokens >= 0", name="tokens_not_negative"),
        Index("ix_runs_user_id_created_at", "user_id", "created_at"),
        Index("ix_runs_agent_id_created_at", "agent_id", "created_at"),
        Index("ix_runs_status", "status"),
        Index("ix_runs_automation_id_created_at", "automation_id", "created_at"),
        # Also finds a lead's member runs, by its first column.
        UniqueConstraint("parent_run_id", "parent_step_key", name="uq_runs_parent_step"),
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    agent_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("agents.id", ondelete="CASCADE"))
    task: Mapped[str] = mapped_column(Text)
    status: Mapped[str] = mapped_column(Text, default=RunStatus.RUNNING.value)
    # Why a run failed or stopped early, as a fixed code.
    error_code: Mapped[str | None] = mapped_column(Text)
    answer: Mapped[str | None] = mapped_column(Text)
    # The tool calls waiting for the person, while the status is waiting.
    pending_approval: Mapped[list | None] = mapped_column(JSONB)
    model_calls: Mapped[int] = mapped_column(Integer, default=0)
    input_tokens: Mapped[int] = mapped_column(Integer, default=0)
    output_tokens: Mapped[int] = mapped_column(Integer, default=0)
    # Seconds spent working, not counting time waiting for approval.
    seconds_worked: Mapped[int] = mapped_column(Integer, default=0)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    # Set for a team member's run: the lead's run, and the lead's step that asked for it.
    parent_run_id: Mapped[uuid.UUID | None] = mapped_column(
        ForeignKey("runs.id", ondelete="CASCADE")
    )
    parent_step_key: Mapped[str | None] = mapped_column(Text)
    # Set when an automation started the run.
    automation_id: Mapped[uuid.UUID | None] = mapped_column(
        ForeignKey("automations.id", ondelete="SET NULL")
    )


class RunStep(Base):
    """A step as the app shows it. ``key`` makes saving the same step twice harmless."""

    __tablename__ = "run_steps"
    __table_args__ = (
        CheckConstraint(_one_of("kind", StepKind), name="kind_known"),
        CheckConstraint(_one_of("status", StepStatus), name="status_known"),
        UniqueConstraint("run_id", "key", name="uq_run_steps_run_id_key"),
    )

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    run_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("runs.id", ondelete="CASCADE"))
    key: Mapped[str] = mapped_column(Text)
    kind: Mapped[str] = mapped_column(Text)
    status: Mapped[str] = mapped_column(Text)
    title: Mapped[str] = mapped_column(Text)
    # For a tool: the arguments sent. For a thought or answer: the text.
    detail: Mapped[str] = mapped_column(Text, default="")
    # For a tool: what came back.
    result: Mapped[str | None] = mapped_column(Text)
    # For a step that asked a team member: the member's run.
    child_run_id: Mapped[uuid.UUID | None] = mapped_column(
        ForeignKey("runs.id", ondelete="SET NULL")
    )
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), server_default=func.now(), onupdate=func.now()
    )


class AgentCheckpoint(Base):
    """LangGraph checkpoints for a run. The run's ID is LangGraph's thread ID."""

    __tablename__ = "agent_checkpoints"

    run_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("runs.id", ondelete="CASCADE"), primary_key=True
    )
    checkpoint_ns: Mapped[str] = mapped_column(Text, primary_key=True)
    checkpoint_id: Mapped[str] = mapped_column(Text, primary_key=True)
    parent_checkpoint_id: Mapped[str | None] = mapped_column(Text)
    checkpoint_type: Mapped[str] = mapped_column(Text)
    checkpoint: Mapped[bytes] = mapped_column(LargeBinary)
    metadata_type: Mapped[str] = mapped_column(Text)
    checkpoint_metadata: Mapped[bytes] = mapped_column(LargeBinary)


class AgentCheckpointBlob(Base):
    """A channel's value at one version, shared by the checkpoints that hold that version."""

    __tablename__ = "agent_checkpoint_blobs"

    run_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("runs.id", ondelete="CASCADE"), primary_key=True
    )
    checkpoint_ns: Mapped[str] = mapped_column(Text, primary_key=True)
    channel: Mapped[str] = mapped_column(Text, primary_key=True)
    version: Mapped[str] = mapped_column(Text, primary_key=True)
    value_type: Mapped[str] = mapped_column(Text)
    value: Mapped[bytes] = mapped_column(LargeBinary)


class AgentCheckpointWrite(Base):
    """Writes made by a step that hadn't finished when the checkpoint was saved."""

    __tablename__ = "agent_checkpoint_writes"

    run_id: Mapped[uuid.UUID] = mapped_column(
        ForeignKey("runs.id", ondelete="CASCADE"), primary_key=True
    )
    checkpoint_ns: Mapped[str] = mapped_column(Text, primary_key=True)
    checkpoint_id: Mapped[str] = mapped_column(Text, primary_key=True)
    task_id: Mapped[str] = mapped_column(Text, primary_key=True)
    idx: Mapped[int] = mapped_column(Integer, primary_key=True)
    channel: Mapped[str] = mapped_column(Text)
    value_type: Mapped[str] = mapped_column(Text)
    value: Mapped[bytes] = mapped_column(LargeBinary)
    task_path: Mapped[str] = mapped_column(Text, default="")
