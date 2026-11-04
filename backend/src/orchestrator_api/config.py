"""Service settings, read from the environment or a local .env file."""

from typing import Literal

from pydantic import SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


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
