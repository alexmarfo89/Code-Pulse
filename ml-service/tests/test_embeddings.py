"""Tests for pgvector persistence and similarity lookups."""

from __future__ import annotations

import psycopg2
import pytest

from src.config import Settings
from src.embeddings import EmbeddingStore, _to_vector_literal


class FakeCursor:
    def __init__(self, rows, error=None):
        self._rows = rows
        self._error = error
        self.statements: list[tuple[str, dict | None]] = []

    def execute(self, sql, params=None):
        self.statements.append((sql, params))
        if self._error is not None:
            raise self._error

    def fetchall(self):
        return self._rows

    def fetchone(self):
        return self._rows[0] if self._rows else None

    def __enter__(self):
        return self

    def __exit__(self, *_exc):
        return False


class FakeConnection:
    def __init__(self, cursor):
        self._cursor = cursor
        self.commits = 0
        self.rollbacks = 0

    def cursor(self):
        return self._cursor

    def commit(self):
        self.commits += 1

    def rollback(self):
        self.rollbacks += 1


class FakePool:
    def __init__(self, connection):
        self._connection = connection
        self.closed = False

    def getconn(self):
        return self._connection

    def putconn(self, _connection):
        return None

    def closeall(self):
        self.closed = True


@pytest.fixture
def settings() -> Settings:
    return Settings(db_host="127.0.0.1", db_port=1, embedding_dim=4, db_connect_timeout=1)


def store_with(settings, cursor) -> tuple[EmbeddingStore, FakeConnection]:
    store = EmbeddingStore(settings)
    connection = FakeConnection(cursor)
    store._pool = FakePool(connection)
    return store, connection


class TestVectorLiteral:
    def test_formats_a_pgvector_literal(self):
        assert _to_vector_literal([0.5, -0.25]) == "[0.500000,-0.250000]"

    def test_handles_an_empty_sequence(self):
        assert _to_vector_literal([]) == "[]"


class TestUnavailableDatabase:
    def test_construction_survives_an_unreachable_database(self, settings):
        store = EmbeddingStore(settings)

        assert store.available is False

    def test_every_operation_degrades_quietly(self, settings):
        store = EmbeddingStore(settings)

        assert store.upsert("pr-1", [0.1] * 4, 0.5, 0.5) is False
        assert store.neighbour_risk([0.1] * 4) == (None, 0)
        assert store.ping() is False
        store.close()


class TestUpsert:
    def test_writes_the_embedding_and_commits(self, settings):
        cursor = FakeCursor(rows=[])
        store, connection = store_with(settings, cursor)

        assert store.upsert("pr-1", [0.1, 0.2, 0.3, 0.4], 0.62, 0.31) is True
        assert connection.commits == 1

        sql, params = cursor.statements[0]
        assert "ON CONFLICT (pr_event_id) DO UPDATE SET embedding" in sql
        assert params["pr_event_id"] == "pr-1"
        assert params["bug_risk"] == 0.62
        assert params["embedding"].startswith("[0.100000,")

    def test_refuses_a_vector_of_the_wrong_width(self, settings):
        cursor = FakeCursor(rows=[])
        store, _ = store_with(settings, cursor)

        assert store.upsert("pr-1", [0.1, 0.2], 0.5, 0.5) is False
        assert cursor.statements == []

    def test_rejects_an_empty_vector(self, settings):
        cursor = FakeCursor(rows=[])
        store, _ = store_with(settings, cursor)

        assert store.upsert("pr-1", [], 0.5, 0.5) is False

    def test_a_database_error_degrades_to_false(self, settings):
        cursor = FakeCursor(rows=[], error=psycopg2.OperationalError("connection lost"))
        store, _ = store_with(settings, cursor)

        assert store.upsert("pr-1", [0.1] * 4, 0.5, 0.5) is False


class TestNeighbourRisk:
    def test_averages_only_sufficiently_similar_rows(self, settings):
        # The third row is far away and must not influence the prior.
        cursor = FakeCursor(rows=[(0.80, 0.05), (0.60, 0.20), (0.10, 0.90)])
        store, _ = store_with(settings, cursor)

        mean, count = store.neighbour_risk([0.1] * 4, "pr-1")

        assert count == 2
        assert mean == pytest.approx(0.70)

    def test_tunes_hnsw_search_breadth_for_the_session(self, settings):
        cursor = FakeCursor(rows=[(0.5, 0.1)])
        store, _ = store_with(settings, cursor)

        store.neighbour_risk([0.1] * 4, "pr-1")

        assert "hnsw.ef_search" in cursor.statements[0][0]

    def test_excludes_the_pull_request_from_its_own_neighbours(self, settings):
        cursor = FakeCursor(rows=[(0.5, 0.1)])
        store, _ = store_with(settings, cursor)

        store.neighbour_risk([0.1] * 4, "pr-42")

        _sql, params = cursor.statements[1]
        assert params["pr_event_id"] == "pr-42"

    def test_no_similar_rows_yields_no_prior(self, settings):
        cursor = FakeCursor(rows=[(0.9, 0.95)])
        store, _ = store_with(settings, cursor)

        assert store.neighbour_risk([0.1] * 4) == (None, 0)

    def test_empty_result_set_yields_no_prior(self, settings):
        cursor = FakeCursor(rows=[])
        store, _ = store_with(settings, cursor)

        assert store.neighbour_risk([0.1] * 4) == (None, 0)

    def test_a_database_error_yields_no_prior(self, settings):
        cursor = FakeCursor(rows=[], error=psycopg2.OperationalError("boom"))
        store, _ = store_with(settings, cursor)

        assert store.neighbour_risk([0.1] * 4) == (None, 0)


class TestLifecycle:
    def test_ping_succeeds_against_a_live_pool(self, settings):
        store, _ = store_with(settings, FakeCursor(rows=[(1,)]))

        assert store.ping() is True

    def test_ping_reports_a_failing_connection(self, settings):
        store, _ = store_with(settings, FakeCursor(rows=[], error=psycopg2.OperationalError("no")))

        assert store.ping() is False

    def test_close_is_idempotent(self, settings):
        store, _ = store_with(settings, FakeCursor(rows=[]))

        store.close()
        store.close()

        assert store.available is False
