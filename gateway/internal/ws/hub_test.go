package ws

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// waitFor polls until cond holds, so tests never depend on a fixed sleep to
// let the hub goroutine catch up.
func waitFor(t *testing.T, cond func() bool, msg string) {
	t.Helper()

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(2 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", msg)
}

func runHub(t *testing.T) *Hub {
	t.Helper()

	hub := NewHub(nil)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go hub.Run(ctx)
	return hub
}

func TestParseSSEDispatchesOnBlankLine(t *testing.T) {
	stream := "event: analysis\ndata: {\"a\":1}\n\nevent: analysis\ndata: {\"a\":2}\n\n"

	type got struct {
		event string
		data  string
	}
	var events []got

	err := parseSSE(strings.NewReader(stream), func(event string, data []byte) {
		events = append(events, got{event, string(data)})
	})
	if err != io.EOF {
		t.Fatalf("parseSSE returned %v, want io.EOF at end of stream", err)
	}

	if len(events) != 2 {
		t.Fatalf("got %d events, want 2", len(events))
	}
	if events[0].event != "analysis" || events[0].data != `{"a":1}` {
		t.Errorf("first event = %+v", events[0])
	}
	if events[1].data != `{"a":2}` {
		t.Errorf("second event = %+v", events[1])
	}
}

func TestParseSSEJoinsMultilineData(t *testing.T) {
	var payload string
	_ = parseSSE(strings.NewReader("event: x\ndata: line1\ndata: line2\n\n"), func(_ string, data []byte) {
		payload = string(data)
	})

	if payload != "line1\nline2" {
		t.Fatalf("data = %q, want the two lines joined by a newline", payload)
	}
}

func TestParseSSEIgnoresComments(t *testing.T) {
	calls := 0
	_ = parseSSE(strings.NewReader(": keep-alive\n\n: another\n"), func(_ string, _ []byte) {
		calls++
	})

	if calls != 0 {
		t.Fatalf("emitted %d events for a comment-only stream, want 0", calls)
	}
}

func TestBroadcastNeverBlocksWhenBufferIsFull(t *testing.T) {
	// A hub that is not running drains nothing, so the buffer fills and the
	// overflow path is exercised.
	hub := NewHub(nil)

	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < cap(hub.broadcast)+64; i++ {
			hub.Broadcast("analysis", json.RawMessage(`{"n":1}`))
		}
	}()

	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("Broadcast blocked once the hub buffer was full")
	}
}

func TestSlowClientIsDroppedRatherThanBufferedForever(t *testing.T) {
	hub := runHub(t)

	// Registered directly: this test is about the hub's eviction policy, not
	// the WebSocket handshake.
	client := &Client{hub: hub, send: make(chan []byte, 1), user: "slow"}
	hub.register <- client
	waitFor(t, func() bool { return hub.ClientCount() == 1 }, "client to register")

	for i := 0; i < 10; i++ {
		hub.Broadcast("analysis", json.RawMessage(`{"n":1}`))
	}

	waitFor(t, func() bool { return hub.DroppedCount() > 0 }, "slow client to be dropped")

	if hub.ClientCount() != 0 {
		t.Fatalf("client count = %d, want the slow client removed", hub.ClientCount())
	}
}

func TestRunClosesEveryClientOnCancel(t *testing.T) {
	hub := NewHub(nil)
	ctx, cancel := context.WithCancel(context.Background())
	go hub.Run(ctx)

	client := &Client{hub: hub, send: make(chan []byte, 1), user: "a"}
	hub.register <- client
	waitFor(t, func() bool { return hub.ClientCount() == 1 }, "client to register")

	cancel()

	select {
	case _, open := <-client.send:
		if open {
			t.Fatal("expected the send channel to be closed on shutdown")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("send channel was not closed on shutdown")
	}
	waitFor(t, func() bool { return hub.ClientCount() == 0 }, "client count to reset")
}

func TestCheckOriginAllowsConfiguredAndSameOrigin(t *testing.T) {
	hub := NewHub([]string{"https://dash.example"})
	check := hub.upgrader.CheckOrigin

	cases := []struct {
		name   string
		origin string
		host   string
		want   bool
	}{
		{"configured origin", "https://dash.example", "gateway.internal", true},
		{"configured origin, different case", "https://DASH.example", "gateway.internal", true},
		{"same origin", "https://gateway.internal", "gateway.internal", true},
		{"foreign origin", "https://evil.example", "gateway.internal", false},
		{"no origin header", "", "gateway.internal", true},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/ws", nil)
			req.Host = tc.host
			if tc.origin != "" {
				req.Header.Set("Origin", tc.origin)
			}

			if got := check(req); got != tc.want {
				t.Fatalf("CheckOrigin(origin=%q, host=%q) = %v, want %v", tc.origin, tc.host, got, tc.want)
			}
		})
	}
}

func TestWildcardOriginAllowsAnything(t *testing.T) {
	hub := NewHub([]string{"*"})

	req := httptest.NewRequest(http.MethodGet, "/ws", nil)
	req.Host = "gateway.internal"
	req.Header.Set("Origin", "https://anywhere.example")

	if !hub.upgrader.CheckOrigin(req) {
		t.Fatal("wildcard origin should accept any Origin header")
	}
}

func TestConsumeSSERepublishesFramesAndSkipsHeartbeats(t *testing.T) {
	hub := runHub(t)

	var seenAuth string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenAuth = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "text/event-stream")
		w.WriteHeader(http.StatusOK)

		_, _ = io.WriteString(w, "event: heartbeat\ndata: \n\n")
		_, _ = io.WriteString(w, "event: analysis\ndata: {\"prEventId\":\"abc\"}\n\n")
		w.(http.Flusher).Flush()
	}))
	defer server.Close()

	// Subscribe with a client so broadcast frames land somewhere observable.
	client := &Client{hub: hub, send: make(chan []byte, 8), user: "dash"}
	hub.register <- client
	waitFor(t, func() bool { return hub.ClientCount() == 1 }, "client to register")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go hub.ConsumeSSE(ctx, server.URL, func() (string, error) { return "service-token", nil })

	select {
	case payload := <-client.send:
		var frame Frame
		if err := json.Unmarshal(payload, &frame); err != nil {
			t.Fatalf("broadcast frame is not valid JSON: %v", err)
		}
		if frame.Event != "analysis" {
			t.Fatalf("event = %q, want analysis (heartbeats must not be forwarded)", frame.Event)
		}
		if string(frame.Data) != `{"prEventId":"abc"}` {
			t.Fatalf("data = %s", frame.Data)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no frame was republished from the SSE stream")
	}

	if seenAuth != "Bearer service-token" {
		t.Errorf("Authorization = %q, want the gateway's service token", seenAuth)
	}
}
