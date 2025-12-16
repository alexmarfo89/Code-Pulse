-- Per-stage pipeline timings and outcomes. Persisted so the trace panel works
-- for historical analyses, not only for frames that happened to be watched
-- live. The default keeps the ML service's embedding-first insert valid,
-- since it never writes this column.
ALTER TABLE analysis_results
  ADD COLUMN stage_trace JSONB NOT NULL DEFAULT '[]'::jsonb;
