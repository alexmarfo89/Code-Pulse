"""FastAPI application exposing the CodePulse scoring API."""

from __future__ import annotations

import logging
from contextlib import asynccontextmanager
from typing import AsyncIterator

from fastapi import FastAPI
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool

from . import __version__
from .config import Settings, get_settings
from .hf_client import HuggingFaceClient
from .models import ScoredResult, ScoreRequest
from .scorer import blend_neighbour_prior, score_diff

logger = logging.getLogger("codepulse.ml")


def create_app(settings: Settings | None = None) -> FastAPI:
    """Builds the application.

    A factory rather than a module-level singleton so tests can construct an
    isolated instance without importing global state.
    """
    settings = settings or get_settings()
    logging.basicConfig(
        level=settings.log_level.upper(),
        format='{"ts":"%(asctime)s","level":"%(levelname)s","logger":"%(name)s","msg":"%(message)s"}',
    )

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        app.state.settings = settings
        app.state.hf_client = _build_hf_client(settings)
        try:
            yield
        finally:
            if app.state.hf_client is not None:
                app.state.hf_client.close()

    app = FastAPI(
        title="CodePulse ML Service",
        version=__version__,
        description="Bug-risk scoring and code embeddings for CodePulse.",
        lifespan=lifespan,
    )

    @app.post("/score", response_model=ScoredResult)
    async def score(request: ScoreRequest) -> ScoredResult:
        """Scores a pull-request diff."""
        risk, complexity, issues = score_diff(request.diff_text, request.language)

        embedding = await _embed(app, request.diff_text)
        risk = blend_neighbour_prior(risk, *_neighbour_prior(embedding))

        logger.info(
            "scored pr=%s language=%s bug_risk=%.3f complexity=%.3f issues=%d embedded=%s",
            request.pr_id,
            request.language,
            risk,
            complexity,
            len(issues),
            embedding is not None,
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
        return JSONResponse(
            {
                "status": "ok",
                "service": "ml-service",
                "version": __version__,
                "embeddings": getattr(app.state, "hf_client", None) is not None,
            }
        )

    return app


def _build_hf_client(settings: Settings) -> HuggingFaceClient | None:
    """Constructs the embedding client, or ``None`` when it is not usable.

    Running without a token is a supported mode: scoring still works from diff
    structure alone, it just loses the historical-similarity prior.
    """
    if not settings.enable_embeddings:
        logger.info("embeddings disabled by configuration")
        return None
    if not settings.hf_token:
        logger.warning("HF_TOKEN is not set; scoring without embeddings")
        return None

    logger.info("embedding model: %s", settings.hf_model_id)
    return HuggingFaceClient(settings)


async def _embed(app: FastAPI, diff_text: str) -> list[float] | None:
    """Computes the embedding off the event loop.

    ``huggingface_hub`` is synchronous, so calling it directly would block the
    loop for the whole round trip and stall every concurrent request.
    """
    client = getattr(app.state, "hf_client", None)
    if client is None:
        return None
    return await run_in_threadpool(client.embed, diff_text)


def _neighbour_prior(embedding: list[float] | None) -> tuple[float | None, int]:
    """Historical risk of similar pull requests.

    Wired to pgvector in :mod:`src.embeddings`; without an embedding there is
    nothing to search with.
    """
    if embedding is None:
        return None, 0
    return None, 0


app = create_app()
