"""Service settings, read from the environment or a local .env file."""

from typing import Literal, Self

from pydantic import SecretStr, model_validator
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
