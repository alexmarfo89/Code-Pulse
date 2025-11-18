// Command gateway is the CodePulse edge service: it authenticates callers,
// validates and rate limits GitHub webhooks, forwards work to the orchestrator
// and fans analysis frames out to browsers over WebSocket.
package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"

	"github.com/alexmarfo89/Code-Pulse/gateway/internal/config"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/metrics"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/redis"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/ws"
)

// version is stamped at build time via -ldflags.
var version = "dev"

func main() {
	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: logLevel()})))
	slog.Info("starting codepulse gateway", "version", version)

	if err := run(); err != nil {
		slog.Error("gateway exited with error", "error", err)
		os.Exit(1)
	}
	slog.Info("gateway stopped cleanly")
}

func run() error {
	cfg, err := config.Load()
	if err != nil {
		return err
	}

	// Cancelled by SIGINT/SIGTERM; unwinds the hub and the SSE subscription.
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	limiter, err := redis.NewRateLimiter(cfg.RedisURL, cfg.RateLimitRPS, cfg.RateLimitWindow)
	if err != nil {
		return err
	}
	defer func() { _ = limiter.Close() }()

	hub := ws.NewHub(splitAndTrim(os.Getenv("WS_ALLOWED_ORIGINS")))
	go hub.Run(ctx)
	go hub.ConsumeSSE(ctx, strings.TrimRight(cfg.OrchestratorURL, "/")+"/api/stream")

	srv := &http.Server{
		Addr:              ":" + cfg.Port,
		Handler:           newRouter(limiter, hub),
		ReadHeaderTimeout: 5 * time.Second,
		// No WriteTimeout: /ws hijacks the connection for the life of the
		// subscription, and a write deadline would sever it mid-stream.
		ReadTimeout: 30 * time.Second,
		IdleTimeout: 120 * time.Second,
	}

	serverErr := make(chan error, 1)
	go func() {
		slog.Info("gateway listening", "addr", srv.Addr, "orchestrator", cfg.OrchestratorURL)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			serverErr <- err
		}
	}()

	select {
	case err := <-serverErr:
		return err
	case <-ctx.Done():
		slog.Info("shutdown signal received", "timeout", cfg.ShutdownTimeout)
	}

	// Stop accepting new work, then give in-flight requests a bounded window
	// to finish before the process exits.
	shutdownCtx, cancel := context.WithTimeout(context.Background(), cfg.ShutdownTimeout)
	defer cancel()

	if err := srv.Shutdown(shutdownCtx); err != nil {
		return err
	}
	return nil
}

func newRouter(limiter *redis.RateLimiter, hub *ws.Hub) *gin.Engine {
	gin.SetMode(gin.ReleaseMode)

	router := gin.New()
	router.Use(gin.Recovery(), metrics.Middleware())

	router.GET("/health", healthHandler(limiter, hub))
	router.GET("/metrics", metrics.Handler())

	return router
}

// healthHandler reports liveness plus the state of every hard dependency.
// Redis is hard: without it the limiter fails open and the gateway is
// unprotected, so an operator needs to see that immediately.
func healthHandler(limiter *redis.RateLimiter, hub *ws.Hub) gin.HandlerFunc {
	return func(c *gin.Context) {
		ctx, cancel := context.WithTimeout(c.Request.Context(), 2*time.Second)
		defer cancel()

		checks := gin.H{}
		status := http.StatusOK

		if err := limiter.Ping(ctx); err != nil {
			checks["redis"] = "unavailable"
			status = http.StatusServiceUnavailable
		} else {
			checks["redis"] = "ok"
		}

		c.JSON(status, gin.H{
			"status":            map[bool]string{true: "ok", false: "degraded"}[status == http.StatusOK],
			"service":           "gateway",
			"checks":            checks,
			"websocket_clients": hub.ClientCount(),
		})
	}
}

func splitAndTrim(csv string) []string {
	if csv == "" {
		return nil
	}
	parts := strings.Split(csv, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if trimmed := strings.TrimSpace(p); trimmed != "" {
			out = append(out, trimmed)
		}
	}
	return out
}

func logLevel() slog.Level {
	switch strings.ToLower(os.Getenv("LOG_LEVEL")) {
	case "debug":
		return slog.LevelDebug
	case "warn":
		return slog.LevelWarn
	case "error":
		return slog.LevelError
	default:
		return slog.LevelInfo
	}
}
