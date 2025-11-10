-- V1: baseline CodePulse schema.
--
-- The `vector` extension itself is created by infra/postgres/init.sql at
-- container bootstrap, because CREATE EXTENSION requires superuser and the
-- application role Flyway connects with is intentionally unprivileged.

CREATE TABLE pr_events (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  github_pr_id BIGINT NOT NULL,
  repo         TEXT NOT NULL,
  diff_text    TEXT NOT NULL,
  received_at  TIMESTAMPTZ DEFAULT now()
);

CREATE INDEX pr_events_github_pr_id_idx ON pr_events (github_pr_id);
CREATE INDEX pr_events_repo_received_at_idx ON pr_events (repo, received_at DESC);

CREATE TABLE analysis_results (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pr_event_id      UUID REFERENCES pr_events(id),
  bug_risk_score   FLOAT NOT NULL,
  complexity_score FLOAT NOT NULL,
  static_issues    JSONB,
  coverage_delta   JSONB,
  embedding        vector(384),
  created_at       TIMESTAMPTZ DEFAULT now()
);

-- One analysis row per PR event; the ML service upserts embeddings against it.
CREATE UNIQUE INDEX analysis_results_pr_event_id_key ON analysis_results (pr_event_id);
CREATE INDEX analysis_results_created_at_idx ON analysis_results (created_at DESC);

-- Approximate nearest-neighbour search over 384-dim CodeBERT embeddings.
-- m=16 / ef_construction=64 are pgvector defaults and hold recall >0.95 at the
-- table sizes we target; see docs/ARCHITECTURE.md for the tuning rationale.
CREATE INDEX analysis_results_embedding_idx
  ON analysis_results USING hnsw (embedding vector_cosine_ops)
  WITH (m = 16, ef_construction = 64);

CREATE TABLE users (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  email         TEXT UNIQUE NOT NULL,
  password_hash TEXT NOT NULL,
  created_at    TIMESTAMPTZ DEFAULT now()
);
