"use client";

import { useRouter, useSearchParams } from "next/navigation";
import { Suspense, useEffect, useState } from "react";

import { ApiError, login } from "@/lib/api";
import { readSession, storeSession } from "@/lib/auth";

export default function LoginPage() {
  return (
    <Suspense fallback={null}>
      <LoginForm />
    </Suspense>
  );
}

function LoginForm() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const nextPath = safeRedirect(searchParams.get("next"));

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Someone arriving with a live session has no business seeing this form.
  useEffect(() => {
    if (readSession()) router.replace(nextPath);
  }, [router, nextPath]);

  async function onSubmit(event: React.FormEvent) {
    event.preventDefault();
    setSubmitting(true);
    setError(null);

    try {
      storeSession(await login(email, password));
      router.replace(nextPath);
    } catch (err) {
      setError(describe(err));
      setSubmitting(false);
    }
  }

  return (
    <main className="flex min-h-screen items-center justify-center px-4">
      <div className="w-full max-w-sm animate-fade-in-up">
        <div className="mb-8 text-center">
          <PulseMark />
          <h1 className="mt-4 text-2xl font-semibold text-white">CodePulse</h1>
          <p className="mt-1 text-sm text-slate-400">Code review intelligence</p>
        </div>

        <form onSubmit={onSubmit} className="panel space-y-4 p-6">
          <div>
            <label className="field-label" htmlFor="email">
              Email
            </label>
            <input
              id="email"
              type="email"
              autoComplete="username"
              required
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              className="field-input"
              placeholder="demo@codepulse.dev"
            />
          </div>

          <div>
            <label className="field-label" htmlFor="password">
              Password
            </label>
            <input
              id="password"
              type="password"
              autoComplete="current-password"
              required
              minLength={8}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              className="field-input"
              placeholder="••••••••"
            />
          </div>

          {error && (
            <p role="alert" className="rounded-lg bg-risk-severe/10 px-3 py-2 text-sm text-risk-severe">
              {error}
            </p>
          )}

          <button type="submit" disabled={submitting} className="btn-primary w-full">
            {submitting ? "Signing in…" : "Sign in"}
          </button>
        </form>

        <p className="mt-4 text-center text-xs text-slate-500">
          Demo account: <span className="font-mono text-slate-400">demo@codepulse.dev</span> /{" "}
          <span className="font-mono text-slate-400">codepulse-demo</span>
        </p>
      </div>
    </main>
  );
}

function describe(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 401) return "Invalid email or password.";
    if (error.status === 429) return "Too many attempts. Wait a moment and try again.";
    if (error.status === 503) return "Authentication is unavailable. Is the gateway running?";
    return error.message;
  }
  return "Could not reach the gateway.";
}

/** Blocks open redirects: only same-site absolute paths are honoured. */
function safeRedirect(value: string | null): string {
  if (!value || !value.startsWith("/") || value.startsWith("//")) return "/dashboard";
  return value;
}

function PulseMark() {
  return (
    <svg viewBox="0 0 32 32" className="mx-auto h-12 w-12" aria-hidden="true">
      <rect width="32" height="32" rx="7" className="fill-ink-900" />
      <path
        d="M4 17h5l3-7 4 14 3-9 2 3h7"
        fill="none"
        strokeWidth="2.2"
        strokeLinecap="round"
        strokeLinejoin="round"
        className="stroke-accent"
      />
    </svg>
  );
}
