"use client";

import Link from "next/link";
import { useParams } from "next/navigation";
import { useEffect, useState } from "react";

import { AgentTrace } from "@/components/AgentTrace";
import { AppShell } from "@/components/AppShell";
import { AuthGuard } from "@/components/AuthGuard";
import { CoverageHeatmap } from "@/components/CoverageHeatmap";
import { IssueTable } from "@/components/IssueTable";
import { RiskGauge } from "@/components/RiskGauge";
import { ApiError, getAnalysis, type AnalysisDetail } from "@/lib/api";
import { relativeTime } from "@/lib/format";

export default function PrDetailPage() {
  return (
    <AuthGuard>
      {(session) => (
        <AppShell session={session}>
          <PrDetail />
        </AppShell>
      )}
    </AuthGuard>
  );
}

function PrDetail() {
  const params = useParams<{ id: string }>();
  const id = params?.id;

  const [analysis, setAnalysis] = useState<AnalysisDetail | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    if (!id) return;

    const controller = new AbortController();
    setLoading(true);

    getAnalysis(id, controller.signal)
      .then((detail) => {
        setAnalysis(detail);
        setError(null);
      })
      .catch((cause: unknown) => {
        if (controller.signal.aborted) return;
        if (cause instanceof ApiError && cause.isUnauthorized) return;
        setError(
          cause instanceof ApiError && cause.status === 404
            ? "No analysis found for this pull request."
            : "Could not load this analysis.",
        );
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });

    return () => controller.abort();
  }, [id]);

  if (loading) {
    return <p className="py-20 text-center text-sm text-slate-500">Loading analysis…</p>;
  }

  if (error || !analysis) {
    return (
      <div className="panel px-6 py-16 text-center">
        <p className="text-sm text-slate-300">{error ?? "Not found"}</p>
        <Link href="/dashboard" className="mt-3 inline-block text-sm text-accent-soft hover:underline">
          Back to dashboard
        </Link>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <div>
        <Link href="/dashboard" className="text-xs text-slate-500 transition hover:text-slate-300">
          ← Dashboard
        </Link>
        <h1 className="mt-2 text-lg font-semibold text-white">
          {analysis.repo}
          <span className="ml-2 font-normal text-slate-500">#{analysis.githubPrId}</span>
        </h1>
        <p className="mt-0.5 text-sm text-slate-500">Analysed {relativeTime(analysis.createdAt)}</p>
      </div>

      <div className="grid gap-6 lg:grid-cols-[280px_1fr]">
        <div className="panel flex items-center justify-around gap-4 px-4 py-6 lg:flex-col">
          <RiskGauge score={analysis.bugRiskScore} label="Bug risk" />
          <RiskGauge score={analysis.complexityScore} label="Complexity" size={104} />
        </div>

        <div className="space-y-6">
          <AgentTrace stages={analysis.stages ?? []} />
          <CoverageHeatmap coverage={analysis.coverage} />
          <IssueTable issues={analysis.issues} />
        </div>
      </div>
    </div>
  );
}
