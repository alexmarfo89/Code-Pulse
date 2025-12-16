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

	"github.com/alexmarfo89/Code-Pulse/gateway/internal/auth"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/config"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/promql"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/proxy"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/redis"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/store"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/webhook"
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

	validator, err := webhook.NewValidator(cfg.GithubWebhookSecret)
	if err != nil {
		return err
	}

	jwtManager, err := auth.NewManager(cfg.JWTSecret, cfg.JWTIssuer, cfg.JWTTTL)
	if err != nil {
		return err
	}

	limiter, err := redis.NewRateLimiter(cfg.RedisURL, cfg.RateLimitRPS, cfg.RateLimitWindow)
	if err != nil {
		return err
	}
	defer func() { _ = limiter.Close() }()

	// The gateway authenticates to the orchestrator as itself, using the same
	// shared secret it signs user tokens with.
	serviceToken := jwtManager.ServiceTokenProvider("codepulse-gateway", "gateway@codepulse.internal")

	forwarder, err := proxy.New(cfg.OrchestratorURL, serviceToken)
	if err != nil {
		return err
	}

	users, err := store.NewUserStore(ctx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer users.Close()

	prometheus, err := promql.New(cfg.PrometheusURL, 5*time.Second)
	if err != nil {
		return err
	}

	// One list governs both the WebSocket upgrade check and CORS: they are
	// the same trust decision about which dashboard origins may talk to us.
	allowedOrigins := splitAndTrim(os.Getenv("WS_ALLOWED_ORIGINS"))

	hub := ws.NewHub(allowedOrigins)
	go hub.Run(ctx)
	go hub.ConsumeSSE(ctx, strings.TrimRight(cfg.OrchestratorURL, "/")+"/api/stream", serviceToken)

	srv := &http.Server{
		Addr: ":" + cfg.Port,
		Handler: (&server{
			validator:      validator,
			jwt:            jwtManager,
			limiter:        limiter,
			forwarder:      forwarder,
			hub:            hub,
			users:          users,
			latency:        promql.NewLatencyReporter(prometheus),
			allowedOrigins: allowedOrigins,
		}).router(),
		ReadHeaderTimeout: 5 * time.Second,
		// No WriteTimeout: /ws hijacks the connection for the life of the
		// subscription, and a write deadline would sever it mid-stream.
		ReadTimeout: 30 * time.Second,
		IdleTimeout: 120 * time.Second,
	}

	serverErr := make(chan error, 1)
	go func() {
		slog.Info("gateway listening",
			"addr", srv.Addr,
			"orchestrator", cfg.OrchestratorURL,
			"rate_limit_rps", cfg.RateLimitRPS,
		)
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

	return srv.Shutdown(shutdownCtx)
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
