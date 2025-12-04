import type { AnalysisStats, AnalysisSummary } from "@/lib/api";
import { RISK_TEXT_CLASS, percent, riskBand } from "@/lib/format";

interface StatsBarProps {
  stats: AnalysisStats | null;
  analyses: AnalysisSummary[];
}

export function StatsBar({ stats, analyses }: StatsBarProps) {
  // The server-wide average covers every analysis ever stored; the counts below
  // describe only what is currently on screen, so they are labelled as such.
  const elevated = analyses.filter((a) => a.bugRiskScore >= 0.5).length;
  const averageComplexity =
    analyses.length > 0 ? analyses.reduce((sum, a) => sum + a.complexityScore, 0) / analyses.length : 0;

  return (
    <dl className="grid grid-cols-2 gap-3 lg:grid-cols-4">
      <StatCard label="Analysed" value={stats ? stats.analysed_total.toLocaleString() : "—"} hint="all time" />
      <StatCard
        label="Avg bug risk"
        value={stats ? percent(stats.average_bug_risk) : "—"}
        hint={stats ? `over ${stats.sample_size.toLocaleString()} PRs` : "all time"}
        className={stats ? RISK_TEXT_CLASS[riskBand(stats.average_bug_risk)] : undefined}
      />
      <StatCard
        label="Elevated risk"
        value={analyses.length > 0 ? `${elevated}` : "—"}
        hint="shown, ≥50% risk"
        className={elevated > 0 ? "text-risk-high" : undefined}
      />
      <StatCard
        label="Avg complexity"
        value={analyses.length > 0 ? percent(averageComplexity) : "—"}
        hint="shown"
      />
    </dl>
  );
}

function StatCard({
  label,
  value,
  hint,
  className,
}: {
  label: string;
  value: string;
  hint: string;
  className?: string;
}) {
  return (
    <div className="panel px-4 py-3">
      <dt className="text-[11px] uppercase tracking-wider text-slate-500">{label}</dt>
      <dd className={`mt-1 text-2xl font-semibold tabular-nums ${className ?? "text-slate-100"}`}>{value}</dd>
      <p className="mt-0.5 text-[11px] text-slate-600">{hint}</p>
    </div>
  );
}
