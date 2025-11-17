// Package redis implements the gateway's distributed sliding-window rate
// limiter. Redis holds the only mutable state in the gateway, which keeps
// gateway replicas interchangeable and horizontally scalable.
package redis

import (
	"context"
	"fmt"
	"log/slog"
	"math"
	"math/rand"
	"net/http"
	"strconv"
	"time"

	"github.com/gin-gonic/gin"
	goredis "github.com/redis/go-redis/v9"

	"github.com/alexmarfo89/Code-Pulse/gateway/internal/metrics"
)

// slidingWindow trims expired hits, counts what remains and admits the caller
// if there is headroom — atomically, so concurrent gateway replicas cannot
// race past the limit.
//
// KEYS[1] bucket key
// ARGV[1] now (unix ms)   ARGV[2] window (ms)
// ARGV[3] limit           ARGV[4] unique member id
//
// Returns {allowed, remaining, retry_after_ms}.
var slidingWindow = goredis.NewScript(`
local key    = KEYS[1]
local now    = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local limit  = tonumber(ARGV[3])
local member = ARGV[4]

redis.call('ZREMRANGEBYSCORE', key, 0, now - window)
local count = redis.call('ZCARD', key)

if count < limit then
  redis.call('ZADD', key, now, member)
  redis.call('PEXPIRE', key, window)
  return {1, limit - count - 1, 0}
end

local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
local retry = window
if oldest[2] then
  retry = (tonumber(oldest[2]) + window) - now
  if retry < 0 then retry = 0 end
end
redis.call('PEXPIRE', key, window)
return {0, 0, retry}
`)

// Decision is the outcome of a single rate-limit check.
type Decision struct {
	Allowed    bool
	Limit      int
	Remaining  int
	RetryAfter time.Duration
}

// RateLimiter enforces a per-key sliding window backed by Redis sorted sets.
type RateLimiter struct {
	client *goredis.Client
	limit  int
	window time.Duration
	prefix string
}

// NewRateLimiter dials Redis from a redis:// URL.
func NewRateLimiter(url string, limit int, window time.Duration) (*RateLimiter, error) {
	opts, err := goredis.ParseURL(url)
	if err != nil {
		return nil, fmt.Errorf("redis: parse url: %w", err)
	}
	if limit <= 0 {
		return nil, fmt.Errorf("redis: limit must be positive, got %d", limit)
	}
	if window <= 0 {
		return nil, fmt.Errorf("redis: window must be positive, got %s", window)
	}

	opts.MaxRetries = 2
	opts.DialTimeout = 3 * time.Second
	opts.ReadTimeout = 2 * time.Second
	opts.WriteTimeout = 2 * time.Second
	opts.PoolSize = 64

	return &RateLimiter{
		client: goredis.NewClient(opts),
		limit:  limit,
		window: window,
		prefix: "codepulse:ratelimit:",
	}, nil
}

// NewRateLimiterWithClient wires a limiter to an existing client. Tests use it
// with miniredis.
func NewRateLimiterWithClient(client *goredis.Client, limit int, window time.Duration) *RateLimiter {
	return &RateLimiter{client: client, limit: limit, window: window, prefix: "codepulse:ratelimit:"}
}

// Limit reports the configured requests-per-window.
func (r *RateLimiter) Limit() int { return r.limit }

// Allow consumes one unit of quota for key.
func (r *RateLimiter) Allow(ctx context.Context, key string) (Decision, error) {
	now := time.Now().UnixMilli()
	member := strconv.FormatInt(now, 10) + "-" + strconv.FormatInt(rand.Int63(), 36)

	res, err := slidingWindow.Run(ctx, r.client,
		[]string{r.prefix + key},
		now, r.window.Milliseconds(), r.limit, member,
	).Int64Slice()
	if err != nil {
		return Decision{}, fmt.Errorf("redis: sliding window: %w", err)
	}
	if len(res) != 3 {
		return Decision{}, fmt.Errorf("redis: sliding window returned %d values, want 3", len(res))
	}

	return Decision{
		Allowed:    res[0] == 1,
		Limit:      r.limit,
		Remaining:  int(res[1]),
		RetryAfter: time.Duration(res[2]) * time.Millisecond,
	}, nil
}

// KeyFunc derives the bucket key for a request. Authenticated traffic is
// bucketed per user id; unauthenticated webhook traffic falls back to the
// delivering repository.
type KeyFunc func(*gin.Context) string

// Middleware enforces the limit and sets the standard RateLimit-* headers.
//
// If Redis is unreachable the request is admitted rather than dropped: an
// outage of the limiter must not take webhook ingestion down with it. The
// failure is logged so the condition is still visible.
func (r *RateLimiter) Middleware(key KeyFunc) gin.HandlerFunc {
	return func(c *gin.Context) {
		bucket := key(c)
		if bucket == "" {
			bucket = c.ClientIP()
		}

		decision, err := r.Allow(c.Request.Context(), bucket)
		if err != nil {
			slog.Warn("rate limiter unavailable, failing open", "bucket", bucket, "error", err)
			c.Next()
			return
		}

		c.Header("RateLimit-Limit", strconv.Itoa(decision.Limit))
		c.Header("RateLimit-Remaining", strconv.Itoa(decision.Remaining))

		if !decision.Allowed {
			metrics.RateLimitedTotal.Inc()
			retry := int(math.Ceil(decision.RetryAfter.Seconds()))
			if retry < 1 {
				retry = 1
			}
			c.Header("Retry-After", strconv.Itoa(retry))
			c.AbortWithStatusJSON(http.StatusTooManyRequests, gin.H{
				"error":       "rate limit exceeded",
				"retry_after": retry,
			})
			return
		}

		c.Next()
	}
}

// Ping verifies connectivity; used by the health endpoint.
func (r *RateLimiter) Ping(ctx context.Context) error {
	if err := r.client.Ping(ctx).Err(); err != nil {
		return fmt.Errorf("redis: ping: %w", err)
	}
	return nil
}

// Close releases the connection pool.
func (r *RateLimiter) Close() error { return r.client.Close() }
