"""add agents and runs

Revision ID: 0004
Revises: 0003
Create Date: 2026-12-06 13:00:00.000000

"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

# revision identifiers, used by Alembic.
revision: str = '0004'
down_revision: Union[str, Sequence[str], None] = '0003'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    """Upgrade schema."""
    op.create_table('agents',
    sa.Column('id', sa.Uuid(), nullable=False),
    sa.Column('user_id', sa.Uuid(), nullable=False),
    sa.Column('name', sa.Text(), nullable=False),
    sa.Column('instructions', sa.Text(), nullable=False),
    sa.Column('provider', sa.Text(), nullable=False),
    sa.Column('model', sa.Text(), nullable=False),
    sa.Column('monthly_token_budget', sa.Integer(), nullable=False),
    sa.Column('search_chats', sa.Boolean(), nullable=False),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint("provider IN ('anthropic', 'google', 'openai')", name=op.f('ck_agents_provider_known')),
    sa.CheckConstraint('char_length(name) BETWEEN 1 AND 60', name=op.f('ck_agents_name_length')),
    sa.CheckConstraint('monthly_token_budget > 0', name=op.f('ck_agents_budget_positive')),
    sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_agents_user_id_users'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('id', name=op.f('pk_agents'))
    )
    op.create_index('ix_agents_user_id', 'agents', ['user_id'], unique=False)
    op.create_table('tool_servers',
    sa.Column('id', sa.Uuid(), nullable=False),
    sa.Column('user_id', sa.Uuid(), nullable=False),
    sa.Column('name', sa.Text(), nullable=False),
    sa.Column('url', sa.Text(), nullable=False),
    sa.Column('encrypted_token', sa.LargeBinary(), nullable=True),
    sa.Column('wrapped_data_key', sa.LargeBinary(), nullable=True),
    sa.Column('master_key_version', sa.Integer(), nullable=True),
    sa.Column('ask_first', sa.Boolean(), nullable=False),
    sa.Column('tools', postgresql.JSONB(astext_type=sa.Text()), nullable=False),
    sa.Column('tools_checked_at', sa.DateTime(timezone=True), nullable=True),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint('(encrypted_token IS NULL) = (wrapped_data_key IS NULL) AND (encrypted_token IS NULL) = (master_key_version IS NULL)', name=op.f('ck_tool_servers_token_shape')),
    sa.CheckConstraint('char_length(name) BETWEEN 1 AND 60', name=op.f('ck_tool_servers_name_length')),
    sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_tool_servers_user_id_users'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('id', name=op.f('pk_tool_servers'))
    )
    op.create_index('ix_tool_servers_user_id', 'tool_servers', ['user_id'], unique=False)
    op.create_table('agent_tool_servers',
    sa.Column('agent_id', sa.Uuid(), nullable=False),
    sa.Column('tool_server_id', sa.Uuid(), nullable=False),
    sa.ForeignKeyConstraint(['agent_id'], ['agents.id'], name=op.f('fk_agent_tool_servers_agent_id_agents'), ondelete='CASCADE'),
    sa.ForeignKeyConstraint(['tool_server_id'], ['tool_servers.id'], name=op.f('fk_agent_tool_servers_tool_server_id_tool_servers'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('agent_id', 'tool_server_id', name=op.f('pk_agent_tool_servers'))
    )
    op.create_table('runs',
    sa.Column('id', sa.Uuid(), nullable=False),
    sa.Column('user_id', sa.Uuid(), nullable=False),
    sa.Column('agent_id', sa.Uuid(), nullable=False),
    sa.Column('task', sa.Text(), nullable=False),
    sa.Column('status', sa.Text(), nullable=False),
    sa.Column('error_code', sa.Text(), nullable=True),
    sa.Column('answer', sa.Text(), nullable=True),
    sa.Column('pending_approval', postgresql.JSONB(astext_type=sa.Text()), nullable=True),
    sa.Column('model_calls', sa.Integer(), nullable=False),
    sa.Column('input_tokens', sa.Integer(), nullable=False),
    sa.Column('output_tokens', sa.Integer(), nullable=False),
    sa.Column('seconds_worked', sa.Integer(), nullable=False),
    sa.Column('finished_at', sa.DateTime(timezone=True), nullable=True),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint("status IN ('running', 'waiting', 'done', 'failed', 'stopped')", name=op.f('ck_runs_status_known')),
    sa.CheckConstraint('input_tokens >= 0 AND output_tokens >= 0', name=op.f('ck_runs_tokens_not_negative')),
    sa.ForeignKeyConstraint(['agent_id'], ['agents.id'], name=op.f('fk_runs_agent_id_agents'), ondelete='CASCADE'),
    sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_runs_user_id_users'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('id', name=op.f('pk_runs'))
    )
    op.create_index('ix_runs_agent_id_created_at', 'runs', ['agent_id', 'created_at'], unique=False)
    op.create_index('ix_runs_status', 'runs', ['status'], unique=False)
    op.create_index('ix_runs_user_id_created_at', 'runs', ['user_id', 'created_at'], unique=False)
    op.create_table('agent_checkpoint_blobs',
    sa.Column('run_id', sa.Uuid(), nullable=False),
    sa.Column('checkpoint_ns', sa.Text(), nullable=False),
    sa.Column('channel', sa.Text(), nullable=False),
    sa.Column('version', sa.Text(), nullable=False),
    sa.Column('value_type', sa.Text(), nullable=False),
    sa.Column('value', sa.LargeBinary(), nullable=False),
    sa.ForeignKeyConstraint(['run_id'], ['runs.id'], name=op.f('fk_agent_checkpoint_blobs_run_id_runs'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('run_id', 'checkpoint_ns', 'channel', 'version', name=op.f('pk_agent_checkpoint_blobs'))
    )
    op.create_table('agent_checkpoint_writes',
    sa.Column('run_id', sa.Uuid(), nullable=False),
    sa.Column('checkpoint_ns', sa.Text(), nullable=False),
    sa.Column('checkpoint_id', sa.Text(), nullable=False),
    sa.Column('task_id', sa.Text(), nullable=False),
    sa.Column('idx', sa.Integer(), nullable=False),
    sa.Column('channel', sa.Text(), nullable=False),
    sa.Column('value_type', sa.Text(), nullable=False),
    sa.Column('value', sa.LargeBinary(), nullable=False),
    sa.Column('task_path', sa.Text(), nullable=False),
    sa.ForeignKeyConstraint(['run_id'], ['runs.id'], name=op.f('fk_agent_checkpoint_writes_run_id_runs'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('run_id', 'checkpoint_ns', 'checkpoint_id', 'task_id', 'idx', name=op.f('pk_agent_checkpoint_writes'))
    )
    op.create_table('agent_checkpoints',
    sa.Column('run_id', sa.Uuid(), nullable=False),
    sa.Column('checkpoint_ns', sa.Text(), nullable=False),
    sa.Column('checkpoint_id', sa.Text(), nullable=False),
    sa.Column('parent_checkpoint_id', sa.Text(), nullable=True),
    sa.Column('checkpoint_type', sa.Text(), nullable=False),
    sa.Column('checkpoint', sa.LargeBinary(), nullable=False),
    sa.Column('metadata_type', sa.Text(), nullable=False),
    sa.Column('checkpoint_metadata', sa.LargeBinary(), nullable=False),
    sa.ForeignKeyConstraint(['run_id'], ['runs.id'], name=op.f('fk_agent_checkpoints_run_id_runs'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('run_id', 'checkpoint_ns', 'checkpoint_id', name=op.f('pk_agent_checkpoints'))
    )
    op.create_table('run_steps',
    sa.Column('id', sa.BigInteger(), autoincrement=True, nullable=False),
    sa.Column('run_id', sa.Uuid(), nullable=False),
    sa.Column('key', sa.Text(), nullable=False),
    sa.Column('kind', sa.Text(), nullable=False),
    sa.Column('status', sa.Text(), nullable=False),
    sa.Column('title', sa.Text(), nullable=False),
    sa.Column('detail', sa.Text(), nullable=False),
    sa.Column('result', sa.Text(), nullable=True),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint("kind IN ('thought', 'tool', 'answer')", name=op.f('ck_run_steps_kind_known')),
    sa.CheckConstraint("status IN ('running', 'waiting', 'done', 'declined', 'failed')", name=op.f('ck_run_steps_status_known')),
    sa.ForeignKeyConstraint(['run_id'], ['runs.id'], name=op.f('fk_run_steps_run_id_runs'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('id', name=op.f('pk_run_steps')),
    sa.UniqueConstraint('run_id', 'key', name='uq_run_steps_run_id_key')
    )
    op.add_column('usage_events', sa.Column('agent_id', sa.Uuid(), nullable=True))
    op.add_column('usage_events', sa.Column('run_id', sa.Uuid(), nullable=True))
    op.create_index('ix_usage_events_agent_id_created_at', 'usage_events', ['agent_id', 'created_at'], unique=False)
    op.create_foreign_key(op.f('fk_usage_events_agent_id_agents'), 'usage_events', 'agents', ['agent_id'], ['id'], ondelete='SET NULL')
    op.create_foreign_key(op.f('fk_usage_events_run_id_runs'), 'usage_events', 'runs', ['run_id'], ['id'], ondelete='SET NULL')


def downgrade() -> None:
    """Downgrade schema."""
    op.drop_constraint(op.f('fk_usage_events_run_id_runs'), 'usage_events', type_='foreignkey')
    op.drop_constraint(op.f('fk_usage_events_agent_id_agents'), 'usage_events', type_='foreignkey')
    op.drop_index('ix_usage_events_agent_id_created_at', table_name='usage_events')
    op.drop_column('usage_events', 'run_id')
    op.drop_column('usage_events', 'agent_id')
    op.drop_table('run_steps')
    op.drop_table('agent_checkpoints')
    op.drop_table('agent_checkpoint_writes')
    op.drop_table('agent_checkpoint_blobs')
    op.drop_index('ix_runs_user_id_created_at', table_name='runs')
    op.drop_index('ix_runs_status', table_name='runs')
    op.drop_index('ix_runs_agent_id_created_at', table_name='runs')
    op.drop_table('runs')
    op.drop_table('agent_tool_servers')
    op.drop_index('ix_tool_servers_user_id', table_name='tool_servers')
    op.drop_table('tool_servers')
    op.drop_index('ix_agents_user_id', table_name='agents')
    op.drop_table('agents')
