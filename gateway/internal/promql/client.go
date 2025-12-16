// Package promql runs range queries against the Prometheus HTTP API.
//
// The dashboard never talks to Prometheus directly: Prometheus has no
// authentication of its own, so exposing it to browsers would publish every
// metric the stack emits. The gateway instead serves a fixed set of named
// queries behind the same JWT check as the rest of the API.
package promql

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// maxResponseBytes bounds a single query response. A dashboard range query
// returns a few hundred points; anything larger is a misconfigured query.
const maxResponseBytes = 4 << 20

// Sample is one point of a series, encoded as [unixSeconds, value] to keep
// the payload compact.
type Sample [2]float64

// Client queries one Prometheus server.
type Client struct {
	base *url.URL
	http *http.Client
}

// New builds a Client for the Prometheus base URL.
func New(rawURL string, timeout time.Duration) (*Client, error) {
	base, err := url.Parse(strings.TrimRight(rawURL, "/"))
	if err != nil || base.Scheme == "" || base.Host == "" {
		return nil, fmt.Errorf("promql: invalid prometheus url %q", rawURL)
	}
	return &Client{base: base, http: &http.Client{Timeout: timeout}}, nil
}

type rangeResponse struct {
	Status    string `json:"status"`
	ErrorType string `json:"errorType"`
	Error     string `json:"error"`
	Data      struct {
		ResultType string `json:"resultType"`
		Result     []struct {
			Values [][2]json.RawMessage `json:"values"`
		} `json:"result"`
	} `json:"data"`
}

// Range evaluates query over [start, end] and returns its first series.
//
// Every dashboard query aggregates to a single series, so additional series
// would indicate a query bug rather than data worth plotting. Points that are
// NaN or infinite — histogram_quantile over an empty window — are dropped,
// since JSON cannot carry them and a gap is the honest rendering.
func (c *Client) Range(ctx context.Context, query string, start, end time.Time, step time.Duration) ([]Sample, error) {
	params := url.Values{}
	params.Set("query", query)
	params.Set("start", strconv.FormatInt(start.Unix(), 10))
	params.Set("end", strconv.FormatInt(end.Unix(), 10))
	params.Set("step", strconv.FormatFloat(step.Seconds(), 'f', -1, 64))

	endpoint := c.base.JoinPath("/api/v1/query_range")
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint.String(), strings.NewReader(params.Encode()))
	if err != nil {
		return nil, fmt.Errorf("promql: build request: %w", err)
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := c.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("promql: query prometheus: %w", err)
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return nil, fmt.Errorf("promql: read response: %w", err)
	}

	var parsed rangeResponse
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("promql: decode response (HTTP %d): %w", resp.StatusCode, err)
	}
	if parsed.Status != "success" {
		return nil, fmt.Errorf("promql: %s: %s", parsed.ErrorType, parsed.Error)
	}
	if parsed.Data.ResultType != "matrix" {
		return nil, fmt.Errorf("promql: expected matrix result, got %q", parsed.Data.ResultType)
	}
	if len(parsed.Data.Result) == 0 {
		return []Sample{}, nil
	}

	values := parsed.Data.Result[0].Values
	samples := make([]Sample, 0, len(values))
	for _, pair := range values {
		sample, ok, err := decodePair(pair)
		if err != nil {
			return nil, err
		}
		if ok {
			samples = append(samples, sample)
		}
	}
	return samples, nil
}

// decodePair parses Prometheus's [<unix float>, "<value string>"] encoding.
func decodePair(pair [2]json.RawMessage) (Sample, bool, error) {
	var ts float64
	if err := json.Unmarshal(pair[0], &ts); err != nil {
		return Sample{}, false, fmt.Errorf("promql: bad timestamp: %w", err)
	}

	var raw string
	if err := json.Unmarshal(pair[1], &raw); err != nil {
		return Sample{}, false, fmt.Errorf("promql: bad value: %w", err)
	}

	value, err := strconv.ParseFloat(raw, 64)
	if err != nil {
		return Sample{}, false, fmt.Errorf("promql: bad value %q: %w", raw, err)
	}
	if math.IsNaN(value) || math.IsInf(value, 0) {
		return Sample{}, false, nil
	}
	return Sample{ts, value}, true, nil
}
