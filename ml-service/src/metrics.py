"""Prometheus instrumentation for the ML service."""

from __future__ import annotations

from prometheus_client import CONTENT_TYPE_LATEST, Counter, Histogram, generate_latest

NAMESPACE = "codepulse_ml"

SCORE_REQUESTS = Counter(
    f"{NAMESPACE}_score_requests_total",
    "Scoring requests by outcome.",
    labelnames=("outcome",),
)

SCORE_DURATION = Histogram(
    f"{NAMESPACE}_score_duration_seconds",
    "End-to-end latency of POST /score.",
    # The orchestrator gives this stage a 2.5s budget, so the buckets are
    # dense below that and coarse beyond it.
    buckets=(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 1.5, 2.5, 5.0, 10.0),
)

EMBEDDING_DURATION = Histogram(
    f"{NAMESPACE}_embedding_duration_seconds",
    "Time spent in the HuggingFace inference call.",
    buckets=(0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 3.0, 5.0),
)

EMBEDDINGS_STORED = Counter(
    f"{NAMESPACE}_embeddings_stored_total",
    "Embeddings written to pgvector.",
)

EMBEDDING_FAILURES = Counter(
    f"{NAMESPACE}_embedding_failures_total",
    "Embedding attempts that produced no vector.",
    labelnames=("stage",),
)

NEIGHBOUR_HITS = Counter(
    f"{NAMESPACE}_neighbour_hits_total",
    "Scores that found at least one similar historical pull request.",
)

BUG_RISK = Histogram(
    f"{NAMESPACE}_bug_risk_score",
    "Distribution of predicted bug-risk scores.",
    buckets=(0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.0),
)

DIFF_SIZE = Histogram(
    f"{NAMESPACE}_diff_bytes",
    "Size of scored diffs in bytes.",
    buckets=(512, 2048, 8192, 32768, 131072, 524288, 2097152),
)


def render() -> tuple[bytes, str]:
    """Renders the exposition payload and its content type."""
    return generate_latest(), CONTENT_TYPE_LATEST
