"""Saves LangGraph checkpoints in PostgreSQL through SQLAlchemy.

LangGraph's own Postgres saver uses psycopg, whose async mode doesn't run on Windows' default
event loop. This one uses the app's asyncpg engine and follows ``InMemorySaver`` from LangGraph
1.2: a checkpoint without its channel values, each channel's value stored once per version, and
the writes of steps that hadn't finished. LangGraph's thread ID is the run's ID, so everything
here is deleted with its run.

Only the async methods are provided; runs are always driven with ``ainvoke``.
"""

import uuid
from collections.abc import AsyncIterator, Sequence
from typing import Any

from langchain_core.runnables import RunnableConfig
from langgraph.checkpoint.base import (
    WRITES_IDX_MAP,
    BaseCheckpointSaver,
    ChannelVersions,
    Checkpoint,
    CheckpointMetadata,
    CheckpointTuple,
    get_checkpoint_id,
    get_checkpoint_metadata,
    writes_sort_key,
)
from sqlalchemy import delete, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from orchestrator_api.models import AgentCheckpoint, AgentCheckpointBlob, AgentCheckpointWrite


def _run_id(config: RunnableConfig) -> uuid.UUID:
    return uuid.UUID(str(config["configurable"]["thread_id"]))


def _namespace(config: RunnableConfig) -> str:
    return config["configurable"].get("checkpoint_ns", "")


class SqlCheckpointSaver(BaseCheckpointSaver[int]):
    def __init__(self, session_factory: async_sessionmaker[AsyncSession]) -> None:
        super().__init__()
        self._sessions = session_factory

    async def aget_tuple(self, config: RunnableConfig) -> CheckpointTuple | None:
        run_id = _run_id(config)
        namespace = _namespace(config)
        query = select(AgentCheckpoint).where(
            AgentCheckpoint.run_id == run_id, AgentCheckpoint.checkpoint_ns == namespace
        )
        if checkpoint_id := get_checkpoint_id(config):
            query = query.where(AgentCheckpoint.checkpoint_id == checkpoint_id)
        else:
            # Checkpoint IDs sort in the order they were made.
            query = query.order_by(AgentCheckpoint.checkpoint_id.desc()).limit(1)
        async with self._sessions() as db:
            row = await db.scalar(query)
            if row is None:
                return None
            return await self._tuple(db, row)

    async def alist(
        self,
        config: RunnableConfig | None,
        *,
        filter: dict[str, Any] | None = None,  # noqa: A002 (LangGraph's name)
        before: RunnableConfig | None = None,
        limit: int | None = None,
    ) -> AsyncIterator[CheckpointTuple]:
        if config is None:
            # Listing across every run isn't needed, and would cross people's data.
            raise ValueError("A run is needed to list its checkpoints")
        query = (
            select(AgentCheckpoint)
            .where(AgentCheckpoint.run_id == _run_id(config))
            .order_by(AgentCheckpoint.checkpoint_id.desc())
        )
        if "checkpoint_ns" in config["configurable"]:
            query = query.where(AgentCheckpoint.checkpoint_ns == _namespace(config))
        if checkpoint_id := get_checkpoint_id(config):
            query = query.where(AgentCheckpoint.checkpoint_id == checkpoint_id)
        if before is not None and (before_id := get_checkpoint_id(before)):
            query = query.where(AgentCheckpoint.checkpoint_id < before_id)
        async with self._sessions() as db:
            rows = (await db.scalars(query)).all()
            found = 0
            for row in rows:
                if limit is not None and found >= limit:
                    return
                item = await self._tuple(db, row)
                if filter and not all(item.metadata.get(k) == v for k, v in filter.items()):
                    continue
                found += 1
                yield item

    async def aput(
        self,
        config: RunnableConfig,
        checkpoint: Checkpoint,
        metadata: CheckpointMetadata,
        new_versions: ChannelVersions,
    ) -> RunnableConfig:
        run_id = _run_id(config)
        namespace = _namespace(config)
        saved = checkpoint.copy()
        values: dict[str, Any] = saved.pop("channel_values")  # type: ignore[misc]
        checkpoint_type, checkpoint_bytes = self.serde.dumps_typed(saved)
        metadata_type, metadata_bytes = self.serde.dumps_typed(
            get_checkpoint_metadata(config, metadata)
        )
        async with self._sessions() as db:
            for channel, version in new_versions.items():
                value_type, value = (
                    self.serde.dumps_typed(values[channel]) if channel in values else ("empty", b"")
                )
                await db.execute(
                    insert(AgentCheckpointBlob)
                    .values(
                        run_id=run_id,
                        checkpoint_ns=namespace,
                        channel=channel,
                        version=str(version),
                        value_type=value_type,
                        value=value,
                    )
                    .on_conflict_do_nothing()
                )
            await db.execute(
                insert(AgentCheckpoint)
                .values(
                    run_id=run_id,
                    checkpoint_ns=namespace,
                    checkpoint_id=checkpoint["id"],
                    parent_checkpoint_id=config["configurable"].get("checkpoint_id"),
                    checkpoint_type=checkpoint_type,
                    checkpoint=checkpoint_bytes,
                    metadata_type=metadata_type,
                    checkpoint_metadata=metadata_bytes,
                )
                .on_conflict_do_nothing()
            )
            await db.commit()
        return {
            "configurable": {
                "thread_id": str(run_id),
                "checkpoint_ns": namespace,
                "checkpoint_id": checkpoint["id"],
            }
        }

    async def aput_writes(
        self,
        config: RunnableConfig,
        writes: Sequence[tuple[str, Any]],
        task_id: str,
        task_path: str = "",
    ) -> None:
        run_id = _run_id(config)
        namespace = _namespace(config)
        checkpoint_id = config["configurable"]["checkpoint_id"]
        async with self._sessions() as db:
            for position, (channel, value) in enumerate(writes):
                idx = WRITES_IDX_MAP.get(channel, position)
                value_type, value_bytes = self.serde.dumps_typed(value)
                row = {
                    "run_id": run_id,
                    "checkpoint_ns": namespace,
                    "checkpoint_id": checkpoint_id,
                    "task_id": task_id,
                    "idx": idx,
                    "channel": channel,
                    "value_type": value_type,
                    "value": value_bytes,
                    "task_path": task_path,
                }
                statement = insert(AgentCheckpointWrite).values(**row)
                # Ordinary writes are kept as first saved; special ones (errors, interrupts and
                # resume values) are replaced, as InMemorySaver does.
                if idx >= 0:
                    statement = statement.on_conflict_do_nothing()
                else:
                    statement = statement.on_conflict_do_update(
                        index_elements=[
                            "run_id",
                            "checkpoint_ns",
                            "checkpoint_id",
                            "task_id",
                            "idx",
                        ],
                        set_={
                            "channel": channel,
                            "value_type": value_type,
                            "value": value_bytes,
                            "task_path": task_path,
                        },
                    )
                await db.execute(statement)
            await db.commit()

    async def adelete_thread(self, thread_id: str) -> None:
        run_id = uuid.UUID(str(thread_id))
        async with self._sessions() as db:
            for table in (AgentCheckpointWrite, AgentCheckpointBlob, AgentCheckpoint):
                await db.execute(delete(table).where(table.run_id == run_id))
            await db.commit()

    async def _tuple(self, db: AsyncSession, row: AgentCheckpoint) -> CheckpointTuple:
        checkpoint: Checkpoint = self.serde.loads_typed((row.checkpoint_type, row.checkpoint))
        versions = checkpoint["channel_versions"]
        values: dict[str, Any] = {}
        if versions:
            blobs = (
                await db.scalars(
                    select(AgentCheckpointBlob).where(
                        AgentCheckpointBlob.run_id == row.run_id,
                        AgentCheckpointBlob.checkpoint_ns == row.checkpoint_ns,
                        AgentCheckpointBlob.channel.in_(list(versions)),
                    )
                )
            ).all()
            wanted = {(channel, str(version)) for channel, version in versions.items()}
            for blob in blobs:
                if (blob.channel, blob.version) in wanted and blob.value_type != "empty":
                    values[blob.channel] = self.serde.loads_typed((blob.value_type, blob.value))
        writes = (
            await db.scalars(
                select(AgentCheckpointWrite).where(
                    AgentCheckpointWrite.run_id == row.run_id,
                    AgentCheckpointWrite.checkpoint_ns == row.checkpoint_ns,
                    AgentCheckpointWrite.checkpoint_id == row.checkpoint_id,
                )
            )
        ).all()
        ordered = sorted(writes, key=lambda w: writes_sort_key(w.task_path, w.task_id, w.idx))
        thread_id = str(row.run_id)
        return CheckpointTuple(
            config={
                "configurable": {
                    "thread_id": thread_id,
                    "checkpoint_ns": row.checkpoint_ns,
                    "checkpoint_id": row.checkpoint_id,
                }
            },
            checkpoint={**checkpoint, "channel_values": values},
            metadata=self.serde.loads_typed((row.metadata_type, row.checkpoint_metadata)),
            pending_writes=[
                (w.task_id, w.channel, self.serde.loads_typed((w.value_type, w.value)))
                for w in ordered
            ],
            parent_config=(
                {
                    "configurable": {
                        "thread_id": thread_id,
                        "checkpoint_ns": row.checkpoint_ns,
                        "checkpoint_id": row.parent_checkpoint_id,
                    }
                }
                if row.parent_checkpoint_id
                else None
            ),
        )
