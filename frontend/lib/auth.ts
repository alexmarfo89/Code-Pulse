/**
 * JWT session storage.
 *
 * The gateway issues short-lived HS256 tokens and deliberately exposes no
 * refresh endpoint, so "refresh" here means detecting imminent expiry and
 * sending the user back to the login form before a request fails. Tokens live
 * in localStorage rather than a cookie because the WebSocket handshake cannot
 * carry an Authorization header and reads the token from the query string.
 */

const STORAGE_KEY = "codepulse.session";

/** Treat a token as expired slightly early to avoid racing the server clock. */
const EXPIRY_SKEW_MS = 30_000;

const SESSION_EVENT = "codepulse:session";

export interface Session {
  token: string;
  userId: string;
  email: string;
  /** Epoch milliseconds. */
  expiresAt: number;
}

export interface LoginResponse {
  access_token: string;
  token_type: string;
  expires_in: number;
  user: { id: string; email: string };
}

export function sessionFromLogin(response: LoginResponse): Session {
  return {
    token: response.access_token,
    userId: response.user.id,
    email: response.user.email,
    // Prefer the token's own exp; expires_in is a hint that assumes the
    // client clock agrees with the server's.
    expiresAt: expiryFromToken(response.access_token) ?? Date.now() + response.expires_in * 1000,
  };
}

export function storeSession(session: Session): void {
  if (typeof window === "undefined") return;
  window.localStorage.setItem(STORAGE_KEY, JSON.stringify(session));
  window.dispatchEvent(new Event(SESSION_EVENT));
}

export function clearSession(): void {
  if (typeof window === "undefined") return;
  window.localStorage.removeItem(STORAGE_KEY);
  window.dispatchEvent(new Event(SESSION_EVENT));
}

/** Returns the stored session, or null when absent, corrupt or expired. */
export function readSession(): Session | null {
  if (typeof window === "undefined") return null;

  const raw = window.localStorage.getItem(STORAGE_KEY);
  if (!raw) return null;

  let session: Session;
  try {
    session = JSON.parse(raw) as Session;
  } catch {
    window.localStorage.removeItem(STORAGE_KEY);
    return null;
  }

  if (!session?.token || typeof session.expiresAt !== "number") {
    window.localStorage.removeItem(STORAGE_KEY);
    return null;
  }

  if (Date.now() + EXPIRY_SKEW_MS >= session.expiresAt) {
    window.localStorage.removeItem(STORAGE_KEY);
    return null;
  }

  return session;
}

export function authHeaders(): Record<string, string> {
  const session = readSession();
  return session ? { Authorization: `Bearer ${session.token}` } : {};
}

/**
 * Notifies on login, logout and expiry — including from another tab, which is
 * what the native `storage` event covers.
 */
export function onSessionChange(listener: () => void): () => void {
  if (typeof window === "undefined") return () => {};

  const onStorage = (event: StorageEvent) => {
    if (event.key === null || event.key === STORAGE_KEY) listener();
  };

  window.addEventListener(SESSION_EVENT, listener);
  window.addEventListener("storage", onStorage);
  return () => {
    window.removeEventListener(SESSION_EVENT, listener);
    window.removeEventListener("storage", onStorage);
  };
}

/** Reads `exp` without verifying the signature — the server does that. */
function expiryFromToken(token: string): number | null {
  const payload = token.split(".")[1];
  if (!payload) return null;

  try {
    const json = atob(payload.replace(/-/g, "+").replace(/_/g, "/"));
    const claims = JSON.parse(json) as { exp?: number };
    return typeof claims.exp === "number" ? claims.exp * 1000 : null;
  } catch {
    return null;
  }
}
