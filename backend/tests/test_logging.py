import json
import logging
import sys

import pytest

from orchestrator_api.logging_config import RedactingJsonFormatter, redact


@pytest.mark.parametrize(
    ("secret", "kept"),
    [
        ("sk-ant-api03-MARKER_abc-123", "key"),
        ("sk-proj-MARKER_abc123", "key"),
        ("AIzaSyMARKERabcdef123456", "key"),
        ("Bearer eyJMARKER.abc.def", "key"),
    ],
)
def test_known_secret_formats_are_removed(secret: str, kept: str) -> None:
    result = redact(f"{kept}={secret} end")
    assert "MARKER" not in result
    assert result.startswith(f"{kept}=")
    assert result.endswith(" end")


def test_database_password_is_removed_but_host_is_kept() -> None:
    result = redact("postgresql+asyncpg://user:MARKER@127.0.0.1:5432/db")
    assert "MARKER" not in result
    assert "127.0.0.1:5432/db" in result


def test_ordinary_text_is_unchanged() -> None:
    assert redact("task-runner skipped 12 items") == "task-runner skipped 12 items"


def make_record(message: str, *args: object, exc_info=None) -> logging.LogRecord:
    return logging.LogRecord("test", logging.ERROR, __file__, 1, message, args, exc_info)


def test_formatter_removes_secrets_from_arguments() -> None:
    output = RedactingJsonFormatter().format(make_record("key is %s", "sk-ant-MARKER"))
    assert "MARKER" not in output
    assert json.loads(output)["message"] == "key is [REDACTED]"


def test_formatter_removes_secrets_from_tracebacks() -> None:
    try:
        raise ValueError("rejected sk-ant-MARKER")
    except ValueError:
        record = make_record("failed", exc_info=sys.exc_info())
    output = RedactingJsonFormatter().format(record)
    assert "MARKER" not in output
    assert "ValueError" in json.loads(output)["exception"]


def test_webhook_secret_is_removed_from_request_paths() -> None:
    result = redact('"POST /v1/hooks/MARKER_abc-123 HTTP/1.1" 202')
    assert "MARKER" not in result
    assert "/v1/hooks/[REDACTED] HTTP/1.1" in result
