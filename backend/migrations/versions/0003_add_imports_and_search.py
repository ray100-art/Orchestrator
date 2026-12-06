"""add chat imports and message search

Revision ID: 0003
Revises: 0002
Create Date: 2026-12-06 09:00:00.000000

"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

# revision identifiers, used by Alembic.
revision: str = "0003"
down_revision: Union[str, Sequence[str], None] = "0002"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    """Upgrade schema."""
    op.add_column("chats", sa.Column("imported_from", sa.Text(), nullable=True))
    op.add_column("chats", sa.Column("source_id", sa.Text(), nullable=True))
    op.create_check_constraint(
        op.f("ck_chats_imported_from_known"),
        "chats",
        "imported_from IS NULL OR imported_from IN ('chatgpt', 'claude')",
    )
    op.create_check_constraint(
        op.f("ck_chats_import_shape"), "chats", "(imported_from IS NULL) = (source_id IS NULL)"
    )
    op.create_unique_constraint(
        "uq_chats_user_id_imported_from_source_id",
        "chats",
        ["user_id", "imported_from", "source_id"],
    )
    op.create_index(
        "ix_messages_content_search",
        "messages",
        [sa.text("to_tsvector('simple'::regconfig, content)")],
        postgresql_using="gin",
    )


def downgrade() -> None:
    """Downgrade schema."""
    op.drop_index("ix_messages_content_search", table_name="messages", postgresql_using="gin")
    op.drop_constraint("uq_chats_user_id_imported_from_source_id", "chats", type_="unique")
    op.drop_constraint(op.f("ck_chats_import_shape"), "chats", type_="check")
    op.drop_constraint(op.f("ck_chats_imported_from_known"), "chats", type_="check")
    op.drop_column("chats", "source_id")
    op.drop_column("chats", "imported_from")
