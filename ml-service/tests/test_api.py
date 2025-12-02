"""End-to-end tests for the scoring API."""

from __future__ import annotations

from fastapi.testclient import TestClient

from src.config import Settings
from src.main import _build_hf_client, create_app

from .conftest import JAVA_DIFF, FakeHfClient, FakeStore


def score_payload(**overrides) -> dict:
    payload = {"pr_id": "6f1b5a7e-0000-4000-8000-000000000000", "diff_text": JAVA_DIFF, "language": "java"}
    payload.update(overrides)
    return payload


class TestScoreEndpoint:
    def test_returns_a_complete_scored_result(self, client):
        response = client.post("/score", json=score_payload())

        assert response.status_code == 200
        body = response.json()
        assert body["pr_id"] == "6f1b5a7e-0000-4000-8000-000000000000"
        assert 0.0 <= body["bug_risk_score"] <= 1.0
        assert 0.0 <= body["complexity_score"] <= 1.0
        assert body["embedding_stored"] is True
        assert any(issue["rule"] == "empty-catch" for issue in body["issues"])

    def test_issues_match_the_orchestrator_contract(self, client):
        issues = client.post("/score", json=score_payload()).json()["issues"]

        assert issues
        assert set(issues[0]) == {"tool", "rule", "severity", "file", "line", "message"}

    def test_stores_an_embedding_of_the_configured_width(self, client, fake_store):
        client.post("/score", json=score_payload())

        assert len(fake_store.upserts) == 1
        _pr_id, dimensions, _risk, _complexity = fake_store.upserts[0]
        assert dimensions == 384

    def test_similar_history_moves_the_score(self, monkeypatch, settings):
        baseline = _score_with(monkeypatch, settings, FakeStore(neighbours=(None, 0)))
        with_history = _score_with(monkeypatch, settings, FakeStore(neighbours=(0.95, 5)))

        assert with_history > baseline

    def test_a_write_failure_still_returns_a_score(self, monkeypatch, settings):
        store = FakeStore(healthy=False)
        with _client(monkeypatch, settings, store) as client:
            response = client.post("/score", json=score_payload())

        assert response.status_code == 200
        assert response.json()["embedding_stored"] is False

    def test_scoring_works_without_an_embedding_backend(self, monkeypatch, settings):
        monkeypatch.setattr("src.main.EmbeddingStore", lambda _s: FakeStore())
        monkeypatch.setattr("src.main._build_hf_client", lambda _s: None)

        with TestClient(create_app(settings)) as client:
            body = client.post("/score", json=score_payload()).json()

        assert body["embedding_stored"] is False
        assert 0.0 <= body["bug_risk_score"] <= 1.0

    def test_rejects_an_empty_diff(self, client):
        assert client.post("/score", json=score_payload(diff_text="")).status_code == 422

    def test_rejects_a_missing_pr_id(self, client):
        assert client.post("/score", json={"diff_text": "x"}).status_code == 422

    def test_language_defaults_when_omitted(self, client):
        response = client.post(
            "/score", json={"pr_id": "pr-1", "diff_text": "--- a/a\n+++ b/a.py\n@@ -0,0 +1,1 @@\n+x = 1\n"}
        )

        assert response.status_code == 200


class TestHealthEndpoint:
    def test_reports_ok_when_the_database_answers(self, client):
        body = client.get("/health").json()

        assert body["status"] == "ok"
        assert body["checks"]["postgres"] == "ok"
        assert body["checks"]["embeddings"] == "enabled"

    def test_reports_degraded_when_the_database_is_down(self, monkeypatch, settings):
        with _client(monkeypatch, settings, FakeStore(healthy=False)) as client:
            body = client.get("/health").json()

        assert body["status"] == "degraded"
        assert body["checks"]["postgres"] == "unavailable"


class TestMetricsEndpoint:
    def test_exposes_the_prometheus_exposition_format(self, client):
        client.post("/score", json=score_payload())

        response = client.get("/metrics")

        assert response.status_code == 200
        assert "codepulse_ml_score_requests_total" in response.text
        assert "codepulse_ml_bug_risk_score_bucket" in response.text


class TestClientConstruction:
    def test_no_token_disables_embeddings(self):
        assert _build_hf_client(Settings(hf_token="")) is None

    def test_explicit_flag_disables_embeddings(self):
        assert _build_hf_client(Settings(hf_token="t", enable_embeddings=False)) is None


def _client(monkeypatch, settings, store):
    monkeypatch.setattr("src.main.EmbeddingStore", lambda _s: store)
    monkeypatch.setattr("src.main._build_hf_client", lambda _s: FakeHfClient())
    return TestClient(create_app(settings))


def _score_with(monkeypatch, settings, store) -> float:
    with _client(monkeypatch, settings, store) as client:
        return client.post("/score", json=score_payload()).json()["bug_risk_score"]
