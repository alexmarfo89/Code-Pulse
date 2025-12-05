"use client";

import { useEffect, useState } from "react";

import { AppShell } from "@/components/AppShell";
import { AuthGuard } from "@/components/AuthGuard";
import { TrendChart } from "@/components/TrendChart";
import { ApiError, getStats, getTrend, type AnalysisStats, type TrendPoint } from "@/lib/api";
import { RISK_TEXT_CLASS, percent, riskBand, signedPercent } from "@/lib/format";

const WINDOWS = [25, 50, 100] as const;

export default function TrendsPage() {
  return (
    <AuthGuard>
      {(session) => (
        <AppShell session={session}>
          <Trends />
        </AppShell>
      )}
    </AuthGuard>
  );
}

function Trends() {
  const [limit, setLimit] = useState<number>(50);
  const [points, setPoints] = useState<TrendPoint[]>([]);
  const [stats, setStats] = useState<AnalysisStats | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);

    Promise.all([getTrend(limit, controller.signal), getStats(controller.signal)])
      .then(([trend, summary]) => {
        setPoints(trend);
        setStats(summary);
        setError(null);
      })
      .catch((cause: unknown) => {
        if (controller.signal.aborted) return;
        if (cause instanceof ApiError && cause.isUnauthorized) return;
        setError("Could not load trend data.");
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });

    return () => controller.abort();
  }, [limit]);

  const withCoverage = points.filter((p) => p.lineCoverageDelta !== null);
  const regressions = withCoverage.filter((p) => (p.lineCoverageDelta ?? 0) < 0).length;

  return (
    <div className="space-y-6">
      <div className="flex items-end justify-between gap-4">
        <div>
          <h1 className="text-lg font-semibold text-white">Trends</h1>
          <p className="mt-0.5 text-sm text-slate-500">Bug risk over the most recent analyses.</p>
        </div>

        <div className="flex gap-1" role="group" aria-label="Sample window">
          {WINDOWS.map((size) => (
            <button
              key={size}
              type="button"
              onClick={() => setLimit(size)}
              aria-pressed={limit === size}
              className={`rounded-md px-2.5 py-1 text-xs transition ${
                limit === size ? "bg-ink-700 text-slate-200" : "text-slate-500 hover:text-slate-300"
              }`}
            >
              Last {size}
            </button>
          ))}
        </div>
      </div>

      {error && <p className="panel border-risk-severe/40 px-4 py-3 text-sm text-risk-severe">{error}</p>}

      <div className="panel px-4 py-5">
        {loading ? (
          <div className="flex h-[240px] items-center justify-center text-sm text-slate-500">Loading…</div>
        ) : (
          <TrendChart points={points} />
        )}
      </div>

      <dl className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <Card
          label="Average risk"
          value={stats ? percent(stats.average_bug_risk) : "—"}
          className={stats ? RISK_TEXT_CLASS[riskBand(stats.average_bug_risk)] : undefined}
        />
        <Card
          label="Average coverage delta"
          value={stats ? signedPercent(stats.average_coverage_delta) : "—"}
          className={stats && stats.average_coverage_delta < 0 ? "text-risk-high" : "text-risk-low"}
        />
        <Card label="Plotted" value={`${points.length}`} />
        <Card
          label="Coverage regressions"
          value={withCoverage.length > 0 ? `${regressions}/${withCoverage.length}` : "—"}
          className={regressions > 0 ? "text-risk-high" : undefined}
        />
      </dl>
    </div>
  );
}

function Card({ label, value, className }: { label: string; value: string; className?: string }) {
  return (
    <div className="panel px-4 py-3">
      <dt className="text-[11px] uppercase tracking-wider text-slate-500">{label}</dt>
      <dd className={`mt-1 text-xl font-semibold tabular-nums ${className ?? "text-slate-100"}`}>{value}</dd>
    </div>
  );
}
