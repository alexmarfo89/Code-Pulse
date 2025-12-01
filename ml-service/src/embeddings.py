"""pgvector persistence for code embeddings and similarity lookups."""

from __future__ import annotations

import logging
from contextlib import contextmanager
from typing import Iterator, Sequence

import psycopg2
from psycopg2 import pool as pg_pool

from .config import Settings

logger = logging.getLogger("codepulse.ml.embeddings")

# Only update the embedding on conflict. The orchestrator owns the score
# columns and writes them from its own transaction; both writers therefore
# touch disjoint columns and the two upserts commute.
_UPSERT_SQL = """
INSERT INTO analysis_results (pr_event_id, bug_risk_score, complexity_score, embedding)
VALUES (%(pr_event_id)s, %(bug_risk)s, %(complexity)s, %(embedding)s::vector)
ON CONFLICT (pr_event_id) DO UPDATE SET embedding = EXCLUDED.embedding
"""

_NEIGHBOURS_SQL = """
SELECT bug_risk_score, embedding <=> %(embedding)s::vector AS distance
FROM analysis_results
WHERE embedding IS NOT NULL
  AND pr_event_id IS DISTINCT FROM %(pr_event_id)s
ORDER BY distance
LIMIT %(limit)s
"""

# Cosine distance beyond which two diffs are not meaningfully similar.
# Calibrated so unrelated changes in the same repository fall outside it.
_MAX_NEIGHBOUR_DISTANCE = 0.35

# HNSW search breadth. The pgvector default of 40 trades recall for latency;
# 80 recovers >0.98 recall at our table sizes and still returns in single-digit
# milliseconds. Applied per session because it is a runtime GUC.
_EF_SEARCH = 80


class EmbeddingStore:
    """Thread-safe pgvector access backed by a small connection pool.

    Every method degrades to a no-op result on failure: similarity search is
    an enhancement to the score, never a precondition for returning one.
    """

    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._pool: pg_pool.ThreadedConnectionPool | None = None

        try:
            # Requests are served from FastAPI's thread pool, so connections
            # must be safe to hand across threads.
            self._pool = pg_pool.ThreadedConnectionPool(1, 8, dsn=settings.dsn)
            logger.info("connected to postgres at %s", settings.db_host)
        except psycopg2.Error as error:
            logger.warning("could not create the database pool: %s", error)

    @property
    def available(self) -> bool:
        return self._pool is not None

    @contextmanager
    def _connection(self) -> Iterator[psycopg2.extensions.connection]:
        if self._pool is None:
            raise RuntimeError("embedding store is not connected")

        connection = self._pool.getconn()
        try:
            yield connection
        finally:
            self._pool.putconn(connection)

    def upsert(
        self, pr_event_id: str, embedding: Sequence[float], bug_risk: float, complexity: float
    ) -> bool:
        """Writes the embedding for a pull-request event.

        Returns ``True`` when the row reached the database.
        """
        if self._pool is None or not embedding:
            return False

        if len(embedding) != self._settings.embedding_dim:
            logger.error(
                "refusing to store a %d-dim embedding; the column is vector(%d)",
                len(embedding),
                self._settings.embedding_dim,
            )
            return False

        try:
            with self._connection() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(
                        _UPSERT_SQL,
                        {
                            "pr_event_id": pr_event_id,
                            "bug_risk": bug_risk,
                            "complexity": complexity,
                            "embedding": _to_vector_literal(embedding),
                        },
                    )
                connection.commit()
            return True
        except psycopg2.Error as error:
            logger.warning("embedding upsert failed for pr=%s: %s", pr_event_id, error)
            self._rollback_quietly()
            return False

    def neighbour_risk(
        self, embedding: Sequence[float], pr_event_id: str | None = None, limit: int = 5
    ) -> tuple[float | None, int]:
        """Mean recorded risk of the most similar past pull requests.

        Returns ``(mean_risk, count)``; ``(None, 0)`` when nothing similar
        enough exists yet, which is the normal state on a fresh deployment.
        """
        if self._pool is None or not embedding:
            return None, 0

        try:
            with self._connection() as connection:
                with connection.cursor() as cursor:
                    cursor.execute(f"SET LOCAL hnsw.ef_search = {_EF_SEARCH}")
                    cursor.execute(
                        _NEIGHBOURS_SQL,
                        {
                            "embedding": _to_vector_literal(embedding),
                            "pr_event_id": pr_event_id,
                            "limit": limit,
                        },
                    )
                    rows = cursor.fetchall()
                connection.commit()
        except psycopg2.Error as error:
            logger.warning("neighbour lookup failed: %s", error)
            self._rollback_quietly()
            return None, 0

        similar = [risk for risk, distance in rows if distance is not None and distance <= _MAX_NEIGHBOUR_DISTANCE]
        if not similar:
            return None, 0

        return sum(similar) / len(similar), len(similar)

    def ping(self) -> bool:
        """Cheap connectivity check for the health endpoint."""
        if self._pool is None:
            return False
        try:
            with self._connection() as connection:
                with connection.cursor() as cursor:
                    cursor.execute("SELECT 1")
                    cursor.fetchone()
                connection.commit()
            return True
        except psycopg2.Error:
            self._rollback_quietly()
            return False

    def _rollback_quietly(self) -> None:
        """Returns poisoned connections to a usable state.

        A failed statement leaves the session in an aborted transaction; every
        subsequent query on that connection fails until it is rolled back.
        """
        if self._pool is None:
            return
        try:
            connection = self._pool.getconn()
            try:
                connection.rollback()
            finally:
                self._pool.putconn(connection)
        except psycopg2.Error:
            pass

    def close(self) -> None:
        if self._pool is not None:
            self._pool.closeall()
            self._pool = None


def _to_vector_literal(embedding: Sequence[float]) -> str:
    """Formats a Python sequence as a pgvector literal."""
    return "[" + ",".join(f"{value:.6f}" for value in embedding) + "]"
