"""add teams

Revision ID: 0005
Revises: 0004
Create Date: 2026-12-06 14:00:00.000000

"""
from typing import Sequence, Union

from alembic import op
import sqlalchemy as sa


# revision identifiers, used by Alembic.
revision: str = '0005'
down_revision: Union[str, Sequence[str], None] = '0004'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    """Upgrade schema."""
    op.create_table('agent_members',
    sa.Column('agent_id', sa.Uuid(), nullable=False),
    sa.Column('member_id', sa.Uuid(), nullable=False),
    sa.CheckConstraint('agent_id <> member_id', name=op.f('ck_agent_members_not_self')),
    sa.ForeignKeyConstraint(['agent_id'], ['agents.id'], name=op.f('fk_agent_members_agent_id_agents'), ondelete='CASCADE'),
    sa.ForeignKeyConstraint(['member_id'], ['agents.id'], name=op.f('fk_agent_members_member_id_agents'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('agent_id', 'member_id', name=op.f('pk_agent_members'))
    )
    op.add_column('run_steps', sa.Column('child_run_id', sa.Uuid(), nullable=True))
    op.create_foreign_key(op.f('fk_run_steps_child_run_id_runs'), 'run_steps', 'runs', ['child_run_id'], ['id'], ondelete='SET NULL')
    op.add_column('runs', sa.Column('parent_run_id', sa.Uuid(), nullable=True))
    op.add_column('runs', sa.Column('parent_step_key', sa.Text(), nullable=True))
    op.create_unique_constraint('uq_runs_parent_step', 'runs', ['parent_run_id', 'parent_step_key'])
    op.create_foreign_key(op.f('fk_runs_parent_run_id_runs'), 'runs', 'runs', ['parent_run_id'], ['id'], ondelete='CASCADE')


def downgrade() -> None:
    """Downgrade schema."""
    op.drop_constraint(op.f('fk_runs_parent_run_id_runs'), 'runs', type_='foreignkey')
    op.drop_constraint('uq_runs_parent_step', 'runs', type_='unique')
    op.drop_column('runs', 'parent_step_key')
    op.drop_column('runs', 'parent_run_id')
    op.drop_constraint(op.f('fk_run_steps_child_run_id_runs'), 'run_steps', type_='foreignkey')
    op.drop_column('run_steps', 'child_run_id')
    op.drop_table('agent_members')
