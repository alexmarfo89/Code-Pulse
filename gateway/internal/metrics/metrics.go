// Package metrics exposes the gateway's Prometheus instrumentation.
package metrics

import (
	"strconv"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

const namespace = "codepulse_gateway"

// Registry is a dedicated registry rather than the global default, so tests
// can assert on a clean collector set and nothing gets registered twice.
var Registry = prometheus.NewRegistry()

var (
	// RequestsTotal counts every HTTP request the gateway serves.
	RequestsTotal = prometheus.NewCounterVec(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "requests_total",
		Help:      "Total HTTP requests handled by the gateway.",
	}, []string{"method", "route", "status"})

	// RequestDuration tracks end-to-end handler latency.
	//
	// Buckets are clustered below 100ms because the gateway SLO is a p99 of
	// 80ms; the default Prometheus buckets have no resolution in that band.
	RequestDuration = prometheus.NewHistogramVec(prometheus.HistogramOpts{
		Namespace: namespace,
		Name:      "request_duration_seconds",
		Help:      "HTTP request latency in seconds.",
		Buckets:   []float64{0.001, 0.0025, 0.005, 0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56},
	}, []string{"method", "route"})

	// WebhooksTotal breaks deliveries down by outcome.
	WebhooksTotal = prometheus.NewCounterVec(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "webhooks_total",
		Help:      "GitHub webhook deliveries by outcome.",
	}, []string{"outcome"})

	// RateLimitedTotal counts requests rejected by the sliding window.
	RateLimitedTotal = prometheus.NewCounter(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "rate_limited_total",
		Help:      "Requests rejected by the rate limiter.",
	})

	// WebSocketClients is the number of live dashboard subscribers.
	WebSocketClients = prometheus.NewGauge(prometheus.GaugeOpts{
		Namespace: namespace,
		Name:      "websocket_clients",
		Help:      "Currently connected WebSocket clients.",
	})

	// WebSocketDroppedTotal counts slow consumers evicted by the hub.
	WebSocketDroppedTotal = prometheus.NewCounter(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "websocket_dropped_total",
		Help:      "WebSocket clients disconnected for failing to keep up.",
	})

	// SseFramesTotal counts frames consumed from the orchestrator stream.
	SseFramesTotal = prometheus.NewCounter(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "sse_frames_total",
		Help:      "Frames received from the orchestrator SSE stream.",
	})

	// LoginAttemptsTotal breaks authentication attempts down by result.
	LoginAttemptsTotal = prometheus.NewCounterVec(prometheus.CounterOpts{
		Namespace: namespace,
		Name:      "login_attempts_total",
		Help:      "Authentication attempts by result.",
	}, []string{"result"})
)

func init() {
	Registry.MustRegister(
		RequestsTotal,
		RequestDuration,
		WebhooksTotal,
		RateLimitedTotal,
		WebSocketClients,
		WebSocketDroppedTotal,
		SseFramesTotal,
		LoginAttemptsTotal,
		collectors.NewGoCollector(),
		collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}),
	)
}

// Handler serves the Prometheus exposition endpoint.
func Handler() gin.HandlerFunc {
	h := promhttp.HandlerFor(Registry, promhttp.HandlerOpts{
		Registry:          Registry,
		EnableOpenMetrics: true,
	})
	return func(c *gin.Context) { h.ServeHTTP(c.Writer, c.Request) }
}

// Middleware records the counter and histogram for every request.
//
// The route label is the matched Gin route template, never the raw path:
// labelling by raw path would let any caller mint unbounded time series.
func Middleware() gin.HandlerFunc {
	return func(c *gin.Context) {
		start := time.Now()
		c.Next()

		route := c.FullPath()
		if route == "" {
			route = "unmatched"
		}
		elapsed := time.Since(start).Seconds()

		RequestsTotal.WithLabelValues(c.Request.Method, route, strconv.Itoa(c.Writer.Status())).Inc()
		RequestDuration.WithLabelValues(c.Request.Method, route).Observe(elapsed)
	}
}
