"use client";

import { useEffect } from "react";

/**
 * Route-level error boundary.
 *
 * Next.js remounts the segment when `reset` is called, which is enough to
 * recover from a transient fetch failure without a full page reload.
 */
export default function Error({ error, reset }: { error: Error & { digest?: string }; reset: () => void }) {
  useEffect(() => {
    console.error("dashboard error boundary", error);
  }, [error]);

  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="panel max-w-md px-6 py-8 text-center">
        <h1 className="text-base font-semibold text-white">Something broke</h1>
        <p className="mt-2 text-sm text-slate-400">
          The page could not be rendered. This is usually a transient failure talking to the gateway.
        </p>
        {error.digest && <p className="mt-3 font-mono text-[11px] text-slate-600">ref {error.digest}</p>}
        <button type="button" onClick={reset} className="btn-primary mt-5">
          Try again
        </button>
      </div>
    </div>
  );
}
