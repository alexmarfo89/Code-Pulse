# CodePulse

Distributed, ML-powered code review intelligence.

CodePulse ingests GitHub pull-request webhooks, fans the diff out across three
analysis stages in parallel — a machine-learning bug-risk model, static analysis,
and coverage differencing — merges the results, and streams them to a live
dashboard.

## Services

| Service        | Language / Runtime            | Port | Responsibility                                   |
| -------------- | ----------------------------- | ---- | ------------------------------------------------ |
| `gateway`      | Go 1.22 + Gin                 | 8081 | Webhook ingress, auth, rate limiting, WebSocket   |
| `orchestrator` | Java 21 + Spring Boot WebFlux | 8080 | Parallel analysis pipeline, persistence, SSE      |
| `ml-service`   | Python 3.11 + FastAPI         | 8000 | Bug-risk scoring, embeddings                      |
| `frontend`     | Next.js 14 + React 18         | 3000 | Dashboard, live feed, metrics                     |

## Status

Bootstrapping. See `docs/STRUCTURE.md` for the intended layout.
