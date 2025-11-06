# CodePulse

Distributed, ML-powered code review intelligence.

CodePulse ingests GitHub pull-request webhooks, fans the diff out across three
analysis stages in parallel — a machine-learning bug-risk model, static analysis,
and coverage differencing — merges the results, and streams them to a live
dashboard over SSE and WebSocket.

## Services

| Service        | Language / Runtime            | Port | Responsibility                                  |
| -------------- | ----------------------------- | ---- | ----------------------------------------------- |
| `gateway`      | Go 1.22 + Gin                 | 8081 | Webhook ingress, auth, rate limiting, WebSocket |
| `orchestrator` | Java 21 + Spring Boot WebFlux | 8080 | Parallel analysis pipeline, persistence, SSE    |
| `ml-service`   | Python 3.11 + FastAPI         | 8000 | Bug-risk scoring, pgvector embeddings           |
| `frontend`     | Next.js 14 + React 18         | 3000 | Dashboard, live feed, metrics                   |

Backing services: Postgres 16 (pgvector), Redis 7, Prometheus, Grafana.

## Quick start

```bash
cp .env.example .env    # fill in GITHUB_WEBHOOK_SECRET, JWT_SECRET, HF_TOKEN
make up                 # docker compose up -d --build
```

| URL                     | What                     |
| ----------------------- | ------------------------ |
| http://localhost:3000   | Dashboard                |
| http://localhost:8081   | Gateway (webhook ingress)|
| http://localhost:8080   | Orchestrator API         |
| http://localhost:8000   | ML service               |
| http://localhost:9090   | Prometheus               |
| http://localhost:3001   | Grafana                  |

## Layout

See [docs/STRUCTURE.md](docs/STRUCTURE.md).

## Status

Infrastructure scaffolding in place. Service implementations in progress.
