package auth

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/golang-jwt/jwt/v5"
)

const (
	testSecret = "unit-test-signing-secret"
	testIssuer = "codepulse-gateway"
)

func mustManager(t *testing.T, ttl time.Duration) *Manager {
	t.Helper()
	m, err := NewManager(testSecret, testIssuer, ttl)
	if err != nil {
		t.Fatalf("NewManager() error: %v", err)
	}
	return m
}

func TestIssueValidateRoundTrip(t *testing.T) {
	m := mustManager(t, time.Hour)

	token, err := m.Issue("user-1", "demo@codepulse.dev")
	if err != nil {
		t.Fatalf("Issue() error: %v", err)
	}

	claims, err := m.Validate(token)
	if err != nil {
		t.Fatalf("Validate() error: %v", err)
	}
	if claims.Subject != "user-1" {
		t.Errorf("Subject = %q, want user-1", claims.Subject)
	}
	if claims.Email != "demo@codepulse.dev" {
		t.Errorf("Email = %q, want demo@codepulse.dev", claims.Email)
	}
	if claims.Issuer != testIssuer {
		t.Errorf("Issuer = %q, want %q", claims.Issuer, testIssuer)
	}
	if claims.ExpiresAt == nil {
		t.Fatal("ExpiresAt is nil; tokens must always expire")
	}
}

func TestValidateRejectsExpiredToken(t *testing.T) {
	// A negative TTL is refused by the constructor, so mint the expired token
	// directly with the same secret.
	m := mustManager(t, time.Hour)

	expired := jwt.NewWithClaims(jwt.SigningMethodHS256, &Claims{
		RegisteredClaims: jwt.RegisteredClaims{
			Subject:   "user-1",
			Issuer:    testIssuer,
			IssuedAt:  jwt.NewNumericDate(time.Now().Add(-2 * time.Hour)),
			ExpiresAt: jwt.NewNumericDate(time.Now().Add(-time.Hour)),
		},
	})
	raw, err := expired.SignedString([]byte(testSecret))
	if err != nil {
		t.Fatalf("SignedString() error: %v", err)
	}

	if _, err := m.Validate(raw); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("Validate() error = %v, want %v", err, ErrInvalidToken)
	}
}

func TestValidateRejectsForeignSignature(t *testing.T) {
	issuer := mustManager(t, time.Hour)
	token, err := issuer.Issue("user-1", "demo@codepulse.dev")
	if err != nil {
		t.Fatalf("Issue() error: %v", err)
	}

	other, err := NewManager("a-completely-different-secret", testIssuer, time.Hour)
	if err != nil {
		t.Fatalf("NewManager() error: %v", err)
	}

	if _, err := other.Validate(token); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("Validate() error = %v, want %v", err, ErrInvalidToken)
	}
}

// The alg=none downgrade is the canonical JWT forgery. A verifier that trusts
// the header instead of pinning the algorithm accepts this unsigned token.
func TestValidateRejectsAlgNone(t *testing.T) {
	m := mustManager(t, time.Hour)

	enc := func(v any) string {
		b, _ := json.Marshal(v)
		return base64.RawURLEncoding.EncodeToString(b)
	}
	forged := enc(map[string]string{"alg": "none", "typ": "JWT"}) + "." +
		enc(map[string]any{
			"sub": "attacker",
			"iss": testIssuer,
			"exp": time.Now().Add(time.Hour).Unix(),
		}) + "."

	if _, err := m.Validate(forged); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("Validate() accepted an alg=none token (err = %v)", err)
	}
}

func TestValidateRejectsWrongIssuer(t *testing.T) {
	foreign, err := NewManager(testSecret, "someone-else", time.Hour)
	if err != nil {
		t.Fatalf("NewManager() error: %v", err)
	}
	token, err := foreign.Issue("user-1", "demo@codepulse.dev")
	if err != nil {
		t.Fatalf("Issue() error: %v", err)
	}

	if _, err := mustManager(t, time.Hour).Validate(token); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("Validate() accepted a token from a foreign issuer (err = %v)", err)
	}
}

func TestValidateRejectsEmptyToken(t *testing.T) {
	if _, err := mustManager(t, time.Hour).Validate(""); !errors.Is(err, ErrMissingToken) {
		t.Fatalf("Validate(\"\") error = %v, want %v", err, ErrMissingToken)
	}
}

func TestNewManagerValidatesArguments(t *testing.T) {
	if _, err := NewManager("", testIssuer, time.Hour); err == nil {
		t.Error("NewManager() accepted an empty secret")
	}
	if _, err := NewManager(testSecret, testIssuer, 0); err == nil {
		t.Error("NewManager() accepted a zero TTL")
	}
}

func TestTokenFromRequest(t *testing.T) {
	tests := []struct {
		name  string
		build func(*http.Request)
		want  string
	}{
		{
			name:  "bearer header",
			build: func(r *http.Request) { r.Header.Set("Authorization", "Bearer abc.def.ghi") },
			want:  "abc.def.ghi",
		},
		{
			name:  "bearer is case insensitive",
			build: func(r *http.Request) { r.Header.Set("Authorization", "bearer abc.def.ghi") },
			want:  "abc.def.ghi",
		},
		{
			name:  "non-bearer scheme is ignored",
			build: func(r *http.Request) { r.Header.Set("Authorization", "Basic dXNlcjpwdw==") },
			want:  "",
		},
		{
			name:  "query fallback for websocket handshakes",
			build: func(r *http.Request) { r.URL.RawQuery = "access_token=ws.token.value" },
			want:  "ws.token.value",
		},
		{
			name:  "nothing supplied",
			build: func(*http.Request) {},
			want:  "",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/ws", nil)
			tc.build(req)
			if got := TokenFromRequest(req); got != tc.want {
				t.Fatalf("TokenFromRequest() = %q, want %q", got, tc.want)
			}
		})
	}
}

func TestMiddleware(t *testing.T) {
	gin.SetMode(gin.TestMode)
	m := mustManager(t, time.Hour)

	token, err := m.Issue("user-42", "demo@codepulse.dev")
	if err != nil {
		t.Fatalf("Issue() error: %v", err)
	}

	newRouter := func() *gin.Engine {
		r := gin.New()
		r.GET("/private", m.Middleware(), func(c *gin.Context) {
			claims, ok := ClaimsFrom(c)
			if !ok {
				c.String(http.StatusInternalServerError, "claims missing from context")
				return
			}
			c.String(http.StatusOK, claims.Subject)
		})
		return r
	}

	t.Run("accepts a valid token and publishes claims", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/private", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()

		newRouter().ServeHTTP(rec, req)

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusOK)
		}
		if rec.Body.String() != "user-42" {
			t.Fatalf("body = %q, want user-42", rec.Body.String())
		}
	})

	for _, tc := range []struct {
		name   string
		header string
	}{
		{"no token", ""},
		{"garbage token", "Bearer not-a-jwt"},
		{"wrong scheme", "Token " + token},
	} {
		t.Run("rejects "+tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/private", nil)
			if tc.header != "" {
				req.Header.Set("Authorization", tc.header)
			}
			rec := httptest.NewRecorder()

			newRouter().ServeHTTP(rec, req)

			if rec.Code != http.StatusUnauthorized {
				t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
			}
		})
	}
}

func TestClaimsFromWithoutMiddleware(t *testing.T) {
	gin.SetMode(gin.TestMode)
	c, _ := gin.CreateTestContext(httptest.NewRecorder())

	if _, ok := ClaimsFrom(c); ok {
		t.Fatal("ClaimsFrom() reported claims on an unauthenticated context")
	}
}
