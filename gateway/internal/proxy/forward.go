// Package proxy forwards validated work from the gateway to the orchestrator.
package proxy

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"time"

	"github.com/gin-gonic/gin"
)

// RequestIDHeader ties a gateway delivery to the orchestrator's pipeline logs.
const RequestIDHeader = "X-CodePulse-Request-Id"

// TokenSource supplies the bearer token the gateway presents to the
// orchestrator.
type TokenSource func() (string, error)

// Forwarder proxies requests to the orchestrator over a tuned, pooled
// transport.
type Forwarder struct {
	target *url.URL
	proxy  *httputil.ReverseProxy
	token  TokenSource
}

// New builds a Forwarder for the orchestrator base URL.
func New(rawTarget string, token TokenSource) (*Forwarder, error) {
	target, err := url.Parse(rawTarget)
	if err != nil {
		return nil, fmt.Errorf("proxy: parse orchestrator url: %w", err)
	}
	if target.Scheme == "" || target.Host == "" {
		return nil, fmt.Errorf("proxy: orchestrator url %q must be absolute", rawTarget)
	}

	// Sized for the 200 rps target: the default MaxIdleConnsPerHost of 2
	// forces connection churn and TIME_WAIT exhaustion under sustained load.
	transport := &http.Transport{
		DialContext:           (&net.Dialer{Timeout: 3 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
		MaxIdleConns:          512,
		MaxIdleConnsPerHost:   256,
		IdleConnTimeout:       90 * time.Second,
		TLSHandshakeTimeout:   5 * time.Second,
		ExpectContinueTimeout: 1 * time.Second,
		ForceAttemptHTTP2:     true,
	}

	rp := &httputil.ReverseProxy{
		Transport: transport,
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(target)
			r.Out.Host = target.Host
			r.SetXForwarded()
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			slog.Error("orchestrator forward failed", "path", r.URL.Path, "error", err)
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusBadGateway)
			_, _ = w.Write([]byte(`{"error":"orchestrator unavailable"}`))
		},
		FlushInterval: -1,
	}

	if token == nil {
		return nil, fmt.Errorf("proxy: a token source is required to authenticate to the orchestrator")
	}

	return &Forwarder{target: target, proxy: rp, token: token}, nil
}

// Target returns the configured orchestrator base URL.
func (f *Forwarder) Target() *url.URL { return f.target }

// ForwardJSON rewrites the in-flight request to hit path on the orchestrator
// with the supplied body, then streams the upstream response back to the
// client untouched.
func (f *Forwarder) ForwardJSON(c *gin.Context, path string, payload any) {
	encoded, err := json.Marshal(payload)
	if err != nil {
		slog.Error("encode forward payload", "error", err)
		c.AbortWithStatusJSON(http.StatusInternalServerError, gin.H{"error": "internal error"})
		return
	}

	req := c.Request.Clone(c.Request.Context())
	req.URL.Path = path
	req.URL.RawQuery = ""
	req.Body = io.NopCloser(bytes.NewReader(encoded))
	req.GetBody = func() (io.ReadCloser, error) {
		return io.NopCloser(bytes.NewReader(encoded)), nil
	}
	req.ContentLength = int64(len(encoded))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Del("Content-Length")
	req.Header.Del(SignatureHeaderToStrip)

	// The orchestrator authenticates every /api call. The inbound webhook was
	// authenticated by HMAC, not by a JWT, so the gateway presents its own
	// service token rather than forwarding a caller credential.
	token, err := f.token()
	if err != nil {
		slog.Error("could not mint orchestrator service token", "error", err)
		c.AbortWithStatusJSON(http.StatusInternalServerError, gin.H{"error": "internal error"})
		return
	}
	req.Header.Set("Authorization", "Bearer "+token)

	if req.Header.Get(RequestIDHeader) == "" {
		req.Header.Set(RequestIDHeader, requestID(c))
	}

	f.proxy.ServeHTTP(c.Writer, req)
}

// ForwardRead proxies an already-authenticated read straight through to the
// orchestrator.
//
// The caller's own token is replaced by the gateway's service token: the user
// was authenticated at the edge, and the orchestrator only ever trusts one
// identity. That keeps the orchestrator from having to reason about which
// callers exist.
func (f *Forwarder) ForwardRead(c *gin.Context) {
	req := c.Request.Clone(c.Request.Context())
	req.Body = http.NoBody
	req.ContentLength = 0

	// Never forward a credential the browser supplied, in either carrier.
	req.Header.Del("Cookie")
	query := req.URL.Query()
	query.Del("access_token")
	req.URL.RawQuery = query.Encode()

	token, err := f.token()
	if err != nil {
		slog.Error("could not mint orchestrator service token", "error", err)
		c.AbortWithStatusJSON(http.StatusInternalServerError, gin.H{"error": "internal error"})
		return
	}
	req.Header.Set("Authorization", "Bearer "+token)

	if req.Header.Get(RequestIDHeader) == "" {
		req.Header.Set(RequestIDHeader, requestID(c))
	}

	f.proxy.ServeHTTP(c.Writer, req)
}

// SignatureHeaderToStrip is removed before forwarding: the gateway has already
// verified it and the orchestrator has no shared secret to re-check it with,
// so passing it on would only widen the blast radius of a leak.
const SignatureHeaderToStrip = "X-Hub-Signature-256"

func requestID(c *gin.Context) string {
	if id := c.GetHeader("X-GitHub-Delivery"); id != "" {
		return id
	}
	return fmt.Sprintf("gw-%d", time.Now().UnixNano())
}
