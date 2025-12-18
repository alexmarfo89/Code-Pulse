import type { StageTrace } from "@/lib/api";

/**
 * Waterfall of the three pipeline stages.
 *
 * The stages run concurrently, so every bar starts at zero and the longest one
 * is the critical path. Drawing them end to end would suggest a sequential
 * pipeline and overstate the latency by roughly a factor of three.
 */

const STAGE_LABEL: Record<string, string> = {
  ml: "ML scoring",
  static: "Static analysis",
  coverage: "Coverage diff",
};

const STATUS_BAR: Record<string, string> = {
  ok: "bg-accent",
  degraded: "bg-risk-moderate",
  failed: "bg-risk-severe",
};

const STATUS_TEXT: Record<string, string> = {
  ok: "text-slate-400",
  degraded: "text-risk-moderate",
  failed: "text-risk-severe",
  skipped: "text-slate-500",
};

interface AgentTraceProps {
  stages: StageTrace[];
  /** End-to-end time including persistence; only known for live frames. */
  pipelineMs?: number;
  compact?: boolean;
}

export function AgentTrace({ stages, pipelineMs, compact = false }: AgentTraceProps) {
  if (stages.length === 0) {
    return compact ? null : (
      <section className="panel">
        <header className="panel-heading">
          <h2 className="panel-title">Pipeline trace</h2>
        </header>
        <p className="px-4 py-6 text-sm text-slate-500">No stage trace was recorded for this analysis.</p>
      </section>
    );
  }

  const criticalPath = Math.max(...stages.map((s) => s.durationMs), 1);
  const bars = (
    <ol className={compact ? "space-y-1" : "space-y-3"}>
      {stages.map((stage) => (
        <StageRow key={stage.stage} stage={stage} scale={criticalPath} compact={compact} />
      ))}
    </ol>
  );

  if (compact) return bars;

  return (
    <section className="panel">
      <header className="panel-heading">
        <h2 className="panel-title">Pipeline trace</h2>
        <p className="text-xs tabular-nums text-slate-500">
          critical path {formatMs(criticalPath)}
          {pipelineMs !== undefined && <> · end to end {formatMs(pipelineMs)}</>}
        </p>
      </header>
      <div className="px-4 py-4">{bars}</div>
    </section>
  );
}

function StageRow({ stage, scale, compact }: { stage: StageTrace; scale: number; compact: boolean }) {
  const status = stage.status.toLowerCase();
  const skipped = status === "skipped";
  const width = skipped ? 0 : Math.max(2, (stage.durationMs / scale) * 100);
  const label = STAGE_LABEL[stage.stage] ?? stage.stage;
  const duration = skipped ? "off" : formatMs(stage.durationMs);

  return (
    <li className={compact ? "grid grid-cols-[72px_1fr_44px] items-center gap-2" : ""}>
      {compact ? (
        <span className="truncate text-[11px] text-slate-500">{label}</span>
      ) : (
        <div className="mb-1 flex items-baseline justify-between gap-3 text-xs">
          <span className="font-medium text-slate-300">{label}</span>
          <span className={`truncate ${STATUS_TEXT[status] ?? "text-slate-400"}`}>{stage.detail ?? status}</span>
        </div>
      )}

      <div className={`flex items-center gap-3 ${compact ? "" : "text-xs"}`}>
        <span className={`${compact ? "h-1" : "h-2"} flex-1 overflow-hidden rounded-full bg-ink-700`}>
          <span
            className={`block h-full rounded-full ${STATUS_BAR[status] ?? "bg-slate-500"} transition-[width] duration-500`}
            style={{ width: `${width}%` }}
            title={`${label}: ${status}, ${duration}`}
          />
        </span>
        {!compact && <span className="w-14 text-right tabular-nums text-slate-500">{duration}</span>}
      </div>

      {compact && <span className="text-right text-[11px] tabular-nums text-slate-500">{duration}</span>}
    </li>
  );
}

function formatMs(ms: number): string {
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${Math.round(ms)}ms`;
}
