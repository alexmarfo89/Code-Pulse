package main

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"

	"github.com/alexmarfo89/Code-Pulse/gateway/internal/auth"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/httpx"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/metrics"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/promql"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/proxy"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/redis"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/store"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/webhook"
	"github.com/alexmarfo89/Code-Pulse/gateway/internal/ws"
)

// contextPayload holds the normalised PR event between the signature
// middleware and the forwarding handler.
const contextPayload = "codepulse.pr_event"

// maxWebhookBytes caps an inbound delivery. Diffs are large but not unbounded,
// and without a cap a single request could exhaust the gateway's memory.
const maxWebhookBytes = 8 << 20 // 8 MiB

type server struct {
	validator      *webhook.Validator
	jwt            *auth.Manager
	limiter        *redis.RateLimiter
	forwarder      *proxy.Forwarder
	hub            *ws.Hub
	users          *store.UserStore
	latency        *promql.LatencyReporter
	allowedOrigins []string
}

func (s *server) router() *gin.Engine {
	gin.SetMode(gin.ReleaseMode)

	router := gin.New()
	router.Use(gin.Recovery(), metrics.Middleware(), httpx.CORS(s.allowedOrigins))

	router.GET("/health", s.handleHealth)
	router.GET("/metrics", metrics.Handler())

	// Signature first, then quota, then forward: an unauthenticated caller
	// must never be able to consume a repository's rate-limit budget.
	router.POST("/webhook/github",
		s.verifySignature(),
		s.limiter.Middleware(webhookBucket),
		s.handleWebhook,
	)

	router.POST("/auth/login",
		s.limiter.Middleware(loginBucket),
		s.handleLogin,
	)

	router.GET("/ws", s.jwt.Middleware(), s.handleWebSocket)

	// Read-only passthrough for the dashboard. Only GET is exposed: the sole
	// way to create work is a signed webhook, and forwarding arbitrary
	// methods would hand a logged-in user the ingest API.
	router.GET("/api/*path", s.jwt.Middleware(), s.limiter.Middleware(readBucket), s.handleAPIRead)

	// Served by the gateway itself rather than proxied: Prometheus has no
	// auth, so it stays on the internal network and only these named
	// queries are reachable from a browser.
	router.GET("/observability/latency", s.jwt.Middleware(), s.limiter.Middleware(readBucket), s.handleLatency)

	return router
}

func (s *server) handleLatency(c *gin.Context) {
	window := c.DefaultQuery("window", "1h")

	ctx, cancel := context.WithTimeout(c.Request.Context(), 8*time.Second)
	defer cancel()

	report, err := s.latency.Report(ctx, window)
	switch {
	case errors.Is(err, promql.ErrUnknownWindow):
		c.JSON(http.StatusBadRequest, gin.H{"error": "window must be one of 15m, 1h, 6h, 24h"})
	case errors.Is(err, promql.ErrUnavailable):
		c.JSON(http.StatusBadGateway, gin.H{"error": "metrics backend unavailable"})
	case err != nil:
		slog.Error("latency report failed", "error", err)
		c.JSON(http.StatusInternalServerError, gin.H{"error": "internal error"})
	default:
		c.JSON(http.StatusOK, report)
	}
}

func (s *server) handleAPIRead(c *gin.Context) {
	s.forwarder.ForwardRead(c)
}

// verifySignature authenticates the delivery, then normalises it so the
// downstream limiter can bucket by repository.
func (s *server) verifySignature() gin.HandlerFunc {
	return func(c *gin.Context) {
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, maxWebhookBytes)

		body, err := io.ReadAll(c.Request.Body)
		if err != nil {
			metrics.WebhooksTotal.WithLabelValues("too_large").Inc()
			c.AbortWithStatusJSON(http.StatusRequestEntityTooLarge, gin.H{"error": "payload too large"})
			return
		}

		if err := s.validator.Validate(c.GetHeader(webhook.SignatureHeader), body); err != nil {
			metrics.WebhooksTotal.WithLabelValues("bad_signature").Inc()
			slog.Warn("rejected webhook delivery",
				"error", err,
				"delivery", c.GetHeader(webhook.DeliveryHeader),
				"remote", c.ClientIP(),
			)
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"error": "invalid signature"})
			return
		}

		payload, err := webhook.Normalise(body)
		if err != nil {
			var skip webhook.ErrNotAnalysable
			if errors.As(err, &skip) {
				metrics.WebhooksTotal.WithLabelValues("skipped").Inc()
				c.AbortWithStatusJSON(http.StatusAccepted, gin.H{"status": "skipped", "action": skip.Action})
				return
			}
			metrics.WebhooksTotal.WithLabelValues("malformed").Inc()
			c.AbortWithStatusJSON(http.StatusUnprocessableEntity, gin.H{"error": err.Error()})
			return
		}

		c.Set(contextPayload, payload)
		c.Next()
	}
}

func (s *server) handleWebhook(c *gin.Context) {
	payload, ok := c.MustGet(contextPayload).(webhook.PrEventRequest)
	if !ok {
		c.AbortWithStatusJSON(http.StatusInternalServerError, gin.H{"error": "internal error"})
		return
	}

	metrics.WebhooksTotal.WithLabelValues("accepted").Inc()
	slog.Info("forwarding pr event",
		"repo", payload.Repo,
		"pr", payload.GithubPRID,
		"language", payload.Language,
		"diff_bytes", len(payload.DiffText),
	)

	s.forwarder.ForwardJSON(c, "/api/pr-events", payload)
}

type loginRequest struct {
	Email    string `json:"email" binding:"required,email"`
	Password string `json:"password" binding:"required,min=8"`
}

func (s *server) handleLogin(c *gin.Context) {
	var req loginRequest
	if err := c.ShouldBindJSON(&req); err != nil {
		metrics.LoginAttemptsTotal.WithLabelValues("malformed").Inc()
		c.JSON(http.StatusBadRequest, gin.H{"error": "email and password are required"})
		return
	}

	ctx, cancel := context.WithTimeout(c.Request.Context(), 5*time.Second)
	defer cancel()

	user, err := s.users.Authenticate(ctx, req.Email, req.Password)
	if err != nil {
		if errors.Is(err, store.ErrInvalidCredentials) {
			metrics.LoginAttemptsTotal.WithLabelValues("rejected").Inc()
			c.JSON(http.StatusUnauthorized, gin.H{"error": "invalid credentials"})
			return
		}
		metrics.LoginAttemptsTotal.WithLabelValues("error").Inc()
		slog.Error("authentication backend failure", "error", err)
		c.JSON(http.StatusServiceUnavailable, gin.H{"error": "authentication unavailable"})
		return
	}

	token, err := s.jwt.Issue(user.ID, user.Email)
	if err != nil {
		metrics.LoginAttemptsTotal.WithLabelValues("error").Inc()
		slog.Error("token issuance failed", "error", err)
		c.JSON(http.StatusInternalServerError, gin.H{"error": "could not issue token"})
		return
	}

	metrics.LoginAttemptsTotal.WithLabelValues("success").Inc()
	c.JSON(http.StatusOK, gin.H{
		"access_token": token,
		"token_type":   "Bearer",
		"expires_in":   int(s.jwt.TTL().Seconds()),
		"user": gin.H{
			"id":    user.ID,
			"email": user.Email,
		},
	})
}

func (s *server) handleWebSocket(c *gin.Context) {
	claims, ok := auth.ClaimsFrom(c)
	if !ok {
		c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"error": "unauthorized"})
		return
	}
	s.hub.Handle(c, claims.Subject)
}

func (s *server) handleHealth(c *gin.Context) {
	ctx, cancel := context.WithTimeout(c.Request.Context(), 2*time.Second)
	defer cancel()

	checks := gin.H{}
	healthy := true

	if err := s.limiter.Ping(ctx); err != nil {
		checks["redis"] = "unavailable"
		healthy = false
	} else {
		checks["redis"] = "ok"
	}

	if err := s.users.Ping(ctx); err != nil {
		checks["postgres"] = "unavailable"
		healthy = false
	} else {
		checks["postgres"] = "ok"
	}

	status := http.StatusOK
	label := "ok"
	if !healthy {
		status = http.StatusServiceUnavailable
		label = "degraded"
	}

	c.JSON(status, gin.H{
		"status":            label,
		"service":           "gateway",
		"version":           version,
		"checks":            checks,
		"websocket_clients": s.hub.ClientCount(),
	})
}

// webhookBucket meters each repository independently so one busy monorepo
// cannot starve every other repo's deliveries.
func webhookBucket(c *gin.Context) string {
	if v, ok := c.Get(contextPayload); ok {
		if payload, ok := v.(webhook.PrEventRequest); ok {
			return "repo:" + payload.Repo
		}
	}
	return "ip:" + c.ClientIP()
}

// loginBucket meters credential stuffing by source address.
func loginBucket(c *gin.Context) string {
	return "login:" + c.ClientIP()
}

// readBucket meters dashboard reads per authenticated user, so one runaway
// browser tab cannot exhaust the orchestrator's connection pool.
func readBucket(c *gin.Context) string {
	if claims, ok := auth.ClaimsFrom(c); ok {
		return "read:" + claims.Subject
	}
	return "read:" + c.ClientIP()
}
