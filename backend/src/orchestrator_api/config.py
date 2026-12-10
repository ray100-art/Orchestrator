"""Service settings, read from the environment or a local .env file."""

from typing import Literal, Self
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from pydantic import SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

_MIN_ACCESS_TOKEN_SECRET_BYTES = 32


class DatabaseSettings(BaseSettings):
    """What database migrations need. Kept apart so they can run without the master keys."""

    model_config = SettingsConfigDict(
        env_prefix="ORCHESTRATOR_",
        env_file=".env",
        extra="ignore",
    )

    database_url: SecretStr

    @field_validator("database_url", mode="after")
    @classmethod
    def _use_asyncpg(cls, value: SecretStr) -> SecretStr:
        return SecretStr(asyncpg_url(value.get_secret_value()))


def asyncpg_url(url: str) -> str:
    """The address in the form asyncpg needs, so a host's address can be pasted as given.

    Hosts such as Neon give ``postgresql://...?sslmode=require&channel_binding=require``. asyncpg
    takes ``ssl`` instead of ``sslmode`` and has no ``channel_binding`` option.
    """
    parts = urlsplit(url.strip())
    scheme = parts.scheme
    if scheme in ("postgres", "postgresql"):
        scheme = "postgresql+asyncpg"
    query = []
    for key, item in parse_qsl(parts.query, keep_blank_values=True):
        if key == "sslmode":
            query.append(("ssl", item))
        elif key != "channel_binding":
            query.append((key, item))
    return urlunsplit((scheme, parts.netloc, parts.path, urlencode(query), parts.fragment))


class Settings(DatabaseSettings):
    environment: Literal["development", "test", "production"] = "development"
    master_keys: SecretStr
    active_master_key_version: int
    access_token_secret: SecretStr
    # Google sign-in stays switched off until this is set. Production requires it.
    google_client_id: str | None = None
    # The header a trusted proxy puts the caller's address in, such as True-Client-IP on Render.
    # Leave unset when the server isn't behind such a proxy: callers could then fake it.
    client_ip_header: str | None = None

    @model_validator(mode="after")
    def _check_auth_settings(self) -> Self:
        secret = self.access_token_secret.get_secret_value().encode("utf-8")
        if len(secret) < _MIN_ACCESS_TOKEN_SECRET_BYTES:
            raise ValueError(
                f"The access token secret must be at least {_MIN_ACCESS_TOKEN_SECRET_BYTES} bytes"
            )
        if self.environment == "production" and not self.google_client_id:
            raise ValueError("Production requires a Google client ID")
        return self
