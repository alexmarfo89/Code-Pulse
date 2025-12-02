"""Shared fixtures.

The suite never touches HuggingFace or Postgres: both are replaced with
in-memory doubles so the tests stay deterministic and runnable offline.
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from src.config import Settings  # noqa: E402
from src.main import create_app  # noqa: E402

JAVA_DIFF = """diff --git a/src/main/java/app/PaymentService.java b/src/main/java/app/PaymentService.java
--- a/src/main/java/app/PaymentService.java
+++ b/src/main/java/app/PaymentService.java
@@ -10,6 +10,14 @@ public class PaymentService {
     public void charge(Account account, long amountCents) {
+        if (account != null) {
+            for (Card card : account.cards()) {
+                try {
+                    gateway.charge(card, amountCents);
+                } catch (GatewayException e) {}
+            }
+        }
     }
 }
"""

TRIVIAL_DIFF = """--- a/README.md
+++ b/README.md
@@ -1,1 +1,2 @@
 # Project
+A line of prose.
"""


class FakeStore:
    """Stand-in for :class:`src.embeddings.EmbeddingStore`."""

    def __init__(self, *, neighbours: tuple[float | None, int] = (None, 0), healthy: bool = True):
        self.neighbours = neighbours
        self.healthy = healthy
        self.upserts: list[tuple[str, int, float, float]] = []
        self.closed = False

    def upsert(self, pr_event_id, embedding, bug_risk, complexity):
        self.upserts.append((pr_event_id, len(embedding), bug_risk, complexity))
        return self.healthy

    def neighbour_risk(self, embedding, pr_event_id=None, limit=5):
        return self.neighbours

    def ping(self):
        return self.healthy

    def close(self):
        self.closed = True


class FakeHfClient:
    """Stand-in for :class:`src.hf_client.HuggingFaceClient`."""

    def __init__(self, embedding: list[float] | None = None, dim: int = 384):
        self.embedding = embedding if embedding is not None else [0.05] * dim
        self.calls: list[str] = []
        self.closed = False

    def embed(self, text: str):
        self.calls.append(text)
        return self.embedding

    def close(self):
        self.closed = True


@pytest.fixture
def settings() -> Settings:
    return Settings(
        hf_token="test-token",
        db_host="localhost",
        enable_embeddings=True,
        log_level="WARNING",
    )


@pytest.fixture
def fake_store() -> FakeStore:
    return FakeStore()


@pytest.fixture
def fake_hf() -> FakeHfClient:
    return FakeHfClient()


@pytest.fixture
def client(monkeypatch, settings, fake_store, fake_hf) -> TestClient:
    """A TestClient whose external dependencies are doubles."""
    monkeypatch.setattr("src.main.EmbeddingStore", lambda _settings: fake_store)
    monkeypatch.setattr("src.main._build_hf_client", lambda _settings: fake_hf)

    with TestClient(create_app(settings)) as test_client:
        yield test_client
