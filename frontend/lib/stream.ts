/**
 * WebSocket subscription to the gateway's analysis fan-out, exposed as a
 * ReadableStream.
 *
 * A stream rather than a callback because consumers want backpressure
 * semantics: the dashboard renders every frame, while a background tab can be
 * left to fall behind and have frames dropped rather than accumulate an
 * unbounded queue.
 */

import { config } from "./config";
import { readSession } from "./auth";

/** Envelope produced by the gateway hub. */
export interface WsEvent<T = unknown> {
  event: string;
  data: T;
  ts: string;
}

export interface StreamOptions {
  /** Overrides the configured gateway WebSocket URL. */
  url?: string;
  /** Aborting closes the socket and ends the stream. */
  signal?: AbortSignal;
  /** Frames buffered before the oldest are discarded. */
  bufferSize?: number;
  onStateChange?: (state: StreamState) => void;
}

export type StreamState = "connecting" | "open" | "reconnecting" | "closed";

const MIN_BACKOFF_MS = 500;
const MAX_BACKOFF_MS = 15_000;

export function openEventStream<T = unknown>(options: StreamOptions = {}): ReadableStream<WsEvent<T>> {
  const bufferSize = options.bufferSize ?? 64;

  let socket: WebSocket | null = null;
  let backoff = MIN_BACKOFF_MS;
  let retryTimer: ReturnType<typeof setTimeout> | null = null;
  let closed = false;

  const setState = (state: StreamState) => options.onStateChange?.(state);

  return new ReadableStream<WsEvent<T>>({
    start(controller) {
      const teardown = () => {
        if (closed) return;
        closed = true;
        if (retryTimer) clearTimeout(retryTimer);
        // 1000 = normal closure; anything else makes the gateway log a
        // spurious abnormal-close warning on every navigation.
        socket?.close(1000, "client closed");
        socket = null;
        setState("closed");
        try {
          controller.close();
        } catch {
          // Already closed or errored; nothing to do.
        }
      };

      options.signal?.addEventListener("abort", teardown, { once: true });

      const connect = () => {
        if (closed) return;

        const session = readSession();
        if (!session) {
          // No credential: end the stream rather than hammering the gateway
          // with handshakes that can only 401.
          controller.error(new Error("not authenticated"));
          closed = true;
          setState("closed");
          return;
        }

        const base = options.url ?? config.websocketUrl;
        // The browser WebSocket API cannot set headers, so the token rides in
        // the query string; the gateway accepts access_token for this reason.
        const url = `${base}${base.includes("?") ? "&" : "?"}access_token=${encodeURIComponent(session.token)}`;

        setState(backoff === MIN_BACKOFF_MS ? "connecting" : "reconnecting");
        socket = new WebSocket(url);

        socket.onopen = () => {
          backoff = MIN_BACKOFF_MS;
          setState("open");
        };

        socket.onmessage = (message) => {
          const frame = parse<T>(message.data);
          if (!frame) return;

          // Mirrors the hub: a consumer that has stopped reading loses frames
          // instead of growing the queue without bound.
          if ((controller.desiredSize ?? 0) <= -bufferSize) return;
          controller.enqueue(frame);
        };

        socket.onerror = () => {
          // onclose always follows; reconnection is handled there.
        };

        socket.onclose = () => {
          if (closed) return;
          socket = null;
          setState("reconnecting");

          // Full jitter, matching the gateway's own reconnect policy.
          const delay = Math.random() * backoff + MIN_BACKOFF_MS;
          backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
          retryTimer = setTimeout(connect, delay);
        };
      };

      connect();
    },

    cancel() {
      closed = true;
      if (retryTimer) clearTimeout(retryTimer);
      socket?.close(1000, "client cancelled");
      socket = null;
      setState("closed");
    },
  }, new CountQueuingStrategy({ highWaterMark: bufferSize }));
}

/**
 * Drains a stream, invoking `onEvent` per frame. Resolves when the stream
 * ends; never throws for an aborted subscription.
 */
export async function consume<T>(
  stream: ReadableStream<WsEvent<T>>,
  onEvent: (event: WsEvent<T>) => void,
): Promise<void> {
  const reader = stream.getReader();
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) return;
      if (value) onEvent(value);
    }
  } catch {
    // Aborted or socket error: the caller observes this through onStateChange.
  } finally {
    reader.releaseLock();
  }
}

function parse<T>(payload: unknown): WsEvent<T> | null {
  if (typeof payload !== "string") return null;
  try {
    const frame = JSON.parse(payload) as WsEvent<T>;
    return frame && typeof frame.event === "string" ? frame : null;
  } catch {
    return null;
  }
}
