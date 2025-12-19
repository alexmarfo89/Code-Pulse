# Repository structure

```
codepulse/
├── gateway/                Go 1.22 edge service (Gin)
│   ├── cmd/gateway/        process entrypoint
│   └── internal/
│       ├── auth/           JWT issue + validate, service tokens
│       ├── config/         environment configuration
│       ├── httpx/          CORS middleware
│       ├── metrics/        Prometheus collectors
│       ├── promql/         fixed latency queries for the Metrics page
│       ├── proxy/          reverse proxy to orchestrator
│       ├── redis/          sliding-window rate limiter
│       ├── store/          user lookup for login
│       ├── webhook/        HMAC-SHA256 validation, event normalisation
│       └── ws/             WebSocket fan-out hub
│
├── orchestrator/           Java 21 Spring Boot WebFlux
│   └── src/main/java/com/codepulse/
│       ├── api/            REST controllers
│       ├── config/         security + WebClient beans
│       ├── db/             Spring Data repositories
│       ├── ml/             ML service client
│       ├── metrics/        Micrometer instrumentation
│       ├── pipeline/       parallel analysis pipeline
│       └── sse/            server-sent event stream
│
├── ml-service/             Python 3.11 FastAPI
│   └── src/
│       ├── main.py         app + routes
│       ├── hf_client.py    HuggingFace Inference API
│       ├── embeddings.py   pgvector upsert
│       ├── scorer.py       model output -> risk scores
│       └── metrics.py      Prometheus collectors
│
├── frontend/               Next.js 14 App Router
│   ├── app/                routes (dashboard, pr, metrics, login)
│   ├── components/         LiveFeed, RiskGauge, CoverageDiff, AgentTrace
│   └── lib/                api, auth, stream helpers
│
├── infra/
│   ├── postgres/           schema + Flyway migrations
│   ├── prometheus/         scrape config
│   ├── grafana/            datasource + dashboard provisioning
│   └── k8s/helm/codepulse/ Helm chart
│
├── scripts/                seed-prs.py, bench-pipeline.sh, loadtest.js (k6), create_user.py
└── docs/                   ARCHITECTURE.md (latency budget, pgvector, failure modes)
```

## Data flow

```
GitHub ──webhook──► gateway ──HTTP──► orchestrator ──┬──► ml-service (bug risk + embedding)
                       ▲                             ├──► PMD / Checkstyle (static issues)
                       │                             └──► JaCoCo (coverage delta)
                       │                                        │
                    WebSocket                                   ▼
                       │                                    Postgres
                    frontend ◄────────── SSE ◄───────── orchestrator
```
