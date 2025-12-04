import Link from "next/link";

import type { AnalysisSummary } from "@/lib/api";
import {
  RISK_BADGE_CLASS,
  RISK_BG_CLASS,
  RISK_LABEL,
  percent,
  relativeTime,
  riskBand,
  shortRepo,
} from "@/lib/format";

interface PrCardProps {
  analysis: AnalysisSummary;
  /** Highlights rows that arrived over the live stream this session. */
  isLive?: boolean;
}

export function PrCard({ analysis, isLive = false }: PrCardProps) {
  const band = riskBand(analysis.bugRiskScore);

  return (
    <Link
      href={`/pr/${analysis.prEventId}`}
      className="panel group block p-4 transition hover:border-accent/60 hover:bg-ink-850"
    >
      <div className="flex items-start justify-between gap-3">
        <div className="min-w-0">
          <p className="truncate text-sm font-medium text-slate-200 group-hover:text-white">
            {shortRepo(analysis.repo)}
          </p>
          <p className="mt-0.5 text-xs text-slate-500">
            #{analysis.githubPrId} · {relativeTime(analysis.createdAt)}
          </p>
        </div>

        <span className={`badge shrink-0 ${RISK_BADGE_CLASS[band]}`}>
          {isLive && <span className="h-1.5 w-1.5 rounded-full bg-current animate-pulse-ring" aria-hidden="true" />}
          {RISK_LABEL[band]}
        </span>
      </div>

      <dl className="mt-4 grid grid-cols-2 gap-3">
        <Metric label="Bug risk" value={percent(analysis.bugRiskScore)} score={analysis.bugRiskScore} />
        <Metric label="Complexity" value={percent(analysis.complexityScore)} score={analysis.complexityScore} />
      </dl>
    </Link>
  );
}

function Metric({ label, value, score }: { label: string; value: string; score: number }) {
  const band = riskBand(score);

  return (
    <div>
      <dt className="text-[11px] uppercase tracking-wider text-slate-500">{label}</dt>
      <dd className="mt-1 flex items-center gap-2">
        <span className="text-sm font-semibold tabular-nums text-slate-200">{value}</span>
        <span className="h-1 flex-1 overflow-hidden rounded-full bg-ink-700">
          <span
            className={`block h-full rounded-full ${RISK_BG_CLASS[band]} transition-[width] duration-500`}
            style={{ width: `${Math.min(100, Math.max(2, score * 100))}%` }}
          />
        </span>
      </dd>
    </div>
  );
}
