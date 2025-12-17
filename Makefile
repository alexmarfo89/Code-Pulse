COMPOSE ?= docker compose
PYTHON ?= python
HELM ?= helm

.DEFAULT_GOAL := help

.PHONY: help up down restart logs ps seed user \
        test test-gateway test-orchestrator test-ml test-frontend \
        lint lint-go lint-java lint-frontend \
        build migrate psql redis-cli helm-lint helm-template clean

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) \
		| awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-18s\033[0m %s\n", $$1, $$2}'

# --- Stack ------------------------------------------------------------------

up: ## Build and start the full local stack
	$(COMPOSE) up -d --build

down: ## Stop the stack and remove volumes
	$(COMPOSE) down -v

restart: ## Recreate the stack from scratch
	$(MAKE) down
	$(MAKE) up

logs: ## Follow logs for every service
	$(COMPOSE) logs -f

ps: ## Show container status and health
	$(COMPOSE) ps

# --- Data -------------------------------------------------------------------

seed: ## Push sample pull requests through the pipeline
	$(PYTHON) scripts/seed.py

user: ## Create a dashboard login (EMAIL=you@example.com)
	@test -n "$(EMAIL)" || { echo "usage: make user EMAIL=you@example.com"; exit 1; }
	$(PYTHON) scripts/create_user.py --email "$(EMAIL)"

migrate: ## Run Flyway migrations by restarting the orchestrator
	$(COMPOSE) restart orchestrator
	$(COMPOSE) logs -f orchestrator

psql: ## Open a psql shell against the local database
	$(COMPOSE) exec postgres psql -U codepulse -d codepulse

redis-cli: ## Open a redis-cli shell
	$(COMPOSE) exec redis redis-cli

# --- Tests ------------------------------------------------------------------

test: test-gateway test-orchestrator test-ml test-frontend ## Run every test suite

test-gateway: ## Go tests with the race detector
	cd gateway && go test -race ./...

test-orchestrator: ## JUnit tests with JaCoCo coverage
	mvn -B -f orchestrator/pom.xml verify

test-ml: ## pytest with coverage gate
	cd ml-service && pytest

test-frontend: ## Type-check and production build
	cd frontend && npm run typecheck && npm run build

# --- Lint -------------------------------------------------------------------

lint: lint-go lint-java lint-frontend ## Run every linter

lint-go:
	cd gateway && gofmt -l . && go vet ./...

lint-java: ## PMD and Checkstyle over the orchestrator
	mvn -B -f orchestrator/pom.xml pmd:check checkstyle:check

lint-frontend:
	cd frontend && npm run lint

# --- Build ------------------------------------------------------------------

build: ## Build all service images without starting them
	$(COMPOSE) build

# --- Kubernetes -------------------------------------------------------------

HELM_DEV_SECRETS = \
	--set secrets.jwtSecret=local-development-secret-000000000 \
	--set secrets.githubWebhookSecret=local \
	--set secrets.databasePassword=local \
	--set secrets.grafanaAdminPassword=local

helm-lint: ## Lint the Helm chart
	$(HELM) lint infra/k8s/helm/codepulse $(HELM_DEV_SECRETS)

helm-template: ## Render the chart to stdout
	$(HELM) template codepulse infra/k8s/helm/codepulse $(HELM_DEV_SECRETS)

clean: ## Remove build artefacts
	rm -rf orchestrator/target frontend/.next frontend/out ml-service/.pytest_cache
	find . -name __pycache__ -type d -prune -exec rm -rf {} +
