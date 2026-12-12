"""add groq, openrouter, deepseek, mistral and xai providers

Revision ID: 0007
Revises: 0006
Create Date: 2026-12-12 14:00:00.000000

"""
from typing import Sequence, Union

from alembic import op


# revision identifiers, used by Alembic.
revision: str = '0007'
down_revision: Union[str, Sequence[str], None] = '0006'
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None

OLD = "('anthropic', 'google', 'openai')"
NEW = "('anthropic', 'google', 'openai', 'groq', 'openrouter', 'deepseek', 'mistral', 'xai')"

# Each table whose provider column is checked, and whether the column may be empty.
TABLES = {
    'provider_keys': False,
    'chats': False,
    'messages': True,
    'usage_events': False,
    'agents': False,
}


def _replace(allowed: str) -> None:
    for table, nullable in TABLES.items():
        name = op.f(f'ck_{table}_provider_known')
        rule = f"provider IN {allowed}"
        if nullable:
            rule = f"provider IS NULL OR {rule}"
        op.drop_constraint(name, table, type_='check')
        op.create_check_constraint(name, table, rule)


def upgrade() -> None:
    """Upgrade schema."""
    _replace(NEW)


def downgrade() -> None:
    """Downgrade schema.

    Fails while any row uses one of the new providers: delete those keys, chats and agents first.
    """
    _replace(OLD)
