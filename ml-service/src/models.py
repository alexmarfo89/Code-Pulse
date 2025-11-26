"""Wire contracts for the scoring API."""

from __future__ import annotations

from pydantic import BaseModel, Field


class Issue(BaseModel):
    """A finding attributed to the model.

    Mirrors the orchestrator's ``StaticIssue`` so PMD, Checkstyle and model
    output render in one unified list.
    """

    tool: str = Field(default="codebert")
    rule: str
    severity: str = Field(description="info | warning | error")
    file: str = ""
    line: int = 0
    message: str


class ScoreRequest(BaseModel):
    """Request body for ``POST /score``."""

    pr_id: str = Field(min_length=1, description="Pull-request event id; the pgvector upsert key")
    diff_text: str = Field(min_length=1, description="Unified diff to score")
    language: str = Field(default="unknown")


class ScoredResult(BaseModel):
    """Response body for ``POST /score``."""

    pr_id: str
    bug_risk_score: float = Field(ge=0.0, le=1.0)
    complexity_score: float = Field(ge=0.0, le=1.0)
    issues: list[Issue] = Field(default_factory=list)
    embedding_stored: bool = False
