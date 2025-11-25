// Package auth issues and verifies the JWTs that guard the gateway's
// authenticated surface.
package auth

import (
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/golang-jwt/jwt/v5"
)

// ContextKey is the gin context key under which verified claims are stored.
const ContextKey = "codepulse.claims"

// Token verification failures.
var (
	ErrMissingToken = errors.New("auth: no bearer token supplied")
	ErrInvalidToken = errors.New("auth: token is invalid or expired")
)

// Claims is the CodePulse JWT payload.
type Claims struct {
	Email string `json:"email"`
	jwt.RegisteredClaims
}

// Manager signs and verifies HS256 tokens.
type Manager struct {
	secret []byte
	issuer string
	ttl    time.Duration
}

// NewManager builds a Manager. An empty secret is rejected so that a
// misconfigured deployment cannot sign tokens anybody could forge.
func NewManager(secret, issuer string, ttl time.Duration) (*Manager, error) {
	if secret == "" {
		return nil, fmt.Errorf("auth: signing secret must not be empty")
	}
	if ttl <= 0 {
		return nil, fmt.Errorf("auth: ttl must be positive, got %s", ttl)
	}
	return &Manager{secret: []byte(secret), issuer: issuer, ttl: ttl}, nil
}

// TTL exposes the configured token lifetime so handlers can report expires_in.
func (m *Manager) TTL() time.Duration { return m.ttl }

// Issue mints a signed token for the given subject.
func (m *Manager) Issue(subject, email string) (string, error) {
	now := time.Now().UTC()
	claims := &Claims{
		Email: email,
		RegisteredClaims: jwt.RegisteredClaims{
			Subject:   subject,
			Issuer:    m.issuer,
			IssuedAt:  jwt.NewNumericDate(now),
			NotBefore: jwt.NewNumericDate(now),
			ExpiresAt: jwt.NewNumericDate(now.Add(m.ttl)),
		},
	}

	signed, err := jwt.NewWithClaims(jwt.SigningMethodHS256, claims).SignedString(m.secret)
	if err != nil {
		return "", fmt.Errorf("auth: sign token: %w", err)
	}
	return signed, nil
}

// Validate parses and verifies a token string.
//
// The algorithm is pinned to HS256; accepting whatever the header declares is
// the classic JWT confusion vulnerability (alg=none, or RS256 verified with
// the public key as an HMAC secret).
func (m *Manager) Validate(raw string) (*Claims, error) {
	if raw == "" {
		return nil, ErrMissingToken
	}

	claims := &Claims{}
	token, err := jwt.ParseWithClaims(raw, claims, func(t *jwt.Token) (any, error) {
		if _, ok := t.Method.(*jwt.SigningMethodHMAC); !ok {
			return nil, fmt.Errorf("auth: unexpected signing method %q", t.Header["alg"])
		}
		return m.secret, nil
	},
		jwt.WithValidMethods([]string{jwt.SigningMethodHS256.Alg()}),
		jwt.WithIssuer(m.issuer),
		jwt.WithExpirationRequired(),
	)
	if err != nil || !token.Valid {
		return nil, ErrInvalidToken
	}
	return claims, nil
}

// ServiceTokenProvider returns a function that hands out a token identifying
// the gateway itself, for its own calls to the orchestrator.
//
// The token is cached and re-minted at half its lifetime. Signing per request
// would be correct but wasteful at the throughput this path carries, and
// re-minting early means a call never races an expiry.
func (m *Manager) ServiceTokenProvider(subject, email string) func() (string, error) {
	var (
		mu      sync.Mutex
		cached  string
		refresh time.Time
	)

	return func() (string, error) {
		mu.Lock()
		defer mu.Unlock()

		if cached != "" && time.Now().Before(refresh) {
			return cached, nil
		}

		token, err := m.Issue(subject, email)
		if err != nil {
			return "", err
		}
		cached = token
		refresh = time.Now().Add(m.ttl / 2)
		return cached, nil
	}
}

// Middleware rejects requests that do not carry a valid token and publishes
// the claims on the request context for downstream handlers.
func (m *Manager) Middleware() gin.HandlerFunc {
	return func(c *gin.Context) {
		claims, err := m.Validate(TokenFromRequest(c.Request))
		if err != nil {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"error": "unauthorized"})
			return
		}
		c.Set(ContextKey, claims)
		c.Next()
	}
}

// ClaimsFrom returns the verified claims attached by Middleware.
func ClaimsFrom(c *gin.Context) (*Claims, bool) {
	v, ok := c.Get(ContextKey)
	if !ok {
		return nil, false
	}
	claims, ok := v.(*Claims)
	return claims, ok
}

// TokenFromRequest extracts a bearer token from the Authorization header,
// falling back to the access_token query parameter.
//
// The query fallback exists for WebSockets: the browser WebSocket API cannot
// set request headers during the handshake.
func TokenFromRequest(r *http.Request) string {
	header := r.Header.Get("Authorization")
	if header != "" {
		scheme, value, found := strings.Cut(header, " ")
		if found && strings.EqualFold(scheme, "bearer") {
			return strings.TrimSpace(value)
		}
		return ""
	}
	return r.URL.Query().Get("access_token")
}
