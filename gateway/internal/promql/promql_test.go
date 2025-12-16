package promql

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestRangeDecodesMatrixAndDropsNaN(t *testing.T) {
	var gotQuery, gotStep string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/query_range" {
			t.Errorf("unexpected path %q", r.URL.Path)
		}
		_ = r.ParseForm()
		gotQuery = r.PostForm.Get("query")
		gotStep = r.PostForm.Get("step")
		_, _ = w.Write([]byte(`{"status":"success","data":{"resultType":"matrix","result":[
			{"metric":{},"values":[[1700000000,"0.25"],[1700000030,"NaN"],[1700000060,"+Inf"],[1700000090,"1.5"]]}
		]}}`))
	}))
	defer srv.Close()

	client, err := New(srv.URL+"/", time.Second)
	if err != nil {
		t.Fatal(err)
	}

	samples, err := client.Range(context.Background(), "up", time.Unix(0, 0), time.Unix(60, 0), 30*time.Second)
	if err != nil {
		t.Fatalf("Range: %v", err)
	}

	if gotQuery != "up" || gotStep != "30" {
		t.Errorf("sent query=%q step=%q", gotQuery, gotStep)
	}
	want := []Sample{{1700000000, 0.25}, {1700000090, 1.5}}
	if len(samples) != len(want) {
		t.Fatalf("got %v, want %v", samples, want)
	}
	for i := range want {
		if samples[i] != want[i] {
			t.Errorf("sample %d = %v, want %v", i, samples[i], want[i])
		}
	}
}

func TestRangeEmptyResultIsNotAnError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"status":"success","data":{"resultType":"matrix","result":[]}}`))
	}))
	defer srv.Close()

	client, _ := New(srv.URL, time.Second)
	samples, err := client.Range(context.Background(), "up", time.Now(), time.Now(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if samples == nil || len(samples) != 0 {
		t.Errorf("want empty non-nil slice, got %#v", samples)
	}
}

func TestRangeSurfacesPrometheusErrors(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"status":"error","errorType":"bad_data","error":"parse error"}`))
	}))
	defer srv.Close()

	client, _ := New(srv.URL, time.Second)
	_, err := client.Range(context.Background(), "sum(", time.Now(), time.Now(), time.Second)
	if err == nil || !strings.Contains(err.Error(), "parse error") {
		t.Fatalf("want parse error, got %v", err)
	}
}

func TestNewRejectsInvalidURL(t *testing.T) {
	for _, raw := range []string{"", "prometheus:9090", "://nope"} {
		if _, err := New(raw, time.Second); err == nil {
			t.Errorf("New(%q) accepted an invalid url", raw)
		}
	}
}

type stubQuerier struct {
	mu    sync.Mutex
	calls int
	fail  func(query string) bool
}

func (s *stubQuerier) Range(_ context.Context, query string, _, _ time.Time, _ time.Duration) ([]Sample, error) {
	s.mu.Lock()
	s.calls++
	s.mu.Unlock()
	if s.fail != nil && s.fail(query) {
		return nil, errors.New("boom")
	}
	return []Sample{{1, 0.5}}, nil
}

func TestReportRejectsUnknownWindow(t *testing.T) {
	reporter := NewLatencyReporter(&stubQuerier{})
	if _, err := reporter.Report(context.Background(), "30d"); !errors.Is(err, ErrUnknownWindow) {
		t.Fatalf("want ErrUnknownWindow, got %v", err)
	}
}

func TestReportRunsEveryQueryAndCaches(t *testing.T) {
	stub := &stubQuerier{}
	reporter := NewLatencyReporter(stub)
	now := time.Unix(1_700_000_000, 0)
	reporter.now = func() time.Time { return now }

	report, err := reporter.Report(context.Background(), "1h")
	if err != nil {
		t.Fatal(err)
	}
	if len(report.Series) != len(queries) || len(report.Failed) != 0 {
		t.Fatalf("series=%d failed=%v", len(report.Series), report.Failed)
	}
	if report.StepSeconds != 30 {
		t.Errorf("1h over %d points should step 30s, got %v", pointsPerSeries, report.StepSeconds)
	}

	if _, err := reporter.Report(context.Background(), "1h"); err != nil {
		t.Fatal(err)
	}
	if stub.calls != len(queries) {
		t.Errorf("cached report re-queried prometheus: %d calls", stub.calls)
	}

	now = now.Add(cacheTTL + time.Second)
	if _, err := reporter.Report(context.Background(), "1h"); err != nil {
		t.Fatal(err)
	}
	if stub.calls != 2*len(queries) {
		t.Errorf("expired cache was not refreshed: %d calls", stub.calls)
	}
}

func TestReportToleratesPartialFailure(t *testing.T) {
	stub := &stubQuerier{fail: func(q string) bool { return strings.Contains(q, "codepulse_ml_") }}
	report, err := NewLatencyReporter(stub).Report(context.Background(), "15m")
	if err != nil {
		t.Fatal(err)
	}
	if len(report.Failed) != 2 {
		t.Errorf("want both ML series flagged, got %v", report.Failed)
	}
	if got := report.Series["ml_p95"]; got == nil || len(got) != 0 {
		t.Errorf("failed series should be present and empty, got %#v", got)
	}
	if len(report.Series["pipeline_p95"]) != 1 {
		t.Error("healthy series should still be populated")
	}
}

func TestReportFailsWhenPrometheusIsDown(t *testing.T) {
	stub := &stubQuerier{fail: func(string) bool { return true }}
	if _, err := NewLatencyReporter(stub).Report(context.Background(), "6h"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("want ErrUnavailable, got %v", err)
	}
}

func TestExpandFillsEveryRateRange(t *testing.T) {
	got := expand(queries["gateway_error_ratio"], "5m")
	if strings.Contains(got, "%") {
		t.Fatalf("unexpanded verb in %q", got)
	}
	if strings.Count(got, "[5m]") != 2 {
		t.Errorf("want both ranges expanded, got %q", got)
	}
}
