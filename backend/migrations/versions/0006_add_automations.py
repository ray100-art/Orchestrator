"""add automations

Revision ID: 0006
Revises: 0005
Create Date: 2026-12-06 15:00:00.000000

"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa


# revision identifiers, used by Alembic.
revision: str = '0006'
down_revision: Union[str, Sequence[str], None] = '0005'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    """Upgrade schema."""
    op.create_table('automations',
    sa.Column('id', sa.Uuid(), nullable=False),
    sa.Column('user_id', sa.Uuid(), nullable=False),
    sa.Column('agent_id', sa.Uuid(), nullable=False),
    sa.Column('name', sa.Text(), nullable=False),
    sa.Column('task', sa.Text(), nullable=False),
    sa.Column('enabled', sa.Boolean(), nullable=False),
    sa.Column('trigger', sa.Text(), nullable=False),
    sa.Column('schedule_days', sa.Integer(), nullable=False),
    sa.Column('schedule_minute', sa.Integer(), nullable=False),
    sa.Column('timezone', sa.Text(), nullable=False),
    sa.Column('webhook_secret_hash', sa.LargeBinary(), nullable=True),
    sa.Column('next_run_at', sa.DateTime(timezone=True), nullable=True),
    sa.Column('last_triggered_at', sa.DateTime(timezone=True), nullable=True),
    sa.Column('last_skip', sa.Text(), nullable=True),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint("trigger IN ('schedule', 'webhook')", name=op.f('ck_automations_trigger_known')),
    sa.CheckConstraint('char_length(name) BETWEEN 1 AND 60', name=op.f('ck_automations_name_length')),
    sa.CheckConstraint('schedule_days BETWEEN 0 AND 127', name=op.f('ck_automations_days_valid')),
    sa.CheckConstraint('schedule_minute BETWEEN 0 AND 1439', name=op.f('ck_automations_minute_valid')),
    sa.ForeignKeyConstraint(['agent_id'], ['agents.id'], name=op.f('fk_automations_agent_id_agents'), ondelete='CASCADE'),
    sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_automations_user_id_users'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('id', name=op.f('pk_automations')),
    sa.UniqueConstraint('webhook_secret_hash', name=op.f('uq_automations_webhook_secret_hash'))
    )
    op.create_index('ix_automations_next_run_at', 'automations', ['next_run_at'], unique=False)
    op.create_index('ix_automations_user_id', 'automations', ['user_id'], unique=False)
    op.add_column('runs', sa.Column('automation_id', sa.Uuid(), nullable=True))
    op.create_index('ix_runs_automation_id_created_at', 'runs', ['automation_id', 'created_at'], unique=False)
    op.create_foreign_key(op.f('fk_runs_automation_id_automations'), 'runs', 'automations', ['automation_id'], ['id'], ondelete='SET NULL')


def downgrade() -> None:
    """Downgrade schema."""
    op.drop_constraint(op.f('fk_runs_automation_id_automations'), 'runs', type_='foreignkey')
    op.drop_index('ix_runs_automation_id_created_at', table_name='runs')
    op.drop_column('runs', 'automation_id')
    op.drop_index('ix_automations_user_id', table_name='automations')
    op.drop_index('ix_automations_next_run_at', table_name='automations')
    op.drop_table('automations')
