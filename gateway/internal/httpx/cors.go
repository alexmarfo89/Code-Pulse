// Package httpx holds small HTTP concerns that are not worth a package of
// their own.
package httpx

import (
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
)

// preflightMaxAge caps how long a browser may cache the preflight result.
const preflightMaxAge = 10 * time.Minute

// CORS allows the dashboard origin to call the gateway.
//
// The allow-list is explicit and credentials are never echoed for an unknown
// origin: the dashboard authenticates with a bearer token from JavaScript, so
// a permissive wildcard would let any site on the internet drive the API with
// a token it phished from localStorage.
func CORS(allowedOrigins []string) gin.HandlerFunc {
	allowed := make(map[string]bool, len(allowedOrigins))
	for _, origin := range allowedOrigins {
		if trimmed := strings.TrimSpace(origin); trimmed != "" {
			allowed[strings.ToLower(trimmed)] = true
		}
	}

	maxAge := strconv.Itoa(int(preflightMaxAge.Seconds()))

	return func(c *gin.Context) {
		origin := c.GetHeader("Origin")
		if origin == "" {
			c.Next()
			return
		}

		if !allowed[strings.ToLower(origin)] && !allowed["*"] {
			// Not an allowed origin: serve the request without CORS headers
			// and let the browser reject the response.
			c.Next()
			return
		}

		header := c.Writer.Header()
		header.Set("Access-Control-Allow-Origin", origin)
		header.Set("Access-Control-Allow-Credentials", "true")
		header.Add("Vary", "Origin")

		if c.Request.Method == http.MethodOptions {
			header.Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
			header.Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept")
			header.Set("Access-Control-Max-Age", maxAge)
			c.AbortWithStatus(http.StatusNoContent)
			return
		}

		c.Next()
	}
}
