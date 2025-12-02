# syntax=docker/dockerfile:1.7

FROM python:3.11-slim AS build

WORKDIR /wheels

# Wheels are built in a throwaway stage so that compilers and headers pulled in
# by any sdist never reach the runtime image.
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential libpq-dev \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN --mount=type=cache,target=/root/.cache/pip \
    pip wheel --wheel-dir /wheels/dist -r requirements.txt


FROM python:3.11-slim

# PYTHONDONTWRITEBYTECODE: the filesystem is read-only in Kubernetes.
# PYTHONUNBUFFERED: without it, logs sit in a pipe buffer and vanish on crash.
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PYTHONPATH=/app \
    PORT=8000

RUN groupadd -g 10001 codepulse \
    && useradd -u 10001 -g codepulse -s /usr/sbin/nologin -M codepulse

WORKDIR /app

COPY --from=build /wheels/dist /wheels/dist
COPY requirements.txt .
RUN pip install --no-cache-dir --no-index --find-links /wheels/dist -r requirements.txt \
    && rm -rf /wheels

COPY src ./src

USER 10001:10001
EXPOSE 8000

# Deliberately a single worker. prometheus_client keeps counters in process
# memory, so forking workers would make /metrics report whichever worker the
# scrape happened to land on. Concurrency comes from the HPA instead.
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=3 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=2).status == 200 else 1)"

CMD ["sh", "-c", "exec uvicorn src.main:app --host 0.0.0.0 --port ${PORT} --workers 1 --no-access-log"]
