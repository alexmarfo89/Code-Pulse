package httpx

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
)

func newRouter(origins []string) *gin.Engine {
	gin.SetMode(gin.TestMode)
	router := gin.New()
	router.Use(CORS(origins))
	router.GET("/api/analysis", func(c *gin.Context) { c.String(http.StatusOK, "ok") })
	return router
}

func do(t *testing.T, router *gin.Engine, method, origin string) *httptest.ResponseRecorder {
	t.Helper()

	req := httptest.NewRequest(method, "/api/analysis", nil)
	if origin != "" {
		req.Header.Set("Origin", origin)
	}
	rec := httptest.NewRecorder()
	router.ServeHTTP(rec, req)
	return rec
}

func TestAllowsConfiguredOrigin(t *testing.T) {
	rec := do(t, newRouter([]string{"http://localhost:3000"}), http.MethodGet, "http://localhost:3000")

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "http://localhost:3000" {
		t.Fatalf("allow-origin = %q, want the request origin echoed back", got)
	}
	if got := rec.Header().Get("Vary"); got != "Origin" {
		t.Errorf("Vary = %q, want Origin so caches do not serve one origin's response to another", got)
	}
	if rec.Code != http.StatusOK {
		t.Errorf("status = %d, want the handler to still run", rec.Code)
	}
}

func TestOriginMatchIsCaseInsensitive(t *testing.T) {
	rec := do(t, newRouter([]string{"http://Localhost:3000"}), http.MethodGet, "http://localhost:3000")

	if rec.Header().Get("Access-Control-Allow-Origin") == "" {
		t.Fatal("expected a case-insensitive host match to be allowed")
	}
}

func TestUnknownOriginGetsNoCorsHeaders(t *testing.T) {
	rec := do(t, newRouter([]string{"http://localhost:3000"}), http.MethodGet, "https://evil.example")

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("allow-origin = %q, want empty so the browser rejects the response", got)
	}
	if got := rec.Header().Get("Access-Control-Allow-Credentials"); got != "" {
		t.Errorf("allow-credentials = %q, want empty for an unlisted origin", got)
	}
}

func TestPreflightIsAnsweredWithoutRunningTheHandler(t *testing.T) {
	router := newRouter([]string{"http://localhost:3000"})
	router.Handle(http.MethodOptions, "/api/analysis", func(c *gin.Context) {
		t.Fatal("preflight reached the route handler")
	})

	rec := do(t, router, http.MethodOptions, "http://localhost:3000")

	if rec.Code != http.StatusNoContent {
		t.Fatalf("status = %d, want 204", rec.Code)
	}
	if got := rec.Header().Get("Access-Control-Allow-Headers"); got == "" {
		t.Error("preflight response is missing Access-Control-Allow-Headers")
	}
	if got := rec.Header().Get("Access-Control-Max-Age"); got != "600" {
		t.Errorf("max-age = %q, want 600", got)
	}
}

func TestRequestWithoutOriginIsUntouched(t *testing.T) {
	rec := do(t, newRouter([]string{"http://localhost:3000"}), http.MethodGet, "")

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("allow-origin = %q, want empty for a same-origin request", got)
	}
	if rec.Code != http.StatusOK {
		t.Errorf("status = %d, want 200", rec.Code)
	}
}

func TestWildcardEchoesTheCallerOrigin(t *testing.T) {
	// "*" cannot be sent literally alongside allow-credentials, so the
	// middleware echoes the caller's origin instead.
	rec := do(t, newRouter([]string{"*"}), http.MethodGet, "https://anywhere.example")

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "https://anywhere.example" {
		t.Fatalf("allow-origin = %q, want the caller origin echoed", got)
	}
}

func TestEmptyAllowListBlocksEveryOrigin(t *testing.T) {
	rec := do(t, newRouter(nil), http.MethodGet, "http://localhost:3000")

	if got := rec.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("allow-origin = %q, want empty when nothing is configured", got)
	}
}
