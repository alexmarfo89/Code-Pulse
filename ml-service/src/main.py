"""FastAPI application exposing the CodePulse scoring API."""

from __future__ import annotations

import logging

from fastapi import FastAPI
from fastapi.responses import JSONResponse

from . import __version__
from .config import get_settings
from .models import ScoredResult, ScoreRequest
from .scorer import score_diff

logger = logging.getLogger("codepulse.ml")


def create_app() -> FastAPI:
    """Builds the application.

    A factory rather than a module-level singleton so tests can construct an
    isolated instance without importing global state.
    """
    settings = get_settings()
    logging.basicConfig(
        level=settings.log_level.upper(),
        format='{"ts":"%(asctime)s","level":"%(levelname)s","logger":"%(name)s","msg":"%(message)s"}',
    )

    app = FastAPI(
        title="CodePulse ML Service",
        version=__version__,
        description="Bug-risk scoring and code embeddings for CodePulse.",
    )

    @app.post("/score", response_model=ScoredResult)
    async def score(request: ScoreRequest) -> ScoredResult:
        """Scores a pull-request diff."""
        risk, complexity, issues = score_diff(request.diff_text, request.language)

        logger.info(
            "scored pr=%s language=%s bug_risk=%.3f complexity=%.3f issues=%d",
            request.pr_id,
            request.language,
            risk,
            complexity,
            len(issues),
        )

        return ScoredResult(
            pr_id=request.pr_id,
            bug_risk_score=risk,
            complexity_score=complexity,
            issues=issues,
            embedding_stored=False,
        )

    @app.get("/health")
    async def health() -> JSONResponse:
        """Liveness probe."""
        return JSONResponse({"status": "ok", "service": "ml-service", "version": __version__})

    return app


app = create_app()
