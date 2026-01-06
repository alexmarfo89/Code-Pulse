# CodePulse

Distributed, ML-powered code review intelligence.

CodePulse takes GitHub pull-request webhooks and fans each diff out to three
analysis stages in parallel: a CodeBERT-backed bug-risk model with pgvector
similarity, PMD and Checkstyle static analysis, and JaCoCo coverage
differencing. It merges the results into one analysis and streams it to a live
dashboard. Targets: end-to-end p50 under 1.6s, p95 under 3.0s, and 200 webhooks
per second sustained.

```
GitHub ──webhook──► gateway (Go) ──► orchestrator (Java) ──┬──► ml-service (Python) ──► pgvector
                       ▲                                    ├──► PMD / Checkstyle
                       │                                    └──► JaCoCo differ
                   WebSocket                                         │
                       │                                             ▼
                  dashboard (Next.js) ◄──────── SSE ◄──────── Postgres + results
```

## Services

| Service        | Stack                         | Port | Responsibility |
| -------------- | ----------------------------- | ---- | -------------- |
| `gateway`      | Go 1.22, Gin                  | 8081 | HMAC webhook verification, JWT auth, Redis sliding-window rate limiting, reverse proxy, WebSocket fan-out, latency API over Prometheus |
| `orchestrator` | Java 21, Spring Boot WebFlux  | 8080 | Concurrent analysis pipeline (`Mono.zip`), per-stage deadlines and degradation, persistence, SSE stream |
| `ml-service`   | Python 3.11, FastAPI          | 8000 | Structural bug-risk scoring, CodeBERT embeddings (768 → 384), pgvector neighbour prior |
| `frontend`     | Next.js 14, React 18          | 3000 | Live feed, risk gauges, pipeline trace waterfall, coverage diff, trends, latency SLO page |

Backing services: Postgres 16 with pgvector (HNSW, cosine), Redis 7,
Prometheus, Grafana (provisioned dashboard).

## Quick start

Requires Docker with Compose v2. The seed script needs Python 3.11+; the load
test needs [k6](https://k6.io).

```bash
cp .env.example .env                 # set GITHUB_WEBHOOK_SECRET and JWT_SECRET (32+ bytes); HF_TOKEN optional
make up                              # build and start the stack
pip install -r scripts/requirements.txt
make seed                            # demo login + 200 synthetic, signed PR webhooks through the pipeline
```

Then sign in at http://localhost:3000 as **demo@codepulse.dev** /
**codepulse-demo** and watch the feed fill in. For your own login, run
`make user EMAIL=you@example.com` (prompts for a password).

| URL                             | What |
| ------------------------------- | ---- |
| http://localhost:3000           | Dashboard (live feed, PR detail, trends, metrics) |
| http://localhost:8081           | Gateway: `POST /webhook/github`, `/api/*`, `/ws` |
| http://localhost:3001           | Grafana (`admin` / `GRAFANA_ADMIN_PASSWORD`) |
| http://localhost:9090           | Prometheus |

Without `HF_TOKEN` the ML service still scores diffs structurally. It just
skips embeddings and the similarity prior.

### Connecting a real repository

Point a GitHub webhook (content type `application/json`, the `Pull requests`
event) at `https://<host>/webhook/github` with the same secret as
`GITHUB_WEBHOOK_SECRET`. GitHub's event carries only a `diff_url`, so whatever
relays the event must attach the fetched diff as a top-level `diff_text` field
(and optionally `language`). `scripts/seed-prs.py` shows the exact payload.

## Make targets

| Target | What it does |
| --- | --- |
| `make up` / `down` | Build and start the stack; stop it (data kept) |
| `make rebuild` | Rebuild images and recreate every container, keeping data |
| `make restart` | Wipe all data and start fresh |
| `make logs` / `ps` | Follow logs; show container health |
| `make seed` | Demo login, then 200 synthetic PR webhooks at 10/s across 20 repos (`COUNT=`, `RATE=`), with latency and detection-accuracy reports |
| `make bench` | A/B benchmark: same PRs with the ML stage on and off; latency and accuracy delta; fails if the ML arm misses the SLO |
| `make loadtest` | k6 open-loop webhook storm at 200 rps (`RATE=`, `DURATION=`), thresholds = SLOs |
| `make user EMAIL=` | Create a dashboard login |
| `make test` | All suites: Go with `-race`, JUnit + JaCoCo, pytest with coverage gate, frontend type-check and build |
| `make lint` | gofmt + go vet, PMD + Checkstyle, ESLint |
| `make psql` / `redis-cli` | Shells into the local stores |
| `make helm-lint` / `helm-template` | Lint or render the chart with development secrets |
| `make deploy VALUES=` | `helm upgrade --install` into the current kube context with your values file |

`seed`, `bench` and `loadtest` read `GITHUB_WEBHOOK_SECRET` from the
environment or `.env`.

## Observability

- **Metrics page** (`/metrics` in the dashboard): live p50/p95/p99 for the
  pipeline, ML scoring and the gateway against the SLO thresholds, over
  15m / 1h / 6h / 24h. The gateway runs a fixed set of PromQL queries on the
  browser's behalf (`GET /observability/latency`), so Prometheus is never
  exposed.
- **Pipeline trace**: every analysis stores its per-stage timings and status,
  drawn as a waterfall on the PR page and in the live feed. Stages run
  concurrently, so the longest bar is the critical path.
- **Grafana**: the provisioned *CodePulse Overview* dashboard covers pipeline
  and stage latency, throughput, degraded stages, gateway traffic and rate
  limiting, WebSocket clients, and ML scoring, embedding and risk
  distribution.

## Deployment

The Helm chart at [`infra/k8s/helm/codepulse`](infra/k8s/helm/codepulse)
deploys all four services plus optional bundled Postgres (pgvector), Redis,
Prometheus and Grafana, an nginx ingress, and an HPA on the ML service (2 to 10
replicas at 60% CPU).

```bash
helm upgrade --install codepulse infra/k8s/helm/codepulse \
  --set secrets.jwtSecret=... --set secrets.githubWebhookSecret=... \
  --set secrets.databasePassword=... --set secrets.grafanaAdminPassword=... \
  --set ingress.host=codepulse.example.com
```

For production, point at managed stores with `postgresql.enabled=false`,
`postgresql.host=...`, `redis.enabled=false` and `redis.url=...`, and supply
credentials through `secrets.existingSecret`.

CI/CD runs as test → build → push → deploy. `ci.yml` runs on every pull
request: all test suites and linters, compose and migration checks, and a lint
and render of the chart. `release.yml` calls the same workflow first. Only if
it passes does it build the four images, push them to GHCR, and run
`helm upgrade --atomic`: pushes to `main` deploy to staging and `v*` tags to
production. The deploy finishes with a rollout check and an in-cluster smoke
test.

## Documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): request path, latency budget,
  pgvector tuning (HNSW parameters, `ef_search`, projection, sizing, recall
  checks) and failure modes for every dependency.
- [docs/STRUCTURE.md](docs/STRUCTURE.md): repository layout.
