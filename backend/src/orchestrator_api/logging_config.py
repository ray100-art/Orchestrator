"""JSON logging that removes API keys and tokens from everything it writes."""

import json
import logging
import re
import sys
from datetime import UTC, datetime

_REDACTED = "[REDACTED]"

_SECRET_PATTERNS = (
    re.compile(r"sk-ant-[A-Za-z0-9_\-]+"),
    re.compile(r"sk-[A-Za-z0-9_\-]{8,}"),
    re.compile(r"AIza[A-Za-z0-9_\-]{10,}"),
    re.compile(r"(?i)bearer\s+[A-Za-z0-9._~+/\-]+=*"),
    # Signed tokens, such as Google ID tokens and our access tokens.
    re.compile(r"eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+"),
    # Our refresh tokens.
    re.compile(r"ort_[A-Za-z0-9_\-.]+"),
    re.compile(r"(?i)(postgres(?:ql)?(?:\+\w+)?://[^:/\s]+:)[^@\s]+(@)"),
    # Webhook addresses: anyone who has one can start the automation.
    re.compile(r"(/v1/hooks/)[^\s/?\"']+()"),
)


def redact(text: str) -> str:
    for pattern in _SECRET_PATTERNS:
        if pattern.groups == 2:
            text = pattern.sub(rf"\g<1>{_REDACTED}\g<2>", text)
        else:
            text = pattern.sub(_REDACTED, text)
    return text


class RedactingJsonFormatter(logging.Formatter):
    """Redacts the finished output, so messages, arguments and tracebacks are all covered."""

    def format(self, record: logging.LogRecord) -> str:
        entry = {
            "time": datetime.fromtimestamp(record.created, UTC).isoformat(),
            "level": record.levelname,
            "logger": record.name,
            "message": record.getMessage(),
        }
        if record.exc_info:
            entry["exception"] = self.formatException(record.exc_info)
        return redact(json.dumps(entry, ensure_ascii=False))


def configure_logging(level: int = logging.INFO) -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(RedactingJsonFormatter())

    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level)

    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        logger = logging.getLogger(name)
        logger.handlers.clear()
        logger.propagate = True
