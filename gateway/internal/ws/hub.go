// Package ws fans orchestrator analysis frames out to browser clients.
//
// The gateway holds one server-side SSE subscription to the orchestrator and
// re-broadcasts every frame over WebSocket. Browsers never talk to the
// orchestrator directly, and the orchestrator only ever serves a single
// subscriber regardless of how many dashboards are open.
package ws

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"math/rand"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/gorilla/websocket"

	"github.com/alexmarfo89/Code-Pulse/gateway/internal/metrics"
)

const (
	writeWait      = 10 * time.Second
	pongWait       = 60 * time.Second
	pingPeriod     = (pongWait * 9) / 10
	maxMessageSize = 4096

	// Per-client outbound buffer. A dashboard that stops reading is dropped
	// once it falls this far behind rather than being allowed to grow the
	// gateway's heap without bound.
	clientBuffer = 256
)

// Frame is the envelope delivered to every WebSocket subscriber.
type Frame struct {
	Event string          `json:"event"`
	Data  json.RawMessage `json:"data"`
	TS    time.Time       `json:"ts"`
}

// Client is a single connected dashboard.
type Client struct {
	hub  *Hub
	conn *websocket.Conn
	send chan []byte
	user string
}

// Hub owns the client set. All mutation happens on the Run goroutine, so no
// mutex is needed around the map.
type Hub struct {
	register   chan *Client
	unregister chan *Client
	broadcast  chan []byte
	clients    map[*Client]struct{}

	count    atomic.Int64
	dropped  atomic.Int64
	upgrader websocket.Upgrader
}

// NewHub constructs a hub whose upgrader accepts the supplied origins. An
// empty list restricts upgrades to same-origin requests.
func NewHub(allowedOrigins []string) *Hub {
	allowed := make(map[string]bool, len(allowedOrigins))
	for _, o := range allowedOrigins {
		if trimmed := strings.TrimSpace(o); trimmed != "" {
			allowed[strings.ToLower(trimmed)] = true
		}
	}

	return &Hub{
		register:   make(chan *Client),
		unregister: make(chan *Client),
		broadcast:  make(chan []byte, 1024),
		clients:    make(map[*Client]struct{}),
		upgrader: websocket.Upgrader{
			ReadBufferSize:  1024,
			WriteBufferSize: 1024,
			CheckOrigin: func(r *http.Request) bool {
				origin := r.Header.Get("Origin")
				if origin == "" {
					return true // non-browser client
				}
				if allowed["*"] || allowed[strings.ToLower(origin)] {
					return true
				}
				u, err := url.Parse(origin)
				if err != nil {
					return false
				}
				return strings.EqualFold(u.Host, r.Host)
			},
		},
	}
}

// Run services the hub until ctx is cancelled.
func (h *Hub) Run(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			for client := range h.clients {
				close(client.send)
				delete(h.clients, client)
			}
			h.setCount(0)
			return

		case client := <-h.register:
			h.clients[client] = struct{}{}
			h.setCount(len(h.clients))
			slog.Info("websocket client registered", "user", client.user, "clients", len(h.clients))

		case client := <-h.unregister:
			if _, ok := h.clients[client]; ok {
				delete(h.clients, client)
				close(client.send)
				h.setCount(len(h.clients))
				slog.Info("websocket client removed", "user", client.user, "clients", len(h.clients))
			}

		case message := <-h.broadcast:
			for client := range h.clients {
				select {
				case client.send <- message:
				default:
					// Slow consumer: drop it and let the browser reconnect.
					delete(h.clients, client)
					close(client.send)
					h.setCount(len(h.clients))
					h.dropped.Add(1)
					metrics.WebSocketDroppedTotal.Inc()
				}
			}
		}
	}
}

// setCount keeps the atomic counter and the Prometheus gauge in step.
func (h *Hub) setCount(n int) {
	h.count.Store(int64(n))
	metrics.WebSocketClients.Set(float64(n))
}

// ClientCount reports the number of live subscribers.
func (h *Hub) ClientCount() int64 { return h.count.Load() }

// DroppedCount reports how many slow clients have been evicted.
func (h *Hub) DroppedCount() int64 { return h.dropped.Load() }

// Broadcast queues a frame for every subscriber. It never blocks: if the hub
// is saturated the frame is discarded, because analysis frames are superseded
// by the next one and stalling ingestion would be worse.
func (h *Hub) Broadcast(event string, data json.RawMessage) {
	payload, err := json.Marshal(Frame{Event: event, Data: data, TS: time.Now().UTC()})
	if err != nil {
		slog.Error("encode websocket frame", "error", err)
		return
	}
	select {
	case h.broadcast <- payload:
	default:
		slog.Warn("hub broadcast buffer full, dropping frame", "event", event)
	}
}

// Handle upgrades an authenticated HTTP request to a WebSocket connection.
func (h *Hub) Handle(c *gin.Context, user string) {
	conn, err := h.upgrader.Upgrade(c.Writer, c.Request, nil)
	if err != nil {
		// Upgrade already wrote an error response.
		slog.Warn("websocket upgrade failed", "error", err)
		return
	}

	client := &Client{hub: h, conn: conn, send: make(chan []byte, clientBuffer), user: user}
	h.register <- client

	go client.writePump()
	go client.readPump()
}

// readPump drains inbound frames. Clients are not expected to send anything;
// the loop exists to process control frames and detect disconnects.
func (c *Client) readPump() {
	defer func() {
		c.hub.unregister <- c
		_ = c.conn.Close()
	}()

	c.conn.SetReadLimit(maxMessageSize)
	_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))
	c.conn.SetPongHandler(func(string) error {
		return c.conn.SetReadDeadline(time.Now().Add(pongWait))
	})

	for {
		if _, _, err := c.conn.ReadMessage(); err != nil {
			if websocket.IsUnexpectedCloseError(err, websocket.CloseGoingAway, websocket.CloseNormalClosure) {
				slog.Debug("websocket read closed", "user", c.user, "error", err)
			}
			return
		}
	}
}

// writePump serialises all writes to the connection and keeps it alive.
func (c *Client) writePump() {
	ticker := time.NewTicker(pingPeriod)
	defer func() {
		ticker.Stop()
		_ = c.conn.Close()
	}()

	for {
		select {
		case message, ok := <-c.send:
			_ = c.conn.SetWriteDeadline(time.Now().Add(writeWait))
			if !ok {
				_ = c.conn.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""))
				return
			}
			if err := c.conn.WriteMessage(websocket.TextMessage, message); err != nil {
				return
			}

		case <-ticker.C:
			_ = c.conn.SetWriteDeadline(time.Now().Add(writeWait))
			if err := c.conn.WriteMessage(websocket.PingMessage, nil); err != nil {
				return
			}
		}
	}
}

// ConsumeSSE maintains a single subscription to the orchestrator's SSE stream
// and republishes every frame to the hub. It reconnects with exponential
// backoff and full jitter until ctx is cancelled.
func (h *Hub) ConsumeSSE(ctx context.Context, streamURL string, token func() (string, error)) {
	const (
		minBackoff = 500 * time.Millisecond
		maxBackoff = 30 * time.Second
	)
	backoff := minBackoff

	client := &http.Client{Timeout: 0} // streaming: no overall deadline

	for ctx.Err() == nil {
		err := h.streamOnce(ctx, client, streamURL, token)
		if ctx.Err() != nil {
			return
		}
		if err != nil && !errors.Is(err, io.EOF) {
			slog.Warn("orchestrator SSE stream ended", "url", streamURL, "error", err)
		}

		// Full jitter avoids a thundering herd of gateway replicas all
		// reconnecting on the same tick after an orchestrator restart.
		sleep := time.Duration(rand.Int63n(int64(backoff)) + int64(minBackoff))
		select {
		case <-ctx.Done():
			return
		case <-time.After(sleep):
		}

		if backoff < maxBackoff {
			backoff *= 2
			if backoff > maxBackoff {
				backoff = maxBackoff
			}
		}
	}
}

func (h *Hub) streamOnce(ctx context.Context, client *http.Client, streamURL string, token func() (string, error)) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, streamURL, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "text/event-stream")
	req.Header.Set("Cache-Control", "no-cache")

	// Minted fresh on every reconnect so a long-lived gateway never presents
	// an expired token after an orchestrator restart.
	bearer, err := token()
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+bearer)

	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer func() {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		_ = resp.Body.Close()
	}()

	if resp.StatusCode != http.StatusOK {
		return errors.New("orchestrator SSE returned status " + resp.Status)
	}
	slog.Info("subscribed to orchestrator SSE", "url", streamURL)

	return parseSSE(resp.Body, func(event string, data []byte) {
		if event == "" {
			event = "message"
		}
		// Heartbeats keep the socket warm but carry nothing to render.
		if event == "heartbeat" || len(bytes.TrimSpace(data)) == 0 {
			return
		}
		metrics.SseFramesTotal.Inc()
		h.Broadcast(event, json.RawMessage(data))
	})
}

// parseSSE implements the text/event-stream framing: field lines accumulate
// until a blank line dispatches the event.
func parseSSE(r io.Reader, emit func(event string, data []byte)) error {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)

	var (
		event string
		data  bytes.Buffer
	)

	for scanner.Scan() {
		line := scanner.Text()

		switch {
		case line == "":
			if data.Len() > 0 || event != "" {
				emit(event, bytes.TrimSuffix(data.Bytes(), []byte("\n")))
			}
			event = ""
			data.Reset()

		case strings.HasPrefix(line, ":"):
			// Comment / keep-alive.

		case strings.HasPrefix(line, "event:"):
			event = strings.TrimSpace(strings.TrimPrefix(line, "event:"))

		case strings.HasPrefix(line, "data:"):
			data.WriteString(strings.TrimPrefix(strings.TrimPrefix(line, "data:"), " "))
			data.WriteByte('\n')
		}
	}

	if err := scanner.Err(); err != nil {
		return err
	}
	return io.EOF
}
