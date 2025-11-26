"""HuggingFace Inference API client producing pgvector-width embeddings."""

from __future__ import annotations

import logging
import random
import time

import numpy as np
from huggingface_hub import InferenceClient
from huggingface_hub.utils import HfHubHTTPError

from .config import Settings

logger = logging.getLogger("codepulse.ml.hf")

# CodeBERT's hidden size. The pgvector column is narrower, so the output is
# projected down; see _projection_matrix.
_MODEL_DIM = 768

# Fixed seed for the projection matrix. Every replica must derive the *same*
# matrix or embeddings written by one pod would be incomparable with those
# written by another, silently corrupting nearest-neighbour search.
_PROJECTION_SEED = 20241211


class HuggingFaceClient:
    """Wraps the Inference API and returns a fixed-width embedding.

    Never raises for transport problems: callers treat a ``None`` embedding as
    "similarity search unavailable for this pull request" and continue.
    """

    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._client = InferenceClient(
            model=settings.hf_inference_url,
            token=settings.hf_token or None,
            timeout=settings.hf_timeout_seconds,
        )
        self._projection = _projection_matrix(_MODEL_DIM, settings.embedding_dim)

    def embed(self, text: str) -> list[float] | None:
        """Embeds ``text``, or returns ``None`` if the model is unavailable."""
        if not text.strip():
            return None

        # CodeBERT truncates at 512 tokens; sending more only adds latency.
        payload = text[: self._settings.hf_max_chars]

        raw = self._call_with_retries(payload)
        if raw is None:
            return None

        pooled = _mean_pool(raw)
        if pooled is None or pooled.shape[0] != _MODEL_DIM:
            logger.warning(
                "unexpected embedding shape from %s: %s",
                self._settings.hf_model_id,
                None if pooled is None else pooled.shape,
            )
            return None

        reduced = pooled @ self._projection
        return _l2_normalise(reduced).astype(float).tolist()

    def _call_with_retries(self, payload: str) -> np.ndarray | None:
        attempts = self._settings.hf_max_retries + 1

        for attempt in range(1, attempts + 1):
            try:
                return np.asarray(self._client.feature_extraction(payload), dtype=np.float32)
            except HfHubHTTPError as error:
                status = getattr(error.response, "status_code", None)
                # 503 means the model is warming up on HuggingFace's side; that
                # is worth waiting for. A 4xx is not.
                retryable = status is None or status >= 500 or status == 429
                if not retryable or attempt == attempts:
                    logger.warning("embedding request failed (status=%s): %s", status, error)
                    return None
                _sleep_with_jitter(attempt)
            except Exception as error:  # noqa: BLE001 - degradation must be total
                if attempt == attempts:
                    logger.warning("embedding request failed: %s", error)
                    return None
                _sleep_with_jitter(attempt)

        return None

    def close(self) -> None:
        """Releases the underlying HTTP session."""
        close = getattr(self._client, "close", None)
        if callable(close):
            close()


def _sleep_with_jitter(attempt: int) -> None:
    delay = min(1.0, 0.15 * (2 ** (attempt - 1)))
    time.sleep(random.uniform(delay / 2, delay))


def _mean_pool(raw: np.ndarray) -> np.ndarray | None:
    """Reduces per-token vectors to one sentence vector.

    The API returns ``(tokens, dim)`` for a single input and occasionally
    ``(1, tokens, dim)``; both are averaged over the token axis.
    """
    if raw.ndim == 1:
        return raw
    if raw.ndim == 2:
        return raw.mean(axis=0)
    if raw.ndim == 3:
        return raw.reshape(-1, raw.shape[-1]).mean(axis=0)
    return None


def _projection_matrix(source_dim: int, target_dim: int) -> np.ndarray:
    """Builds a deterministic Gaussian random projection.

    CodeBERT emits 768 dimensions while the pgvector column is 384 wide.
    A Johnson-Lindenstrauss random projection preserves pairwise distances in
    expectation, which is what nearest-neighbour search depends on, and costs
    one matrix multiply. Truncating or averaging adjacent dimensions would
    discard signal unevenly.
    """
    if target_dim >= source_dim:
        return np.eye(source_dim, target_dim, dtype=np.float32)

    generator = np.random.default_rng(_PROJECTION_SEED)
    matrix = generator.normal(0.0, 1.0 / np.sqrt(target_dim), size=(source_dim, target_dim))
    return matrix.astype(np.float32)


def _l2_normalise(vector: np.ndarray) -> np.ndarray:
    """Scales to unit length so cosine distance is a plain dot product."""
    norm = float(np.linalg.norm(vector))
    if norm == 0.0 or not np.isfinite(norm):
        return vector
    return vector / norm
