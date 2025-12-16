"use client";

import { useEffect, useState } from "react";

import { AppShell } from "@/components/AppShell";
import { AuthGuard } from "@/components/AuthGuard";
import { ConnectionBadge } from "@/components/ConnectionBadge";
import { LiveFeed } from "@/components/LiveFeed";
import { PrCard } from "@/components/PrCard";
import { StatsBar } from "@/components/StatsBar";
import { ApiError, getStats, type AnalysisStats } from "@/lib/api";
import { useAnalysisFeed, useDocumentVisible } from "@/lib/useAnalysisFeed";

/** Stats are aggregates, not events, so they are polled rather than streamed. */
const STATS_POLL_MS = 30_000;

export default function DashboardPage() {
  return (
    <AuthGuard>
      {(session) => (
        <AppShell session={session}>
          <Dashboard />
        </AppShell>
      )}
    </AuthGuard>
  );
}

function Dashboard() {
  const { analyses, liveIds, frames, state, loading, error, reload } = useAnalysisFeed();
  const [stats, setStats] = useState<AnalysisStats | null>(null);
  const visible = useDocumentVisible();

  useEffect(() => {
    if (!visible) return;

    const controller = new AbortController();
    const load = async () => {
      try {
        setStats(await getStats(controller.signal));
      } catch (cause) {
        // Stats are decoration; a failure here must not blank the feed. An
        // expired token is already handled by the guard.
        if (!(cause instanceof ApiError)) return;
      }
    };

    void load();
    const timer = setInterval(() => void load(), STATS_POLL_MS);
    return () => {
      controller.abort();
      clearInterval(timer);
    };
  }, [visible, analyses.length]);

  return (
    <div className="space-y-6">
      <div className="flex items-center justify-between gap-4">
        <div>
          <h1 className="text-lg font-semibold text-white">Pull request analysis</h1>
          <p className="mt-0.5 text-sm text-slate-500">
            Bug risk, complexity and coverage for every pull request as it lands.
          </p>
        </div>
        <ConnectionBadge state={state} />
      </div>

      <StatsBar stats={stats} analyses={analyses} />

      {error && (
        <div className="panel flex items-center justify-between gap-4 border-risk-severe/40 px-4 py-3">
          <p className="text-sm text-risk-severe">{error}</p>
          <button
            type="button"
            onClick={reload}
            className="rounded-lg border border-ink-600 px-3 py-1.5 text-xs text-slate-300 transition hover:text-white"
          >
            Retry
          </button>
        </div>
      )}

      <div className="grid gap-6 xl:grid-cols-[1fr_340px]">
        {loading && analyses.length === 0 ? (
          <SkeletonGrid />
        ) : analyses.length === 0 ? (
          <EmptyState />
        ) : (
          <ul className="grid content-start gap-3 sm:grid-cols-2">
            {analyses.map((analysis) => (
              <li key={analysis.prEventId} className="animate-fade-in-up">
                <PrCard analysis={analysis} isLive={liveIds.has(analysis.prEventId)} />
              </li>
            ))}
          </ul>
        )}

        <aside className="xl:sticky xl:top-20 xl:self-start">
          <LiveFeed frames={frames} state={state} />
        </aside>
      </div>
    </div>
  );
}

function SkeletonGrid() {
  return (
    <ul className="grid content-start gap-3 sm:grid-cols-2" aria-hidden="true">
      {Array.from({ length: 6 }, (_, i) => (
        <li key={i} className="panel h-[120px] animate-pulse-ring bg-ink-900" />
      ))}
    </ul>
  );
}

function EmptyState() {
  return (
    <div className="panel flex flex-col items-center gap-2 px-6 py-16 text-center">
      <p className="text-sm font-medium text-slate-300">No analyses yet</p>
      <p className="max-w-md text-sm text-slate-500">
        Point a GitHub webhook at the gateway, or run <code className="text-slate-400">make seed</code> to push a
        sample pull request through the pipeline.
      </p>
    </div>
  );
}
