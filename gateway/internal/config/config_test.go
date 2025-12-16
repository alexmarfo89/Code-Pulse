package config

import (
	"strings"
	"testing"
	"time"
)

// setRequired sets the two secrets Load refuses to default, so each test only
// has to declare what it is actually varying.
func setRequired(t *testing.T) {
	t.Helper()
	t.Setenv("GITHUB_WEBHOOK_SECRET", "webhook-secret")
	t.Setenv("JWT_SECRET", "jwt-secret")
}

func TestLoadAppliesDefaults(t *testing.T) {
	setRequired(t)

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() returned error: %v", err)
	}

	checks := []struct {
		name string
		got  any
		want any
	}{
		{"Port", cfg.Port, "8081"},
		{"JWTIssuer", cfg.JWTIssuer, "codepulse-gateway"},
		{"JWTTTL", cfg.JWTTTL, time.Hour},
		{"RedisURL", cfg.RedisURL, "redis://redis:6379"},
		{"RateLimitRPS", cfg.RateLimitRPS, 20},
		{"RateLimitWindow", cfg.RateLimitWindow, time.Second},
		{"OrchestratorURL", cfg.OrchestratorURL, "http://orchestrator:8080"},
		{"PrometheusURL", cfg.PrometheusURL, "http://prometheus:9090"},
		{"ShutdownTimeout", cfg.ShutdownTimeout, 15 * time.Second},
	}

	for _, c := range checks {
		if c.got != c.want {
			t.Errorf("%s = %v, want %v", c.name, c.got, c.want)
		}
	}
}

func TestLoadRequiresBothSecrets(t *testing.T) {
	cases := []struct {
		name    string
		webhook string
		jwt     string
		missing []string
	}{
		{"neither", "", "", []string{"GITHUB_WEBHOOK_SECRET", "JWT_SECRET"}},
		{"no webhook secret", "", "jwt", []string{"GITHUB_WEBHOOK_SECRET"}},
		{"no jwt secret", "webhook", "", []string{"JWT_SECRET"}},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("GITHUB_WEBHOOK_SECRET", tc.webhook)
			t.Setenv("JWT_SECRET", tc.jwt)

			_, err := Load()
			if err == nil {
				t.Fatal("Load() succeeded without a required secret")
			}
			for _, name := range tc.missing {
				if !strings.Contains(err.Error(), name) {
					t.Errorf("error %q does not name the missing %s", err, name)
				}
			}
		})
	}
}

func TestLoadRejectsNonPositiveRateLimit(t *testing.T) {
	setRequired(t)

	for _, value := range []string{"0", "-5"} {
		t.Run(value, func(t *testing.T) {
			t.Setenv("RATE_LIMIT_RPS", value)

			if _, err := Load(); err == nil {
				t.Fatalf("Load() accepted RATE_LIMIT_RPS=%s", value)
			}
		})
	}
}

func TestUnparseableValuesFallBackToDefaults(t *testing.T) {
	setRequired(t)
	// A typo in a tuning knob should not take the gateway down; it falls back
	// to the default. Only genuinely unsafe configuration is fatal.
	t.Setenv("RATE_LIMIT_RPS", "not-a-number")
	t.Setenv("JWT_TTL", "not-a-duration")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() returned error: %v", err)
	}
	if cfg.RateLimitRPS != 20 {
		t.Errorf("RateLimitRPS = %d, want the default 20", cfg.RateLimitRPS)
	}
	if cfg.JWTTTL != time.Hour {
		t.Errorf("JWTTTL = %v, want the default 1h", cfg.JWTTTL)
	}
}

func TestOverridesAreHonoured(t *testing.T) {
	setRequired(t)
	t.Setenv("GATEWAY_PORT", "9999")
	t.Setenv("JWT_TTL", "15m")
	t.Setenv("RATE_LIMIT_RPS", "100")
	t.Setenv("RATE_LIMIT_WINDOW", "5s")
	t.Setenv("ORCHESTRATOR_URL", "http://orch.internal:8080")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() returned error: %v", err)
	}

	if cfg.Port != "9999" {
		t.Errorf("Port = %q", cfg.Port)
	}
	if cfg.JWTTTL != 15*time.Minute {
		t.Errorf("JWTTTL = %v", cfg.JWTTTL)
	}
	if cfg.RateLimitRPS != 100 {
		t.Errorf("RateLimitRPS = %d", cfg.RateLimitRPS)
	}
	if cfg.RateLimitWindow != 5*time.Second {
		t.Errorf("RateLimitWindow = %v", cfg.RateLimitWindow)
	}
	if cfg.OrchestratorURL != "http://orch.internal:8080" {
		t.Errorf("OrchestratorURL = %q", cfg.OrchestratorURL)
	}
}

func TestDatabaseURLIsAssembledFromParts(t *testing.T) {
	setRequired(t)
	t.Setenv("DATABASE_URL", "")
	t.Setenv("DB_USER", "app")
	t.Setenv("DB_PASSWORD", "hunter2")
	t.Setenv("DB_HOST", "db.internal")
	t.Setenv("DB_PORT", "6543")
	t.Setenv("DB_NAME", "codepulse")
	t.Setenv("DB_SSLMODE", "require")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() returned error: %v", err)
	}

	want := "postgres://app:hunter2@db.internal:6543/codepulse?sslmode=require"
	if cfg.DatabaseURL != want {
		t.Fatalf("DatabaseURL = %q, want %q", cfg.DatabaseURL, want)
	}
}

func TestExplicitDatabaseURLWins(t *testing.T) {
	setRequired(t)
	t.Setenv("DB_HOST", "ignored.internal")
	t.Setenv("DATABASE_URL", "postgres://someone@elsewhere/db?sslmode=verify-full")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load() returned error: %v", err)
	}

	if cfg.DatabaseURL != "postgres://someone@elsewhere/db?sslmode=verify-full" {
		t.Fatalf("DatabaseURL = %q, want the explicit DSN", cfg.DatabaseURL)
	}
}
