# syntax=docker/dockerfile:1.7

FROM golang:1.22-alpine AS build

WORKDIR /src

# Dependencies are copied first so the module layer is reused whenever only
# application code changes.
COPY go.mod go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download

COPY . .

ARG VERSION=dev
RUN --mount=type=cache,target=/go/pkg/mod \
    --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 GOOS=linux go build \
      -trimpath \
      -ldflags="-s -w -X main.version=${VERSION}" \
      -o /out/gateway ./cmd/gateway

FROM alpine:3.20

RUN apk add --no-cache ca-certificates wget \
    && addgroup -g 10001 -S codepulse \
    && adduser -u 10001 -S codepulse -G codepulse

WORKDIR /app
COPY --from=build /out/gateway /app/gateway

USER 10001:10001
EXPOSE 8081

HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \
  CMD wget -qO- http://127.0.0.1:8081/health >/dev/null 2>&1 || exit 1

ENTRYPOINT ["/app/gateway"]
