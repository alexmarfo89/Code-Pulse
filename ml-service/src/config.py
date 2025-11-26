"""Runtime configuration, resolved once from the environment."""

from __future__ import annotations

from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Environment-backed settings shared with the rest of the stack.

    Names match the variables in the repository's ``.env.example`` so a single
    file configures every service.
    """

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    # --- HuggingFace ----------------------------------------------------
    hf_token: str = Field(default="", description="HuggingFace Inference API token")
    hf_inference_url: str = Field(
        default="https://api-inference.huggingface.co/models/microsoft/codebert-base",
        description="Full model endpoint used for feature extraction",
    )
    hf_timeout_seconds: float = Field(default=2.0, ge=0.1, le=30.0)
    hf_max_retries: int = Field(default=1, ge=0, le=5)

    # Longest diff sent to the model. CodeBERT truncates at 512 tokens anyway,
    # so shipping megabytes upstream only buys latency.
    hf_max_chars: int = Field(default=8000, ge=512)

    # --- Database -------------------------------------------------------
    db_host: str = "postgres"
    db_port: int = 5432
    db_name: str = "codepulse"
    db_user: str = "codepulse"
    db_password: str = "codepulse"
    db_connect_timeout: int = Field(default=3, ge=1)

    # --- Behaviour ------------------------------------------------------
    embedding_dim: int = Field(default=384, description="Width of the pgvector column")
    enable_embeddings: bool = True
    log_level: str = "INFO"

    @property
    def dsn(self) -> str:
        """libpq connection string for psycopg2."""
        return (
            f"host={self.db_host} port={self.db_port} dbname={self.db_name} "
            f"user={self.db_user} password={self.db_password} "
            f"connect_timeout={self.db_connect_timeout}"
        )

    @property
    def hf_model_id(self) -> str:
        """Model id derived from the inference URL, e.g. ``microsoft/codebert-base``."""
        return self.hf_inference_url.rstrip("/").split("/models/")[-1]


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    """Cached accessor so settings are parsed once per process."""
    return Settings()
