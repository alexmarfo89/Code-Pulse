# Architecture

This document explains how a pull request moves through CodePulse, where the
latency budget goes, how the pgvector index is tuned, and what happens when
each dependency fails. For the directory layout see
[STRUCTURE.md](STRUCTURE.md).

## Request path

```
GitHub ──POST /webhook/github──► gateway ──POST /api/pr-events──► orchestrator
                                   │                                   │
                                   │                    Mono.zip ──────┼──► ml-service ──► HF Inference (CodeBERT)
                                   │                                   │        └──► pgvector (neighbours, upsert)
                                   │                                   ├──► PMD + Checkstyle (sandboxed processes)
                                   │                                   └──► JaCoCo report differ
                                   │                                   │
                                   │                                   ▼
                                   │                        Postgres (pr_events, analysis_results)
                                   │                                   │
                  browser ◄──WS────┴────◄── SSE /api/stream ◄──────────┘
```

1. **Gateway (Go).** Verifies `X-Hub-Signature-256` with a constant-time
   HMAC-SHA256 compare, normalises the event (top-level `diff_text` and
   `language`; unanalysable actions are acknowledged and dropped), and applies
   the Redis sliding-window limiter keyed by repository. It then forwards to the
   orchestrator with its own service JWT (15-minute lifetime, re-minted at
   half-life). Dashboard reads use the caller's JWT and a per-user bucket.
2. **Orchestrator (Java, WebFlux).** Records the `pr_events` row first, so a
   database outage fails fast before any analysis work is spent. Then it runs
   the three stages concurrently with `Mono.zip`. Each stage has its own
   deadline and resolves to a *degraded* value instead of an error, so one slow
   stage cannot fail the analysis. The merged result is upserted, recorded in
   Micrometer, and published to the SSE stream. The webhook response carries
   the finished frame (`202` with `pipelineMs` and the per-stage trace).
3. **ML service (Python).** Scores the diff structurally (added-line features,
   nesting, risky patterns), embeds it with CodeBERT, blends in the recorded
   risk of similar past diffs from pgvector, and upserts the embedding.
4. **Fan-out.** The gateway keeps one SSE subscription to the orchestrator and
   republishes every frame to all WebSocket clients. Reconnects use
   exponential backoff with full jitter (0.5s to 30s).

The webhook is synchronous by design. At the target load (200 rps with ~1s
pipelines, so ~200 in flight) a queue would add a hop and a failure mode
without buying throughput, and the synchronous reply lets the bench and load
test measure true end-to-end latency from the client side. If pipelines grow
past GitHub's 10s delivery timeout, the gateway is the place to switch to
acknowledge-then-process.

## Latency budget

SLOs: end-to-end p50 < 1.6s and p95 < 3.0s, gateway overhead p99 < 80ms,
200 rps sustained.

| Stage           | Deadline | On expiry                                   |
| --------------- | -------- | ------------------------------------------- |
| ML scoring      | 2.5s     | degraded: score withheld, UI shows "unavailable" |
| Static analysis | 2.5s     | degraded: processes killed, partial or no findings |
| Coverage diff   | 1.5s     | degraded: delta marked unavailable          |
| Persistence     | n/a      | Hikari pool of 16, `connection-timeout` 5s  |

The stages run concurrently, so the critical path is the slowest stage, not the
sum: worst case ~2.5s plus persistence, which is inside the 3s p95.

The ML deadline covers **all** attempts. The client retries transient faults
(5xx, 429, dropped connections) with 120ms jittered backoff, but the retry runs
inside the same 2.5s window. A per-attempt deadline would let one retry turn a
hung model into a 5s stage.

The gateway's p99 is measured on every route except `/webhook/github` (which
includes the whole pipeline) and `/ws` (long-lived). The Metrics page and
Grafana use the same exclusion.

## pgvector

### Embeddings

CodeBERT emits 768 dimensions. The ML service mean-pools the token embeddings,
projects them to 384 with a fixed-seed Gaussian random projection, and scales
the result to unit length.

- **Why 384.** It halves index memory and distance cost. By the
  Johnson-Lindenstrauss lemma a random projection preserves pairwise distances
  to within a small distortion. Ranking the top few neighbours is all we need,
  so the recall cost is negligible next to HNSW's own approximation.
- **Why a fixed seed.** Every replica must use the *same* matrix. Two replicas
  with different projections would write vectors into incompatible spaces, and
  nearest-neighbour results would silently become noise. Changing the seed, the
  model, or the pooling invalidates every stored embedding; treat it as a
  migration (re-embed, or null the column and let it refill).
- **Why unit length.** On normalised vectors, cosine distance is a dot product,
  and `vector_cosine_ops` is the natural operator class.

### Index

```sql
CREATE INDEX analysis_results_embedding_idx
  ON analysis_results USING hnsw (embedding vector_cosine_ops)
  WITH (m = 16, ef_construction = 64);
```

**HNSW rather than IVFFlat.** IVFFlat needs its lists trained on existing data:
built on an empty table (every fresh deployment) it is useless until rebuilt,
and it drifts as the data changes. HNSW needs no training, takes incremental
inserts at webhook rate, and gives a better recall-to-latency curve at this
scale. The cost is slower inserts and more memory, both acceptable here.

**`m = 16`, `ef_construction = 64`** are the pgvector defaults. They hold
recall above 0.95 at the sizes we target (up to a few million rows). Raising
`m` improves recall on very large tables at the price of memory and insert
time; raise `ef_construction` before `m` if build quality is the problem.

**`hnsw.ef_search = 80`** is set per transaction (`SET LOCAL`) by the
neighbour query. The default of 40 trades away recall we want back: 80 recovers
>0.98 recall here and still answers in single-digit milliseconds. Because it is
`SET LOCAL`, it cannot leak to other sessions on a pooled connection.

**Sizing.** Each row costs roughly 1.5 KB of vector plus ~200 bytes of graph
links at `m = 16` (32 layer-0 neighbours of 6 bytes each, plus the sparse upper
layers), so about 1.8 GB per million rows (about 3.3 GB if the column were 768
wide). Keep the index in `shared_buffers` / page cache. Once
it spills to disk, p99 neighbour lookups go from milliseconds to tens of
milliseconds.

### Query

```sql
SET LOCAL hnsw.ef_search = 80;
SELECT bug_risk_score, embedding <=> $1::vector AS distance
FROM analysis_results
WHERE embedding IS NOT NULL AND pr_event_id IS DISTINCT FROM $2
ORDER BY distance
LIMIT 5;
```

- Neighbours are looked up **before** the new embedding is written, so a pull
  request can never be its own nearest neighbour.
- Results farther than cosine distance 0.35 are discarded. Unrelated changes in
  the same repository land outside that radius.
- The neighbours' mean risk is blended into the structural score with weight
  up to 0.25, scaled by how many neighbours were found (full weight at 5). It
  is a prior, not an override: a fresh deployment with an empty table scores
  exactly as it would without pgvector.
- The `WHERE` filter is applied after the index scan. It excludes at most one
  row here, so the `ef_search` candidate list always covers `LIMIT 5`. A future
  selective filter (for example per repository) would need pgvector 0.8's
  `hnsw.iterative_scan` or a partial index per tenant.

### Writes

The ML service and the orchestrator both upsert `analysis_results` on
`pr_event_id`, but touch disjoint columns: the ML service sets only
`embedding` on conflict, and the orchestrator never maps it. The two writes
therefore commute and need no coordination, whichever arrives first.

### Checking recall

Compare the index against an exact scan for a sample of stored vectors:

```sql
BEGIN;
SET LOCAL hnsw.ef_search = 80;
CREATE TEMP TABLE approx AS
  SELECT q.id AS qid, n.id AS nid FROM (SELECT id, embedding FROM analysis_results
    WHERE embedding IS NOT NULL ORDER BY random() LIMIT 200) q
  CROSS JOIN LATERAL (SELECT id FROM analysis_results WHERE embedding IS NOT NULL
    ORDER BY embedding <=> q.embedding LIMIT 10) n;
SET LOCAL enable_indexscan = off;
CREATE TEMP TABLE exact AS
  SELECT a.qid, n.id AS nid FROM (SELECT DISTINCT qid FROM approx) a
  JOIN analysis_results q ON q.id = a.qid
  CROSS JOIN LATERAL (SELECT id FROM analysis_results WHERE embedding IS NOT NULL
    ORDER BY embedding <=> q.embedding LIMIT 10) n;
SELECT round(count(*) FILTER (WHERE x.nid IS NOT NULL)::numeric / count(*), 3) AS recall_at_10
FROM exact e LEFT JOIN approx x USING (qid, nid);
ROLLBACK;
```

If recall drops below ~0.95 as the table grows, raise `ef_search` first (no
rebuild). Then rebuild with a larger `ef_construction` using
`CREATE INDEX CONCURRENTLY` and a generous `maintenance_work_mem`, and swap
indexes.

## Failure modes

Every dependency below the gateway is optional for *some* answer: a missing
stage degrades the frame instead of failing it. The trace on each analysis
shows which stages degraded, and
`codepulse_pipeline_stage_degraded_total{stage}` counts them.

| Failure | Behaviour | Signal | Recovery |
| --- | --- | --- | --- |
| **ML service down or slow** | Retries inside the 2.5s deadline, then the ML stage degrades: score withheld, frame still persisted and streamed | `stage_degraded_total{stage="ml"}`; orchestrator log `ml scoring degraded` | Automatic once healthy. In Kubernetes the HPA (2 to 10 replicas at 60% CPU) absorbs load-driven slowness |
| **Hugging Face API down, or no `HF_TOKEN`** | Structural score only; no embedding, no neighbour prior | `codepulse_ml_embedding_failures_total`; `codepulse_ml_score_requests_total{outcome="degraded"}` | Automatic. Embeddings for PRs scored meanwhile are never backfilled |
| **Postgres down** | Orchestrator cannot record the event, so the pipeline aborts before any stage runs and the webhook returns 5xx. ML service health reports `degraded` and skips embeddings | Gateway `webhooks_total{outcome}`, 5xx rate; readiness probes | Restore Postgres. GitHub does not retry failed deliveries automatically; redeliver from the webhook settings page if needed |
| **Redis down** | Rate limiter **fails open**: requests pass unmetered, so login brute-force protection is also off for the duration | Gateway log `rate limiter unavailable, failing open` | Automatic when Redis returns. Fail-open was chosen because blocking every webhook during a cache outage is worse than briefly unmetered traffic |
| **Orchestrator down** | Webhooks and reads return 502. Gateway's SSE subscription reconnects with backoff; open WebSockets stay up but go quiet | Gateway 5xx; `codepulse_sse_subscribers` drops to 0 | Automatic on restart; frames produced while disconnected are not replayed, but the dashboard reloads history over REST |
| **PMD / Checkstyle missing or over budget** | Processes killed at the deadline; static stage degraded | `stage_degraded_total{stage="static"}` | Fix the image, or raise `codepulse.static-analysis.timeout` |
| **No coverage report for the PR** | Coverage stage degraded. This is the normal state for repositories without CI coverage uploads | `stage_degraded_total{stage="coverage"}` | None needed |
| **Slow WebSocket client** | Dropped when its send buffer fills; the browser reconnects | `codepulse_gateway_websocket_clients` | Automatic |
| **Slow SSE subscriber** | Dropped after 256 buffered frames so it cannot stall the others | Orchestrator log | Subscriber reconnects |
| **Prometheus down** | `/observability/latency` returns 502; the Metrics page shows the outage. The pipeline is unaffected | Metrics page banner | Automatic |
| **Webhook redelivery** | Each delivery creates a new `pr_events` row and a new analysis; there is no idempotency key yet | Duplicate rows with the same `github_pr_id` | Known gap: dedupe on `X-GitHub-Delivery` with a Redis `SET NX` and a TTL in the gateway |

### Deliberate non-goals

- **No queue between gateway and orchestrator.** See *Request path*; revisit
  if pipelines approach GitHub's 10s timeout.
- **No backfill of degraded results.** A degraded frame is the final answer
  for that delivery. Re-running analysis on old PRs is a batch concern, not a
  webhook one.
- **Single Postgres primary.** Production uses a managed instance
  (`postgresql.enabled=false` in the release workflow). The bundled StatefulSet
  is for development clusters.

## Measuring

| Command | What it measures |
| --- | --- |
| `make seed` | 200 synthetic, signed PR webhooks across 20 repositories at 10/s; prints end-to-end and per-stage p50/p95/p99, plus detection accuracy against the generator's ground truth |
| `make bench` | The same PR set twice, with ML on and off (orchestrator recreated with `ML_ENABLED`). Reports the latency cost of the ML stage and the accuracy delta: the bug-risk score vs static findings alone (accuracy, precision, recall, F1, AUC). Fails if the ML arm misses the SLO |
| `make loadtest` | k6 open-loop storm at 200 rps over 50 repositories; thresholds are the pipeline SLOs |

Watch the Metrics page or Grafana while these run: the gateway's own p99 and
the error ratio are only visible server-side.
