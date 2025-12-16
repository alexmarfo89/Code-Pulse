// Package config loads gateway configuration from the process environment.
package config

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config is the fully resolved gateway configuration.
type Config struct {
	Port                string
	GithubWebhookSecret string
	JWTSecret           string
	JWTIssuer           string
	JWTTTL              time.Duration
	RedisURL            string
	RateLimitRPS        int
	RateLimitWindow     time.Duration
	OrchestratorURL     string
	PrometheusURL       string
	DatabaseURL         string
	ShutdownTimeout     time.Duration
}

// Load reads configuration from the environment and validates it.
//
// Secrets have no defaults on purpose: booting a gateway with a blank webhook
// secret or JWT signing key would silently accept forged requests, so we fail
// fast instead.
func Load() (*Config, error) {
	cfg := &Config{
		Port:                env("GATEWAY_PORT", "8081"),
		GithubWebhookSecret: os.Getenv("GITHUB_WEBHOOK_SECRET"),
		JWTSecret:           os.Getenv("JWT_SECRET"),
		JWTIssuer:           env("JWT_ISSUER", "codepulse-gateway"),
		JWTTTL:              envDuration("JWT_TTL", time.Hour),
		RedisURL:            env("REDIS_URL", "redis://redis:6379"),
		RateLimitRPS:        envInt("RATE_LIMIT_RPS", 20),
		RateLimitWindow:     envDuration("RATE_LIMIT_WINDOW", time.Second),
		OrchestratorURL:     env("ORCHESTRATOR_URL", "http://orchestrator:8080"),
		PrometheusURL:       env("PROMETHEUS_URL", "http://prometheus:9090"),
		ShutdownTimeout:     envDuration("SHUTDOWN_TIMEOUT", 15*time.Second),
	}
	cfg.DatabaseURL = databaseURL()

	var missing []string
	if cfg.GithubWebhookSecret == "" {
		missing = append(missing, "GITHUB_WEBHOOK_SECRET")
	}
	if cfg.JWTSecret == "" {
		missing = append(missing, "JWT_SECRET")
	}
	if len(missing) > 0 {
		return nil, fmt.Errorf("missing required environment variables: %s", strings.Join(missing, ", "))
	}
	if cfg.RateLimitRPS <= 0 {
		return nil, fmt.Errorf("RATE_LIMIT_RPS must be positive, got %d", cfg.RateLimitRPS)
	}

	return cfg, nil
}

// databaseURL prefers an explicit DSN and otherwise assembles one from the
// discrete DB_* variables shared across the stack.
func databaseURL() string {
	if dsn := os.Getenv("DATABASE_URL"); dsn != "" {
		return dsn
	}
	return fmt.Sprintf(
		"postgres://%s:%s@%s:%s/%s?sslmode=%s",
		env("DB_USER", "codepulse"),
		env("DB_PASSWORD", "codepulse"),
		env("DB_HOST", "postgres"),
		env("DB_PORT", "5432"),
		env("DB_NAME", "codepulse"),
		env("DB_SSLMODE", "disable"),
	)
}

func env(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func envInt(key string, fallback int) int {
	v := os.Getenv(key)
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return fallback
	}
	return n
}

func envDuration(key string, fallback time.Duration) time.Duration {
	v := os.Getenv(key)
	if v == "" {
		return fallback
	}
	d, err := time.ParseDuration(v)
	if err != nil {
		return fallback
	}
	return d
}
