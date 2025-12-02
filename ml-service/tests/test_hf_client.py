"""Tests for the HuggingFace embedding client."""

from __future__ import annotations

from types import SimpleNamespace

import numpy as np
import pytest
from huggingface_hub.utils import HfHubHTTPError

from src import hf_client as hf
from src.config import Settings


class FakeInferenceClient:
    """Replaces ``huggingface_hub.InferenceClient``."""

    def __init__(self, responses):
        self.responses = list(responses)
        self.calls: list[str] = []
        self.closed = False

    def feature_extraction(self, text, **_kwargs):
        self.calls.append(text)
        result = self.responses.pop(0)
        if isinstance(result, Exception):
            raise result
        return result

    def close(self):
        self.closed = True


@pytest.fixture(autouse=True)
def no_sleep(monkeypatch):
    """Retries should not slow the suite down."""
    monkeypatch.setattr(hf.time, "sleep", lambda _seconds: None)


@pytest.fixture
def settings() -> Settings:
    return Settings(hf_token="t", embedding_dim=384, hf_max_retries=1, hf_timeout_seconds=1.0)


def build(monkeypatch, settings, responses) -> tuple[hf.HuggingFaceClient, FakeInferenceClient]:
    fake = FakeInferenceClient(responses)
    monkeypatch.setattr(hf, "InferenceClient", lambda **_kwargs: fake)
    return hf.HuggingFaceClient(settings), fake


class FakeHubError(HfHubHTTPError):
    """Hub error carrying just the status the client branches on.

    The real constructor introspects a transport response object whose type
    has changed between hub releases; subclassing keeps the test independent
    of that detail while still exercising the ``except HfHubHTTPError`` path.
    """

    def __init__(self, status: int) -> None:
        Exception.__init__(self, f"upstream failure ({status})")
        self.response = SimpleNamespace(status_code=status)


def http_error(status: int) -> HfHubHTTPError:
    return FakeHubError(status)


class TestProjection:
    def test_reduces_to_the_pgvector_width(self):
        matrix = hf._projection_matrix(768, 384)

        assert matrix.shape == (768, 384)

    def test_is_deterministic_across_processes(self):
        first = hf._projection_matrix(768, 384)
        second = hf._projection_matrix(768, 384)

        # Replicas must derive an identical matrix or embeddings written by
        # different pods would not be comparable.
        assert np.array_equal(first, second)

    def test_preserves_relative_distances(self):
        rng = np.random.default_rng(7)
        a, b, c = (rng.normal(size=768).astype(np.float32) for _ in range(3))
        b = a + 0.05 * b  # b is close to a; c is unrelated

        matrix = hf._projection_matrix(768, 384)
        near = np.linalg.norm(a @ matrix - b @ matrix)
        far = np.linalg.norm(a @ matrix - c @ matrix)

        assert near < far

    def test_identity_when_no_reduction_is_needed(self):
        matrix = hf._projection_matrix(384, 384)

        assert np.array_equal(matrix, np.eye(384, dtype=np.float32))


class TestPooling:
    def test_passes_through_a_single_vector(self):
        vector = np.arange(4, dtype=np.float32)

        assert np.array_equal(hf._mean_pool(vector), vector)

    def test_averages_token_vectors(self):
        tokens = np.array([[1.0, 3.0], [3.0, 5.0]], dtype=np.float32)

        assert np.array_equal(hf._mean_pool(tokens), np.array([2.0, 4.0], dtype=np.float32))

    def test_flattens_a_batched_response(self):
        batched = np.ones((1, 5, 2), dtype=np.float32)

        assert hf._mean_pool(batched).shape == (2,)

    def test_rejects_unexpected_rank(self):
        assert hf._mean_pool(np.ones((1, 1, 1, 1), dtype=np.float32)) is None


class TestNormalisation:
    def test_produces_a_unit_vector(self):
        normalised = hf._l2_normalise(np.array([3.0, 4.0], dtype=np.float32))

        assert np.isclose(float(np.linalg.norm(normalised)), 1.0)

    def test_leaves_a_zero_vector_alone(self):
        zero = np.zeros(4, dtype=np.float32)

        assert np.array_equal(hf._l2_normalise(zero), zero)


class TestEmbed:
    def test_returns_a_unit_length_vector_of_the_configured_width(self, monkeypatch, settings):
        client, _ = build(monkeypatch, settings, [np.ones((7, 768), dtype=np.float32)])

        embedding = client.embed("diff text")

        assert embedding is not None
        assert len(embedding) == 384
        assert np.isclose(float(np.linalg.norm(embedding)), 1.0, atol=1e-5)

    def test_truncates_oversized_input(self, monkeypatch):
        settings = Settings(hf_token="t", hf_max_chars=512)
        client, fake = build(monkeypatch, settings, [np.ones((2, 768), dtype=np.float32)])

        client.embed("x" * 5000)

        assert len(fake.calls[0]) == 512

    def test_blank_input_short_circuits(self, monkeypatch, settings):
        client, fake = build(monkeypatch, settings, [])

        assert client.embed("   \n  ") is None
        assert fake.calls == []

    def test_retries_a_warming_model_then_succeeds(self, monkeypatch, settings):
        client, fake = build(
            monkeypatch, settings, [http_error(503), np.ones((3, 768), dtype=np.float32)]
        )

        assert client.embed("diff") is not None
        assert len(fake.calls) == 2

    def test_does_not_retry_a_client_error(self, monkeypatch, settings):
        client, fake = build(monkeypatch, settings, [http_error(401)])

        assert client.embed("diff") is None
        assert len(fake.calls) == 1

    def test_gives_up_after_exhausting_retries(self, monkeypatch, settings):
        client, fake = build(monkeypatch, settings, [http_error(500), http_error(500)])

        assert client.embed("diff") is None
        assert len(fake.calls) == 2

    def test_unexpected_exceptions_degrade_rather_than_propagate(self, monkeypatch, settings):
        client, _ = build(monkeypatch, settings, [RuntimeError("socket exploded")] * 2)

        assert client.embed("diff") is None

    def test_wrong_model_width_is_rejected(self, monkeypatch, settings):
        client, _ = build(monkeypatch, settings, [np.ones((3, 512), dtype=np.float32)])

        assert client.embed("diff") is None

    def test_close_releases_the_session(self, monkeypatch, settings):
        client, fake = build(monkeypatch, settings, [])

        client.close()

        assert fake.closed is True
