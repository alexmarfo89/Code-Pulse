/**
 * Client-visible runtime configuration.
 *
 * Everything the browser talks to goes through the gateway on a single origin:
 * it is the only service that terminates user JWTs, so pointing the dashboard
 * straight at the orchestrator would mean a second CORS surface and a second
 * place that has to understand tokens.
 */

const GATEWAY_URL = process.env.NEXT_PUBLIC_GATEWAY_URL ?? "http://localhost:8081";

export const config = {
  gatewayUrl: GATEWAY_URL.replace(/\/$/, ""),
  /** Derived from the gateway URL so a single env var moves both channels. */
  websocketUrl: process.env.NEXT_PUBLIC_WS_URL ?? toWebSocketUrl(GATEWAY_URL),
  prometheusUrl: (process.env.NEXT_PUBLIC_PROMETHEUS_URL ?? "http://localhost:9090").replace(/\/$/, ""),
} as const;

function toWebSocketUrl(httpUrl: string): string {
  return `${httpUrl.replace(/^http/, "ws").replace(/\/$/, "")}/ws`;
}
