-- CodePulse schema bootstrap.
-- Executed by the postgres entrypoint on first container start.

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS pr_events (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  github_pr_id BIGINT NOT NULL,
  repo         TEXT NOT NULL,
  diff_text    TEXT NOT NULL,
  received_at  TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE IF NOT EXISTS analysis_results (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pr_event_id      UUID REFERENCES pr_events(id),
  bug_risk_score   FLOAT NOT NULL,
  complexity_score FLOAT NOT NULL,
  static_issues    JSONB,
  coverage_delta   JSONB,
  embedding        vector(384),
  created_at       TIMESTAMPTZ DEFAULT now()
);

CREATE INDEX IF NOT EXISTS analysis_results_embedding_idx
  ON analysis_results USING hnsw (embedding vector_cosine_ops);

CREATE TABLE IF NOT EXISTS users (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  email         TEXT UNIQUE NOT NULL,
  password_hash TEXT NOT NULL,
  created_at    TIMESTAMPTZ DEFAULT now()
);
