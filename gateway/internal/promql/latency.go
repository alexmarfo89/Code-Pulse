package promql

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"
)

// Window is a supported look-back period for the latency report.
type Window struct {
	Span time.Duration
	// RateRange is the PromQL range vector for rate(). It must cover several
	// scrape intervals or quantiles flap between empty and noisy.
	RateRange string
}

// Windows are the only periods a caller may request. A free-form range would
// let one dashboard request a 30-day, 15-second-step query and stall
// Prometheus for everybody.
var Windows = map[string]Window{
	"15m": {Span: 15 * time.Minute, RateRange: "1m"},
	"1h":  {Span: time.Hour, RateRange: "2m"},
	"6h":  {Span: 6 * time.Hour, RateRange: "5m"},
	"24h": {Span: 24 * time.Hour, RateRange: "15m"},
}

// pointsPerSeries keeps every window at the same chart resolution.
const pointsPerSeries = 120

// cacheTTL is short enough that the page still feels live, and long enough
// that a room full of open dashboards costs Prometheus one evaluation.
const cacheTTL = 10 * time.Second

// queries maps each series name to a PromQL template; %s is the rate range.
//
// Gateway latency excludes /ws, whose duration is the life of the socket, and
// /webhook/github, which waits on the whole pipeline and is reported as
// pipeline latency instead. Both would otherwise swamp the 80ms gateway SLO.
var queries = map[string]string{
	"pipeline_p50": `histogram_quantile(0.50, sum by (le) (rate(codepulse_pipeline_duration_seconds_bucket[%s])))`,
	"pipeline_p95": `histogram_quantile(0.95, sum by (le) (rate(codepulse_pipeline_duration_seconds_bucket[%s])))`,
	"pipeline_p99": `histogram_quantile(0.99, sum by (le) (rate(codepulse_pipeline_duration_seconds_bucket[%s])))`,
	"ml_p50":       `histogram_quantile(0.50, sum by (le) (rate(codepulse_ml_score_duration_seconds_bucket[%s])))`,
	"ml_p95":       `histogram_quantile(0.95, sum by (le) (rate(codepulse_ml_score_duration_seconds_bucket[%s])))`,
	"gateway_p50":  `histogram_quantile(0.50, sum by (le) (rate(codepulse_gateway_request_duration_seconds_bucket{route!~"/ws|/webhook/github"}[%s])))`,
	"gateway_p99":  `histogram_quantile(0.99, sum by (le) (rate(codepulse_gateway_request_duration_seconds_bucket{route!~"/ws|/webhook/github"}[%s])))`,
	"gateway_rps":  `sum(rate(codepulse_gateway_requests_total[%s]))`,
	"gateway_error_ratio": `sum(rate(codepulse_gateway_requests_total{status=~"5.."}[%s]))` +
		` / clamp_min(sum(rate(codepulse_gateway_requests_total[%s])), 1e-9)`,
	"pipeline_throughput": `sum(rate(codepulse_pipeline_duration_seconds_count[%s]))`,
}

// Report is the payload served to the dashboard.
type Report struct {
	Window      string              `json:"window"`
	StepSeconds float64             `json:"step_seconds"`
	GeneratedAt time.Time           `json:"generated_at"`
	Series      map[string][]Sample `json:"series"`
	// Failed lists series whose query errored, so the UI can distinguish
	// "no traffic" from "could not ask".
	Failed []string `json:"failed"`
}

// rangeQuerier is the slice of Client the report needs, so tests can stub it.
type rangeQuerier interface {
	Range(ctx context.Context, query string, start, end time.Time, step time.Duration) ([]Sample, error)
}

// LatencyReporter assembles and caches latency reports.
type LatencyReporter struct {
	client rangeQuerier
	now    func() time.Time

	mu    sync.Mutex
	cache map[string]cachedReport
}

type cachedReport struct {
	report  *Report
	expires time.Time
}

// NewLatencyReporter returns a reporter backed by client.
func NewLatencyReporter(client rangeQuerier) *LatencyReporter {
	return &LatencyReporter{client: client, now: time.Now, cache: map[string]cachedReport{}}
}

var (
	// ErrUnknownWindow is returned for a window outside the supported set.
	ErrUnknownWindow = errors.New("promql: unknown window")
	// ErrUnavailable means every query failed, so there is nothing to show.
	ErrUnavailable = errors.New("promql: prometheus unavailable")
)

// Report returns the latency report for a named window.
func (r *LatencyReporter) Report(ctx context.Context, window string) (*Report, error) {
	spec, ok := Windows[window]
	if !ok {
		return nil, ErrUnknownWindow
	}

	r.mu.Lock()
	if hit, ok := r.cache[window]; ok && r.now().Before(hit.expires) {
		r.mu.Unlock()
		return hit.report, nil
	}
	r.mu.Unlock()

	report := r.build(ctx, window, spec)
	if len(report.Failed) == len(queries) {
		return nil, ErrUnavailable
	}

	r.mu.Lock()
	r.cache[window] = cachedReport{report: report, expires: r.now().Add(cacheTTL)}
	r.mu.Unlock()

	return report, nil
}

func (r *LatencyReporter) build(ctx context.Context, window string, spec Window) *Report {
	end := r.now().Truncate(time.Second)
	start := end.Add(-spec.Span)
	step := spec.Span / pointsPerSeries

	report := &Report{
		Window:      window,
		StepSeconds: step.Seconds(),
		GeneratedAt: end.UTC(),
		Series:      make(map[string][]Sample, len(queries)),
		Failed:      []string{},
	}

	var (
		mu sync.Mutex
		wg sync.WaitGroup
	)
	for name, template := range queries {
		wg.Add(1)
		go func(name, query string) {
			defer wg.Done()

			samples, err := r.client.Range(ctx, query, start, end, step)

			mu.Lock()
			defer mu.Unlock()
			if err != nil {
				slog.Warn("latency query failed", "series", name, "error", err)
				report.Series[name] = []Sample{}
				report.Failed = append(report.Failed, name)
				return
			}
			report.Series[name] = samples
		}(name, expand(template, spec.RateRange))
	}
	wg.Wait()

	return report
}

// expand substitutes the rate range into every %s in the template.
func expand(template, rateRange string) string {
	args := make([]any, countVerbs(template))
	for i := range args {
		args[i] = rateRange
	}
	return fmt.Sprintf(template, args...)
}

func countVerbs(s string) int {
	n := 0
	for i := 0; i+1 < len(s); i++ {
		if s[i] == '%' && s[i+1] == 's' {
			n++
		}
	}
	return n
}
