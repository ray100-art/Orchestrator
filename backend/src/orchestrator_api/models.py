"""Database tables. Change these together with a new migration in ``migrations/versions``."""

import uuid
from datetime import datetime
from enum import StrEnum

from sqlalchemy import (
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
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Provider(StrEnum):
    ANTHROPIC = "anthropic"
    GOOGLE = "google"
    OPENAI = "openai"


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
    )

    id: Mapped[uuid.UUID] = mapped_column(primary_key=True, default=uuid.uuid4)
    user_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("users.id", ondelete="CASCADE"))
    message_id: Mapped[uuid.UUID | None] = mapped_column(
        ForeignKey("messages.id", ondelete="SET NULL")
    )
    provider: Mapped[str] = mapped_column(Text)
    model: Mapped[str] = mapped_column(Text)
    input_tokens: Mapped[int] = mapped_column(Integer)
    output_tokens: Mapped[int] = mapped_column(Integer)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
