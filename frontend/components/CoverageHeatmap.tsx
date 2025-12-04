import type { CoverageDelta, FileCoverageDelta } from "@/lib/api";
import { percent, signedPercent } from "@/lib/format";

/** Deltas below this are rounding noise and render as neutral. */
const NEUTRAL_BAND = 0.001;

export function CoverageHeatmap({ coverage }: { coverage: CoverageDelta | null }) {
  if (!coverage?.available) {
    return (
      <div className="panel px-4 py-8 text-center">
        <p className="text-sm text-slate-400">No coverage data</p>
        <p className="mt-1 text-xs text-slate-600">
          Attach JaCoCo reports for the base and head commits to see a coverage delta.
        </p>
      </div>
    );
  }

  // Worst regressions first: a reviewer cares about what got less tested.
  const files = [...coverage.files].sort((a, b) => a.lineCoverageDelta - b.lineCoverageDelta);

  return (
    <div className="panel overflow-hidden">
      <div className="panel-heading">
        <h2 className="panel-title">Coverage</h2>
        <DeltaPill value={coverage.lineCoverageDelta} />
      </div>

      <dl className="grid grid-cols-2 gap-px border-b border-ink-700 bg-ink-700 sm:grid-cols-4">
        <Summary label="Lines before" value={percent(coverage.lineCoverageBefore, 1)} />
        <Summary label="Lines after" value={percent(coverage.lineCoverageAfter, 1)} />
        <Summary label="Branches before" value={percent(coverage.branchCoverageBefore, 1)} />
        <Summary label="Branches after" value={percent(coverage.branchCoverageAfter, 1)} />
      </dl>

      {files.length === 0 ? (
        <p className="px-4 py-6 text-center text-sm text-slate-500">No per-file changes reported.</p>
      ) : (
        <ul className="divide-y divide-ink-800">
          {files.map((file) => (
            <FileRow key={file.path} file={file} />
          ))}
        </ul>
      )}
    </div>
  );
}

function FileRow({ file }: { file: FileCoverageDelta }) {
  return (
    <li className="flex items-center gap-3 px-4 py-2.5">
      <span
        className={`h-8 w-1 shrink-0 rounded-full ${cellColor(file.lineCoverageDelta)}`}
        aria-hidden="true"
      />
      <div className="min-w-0 flex-1">
        <p className="truncate font-mono text-xs text-slate-300" title={file.path}>
          {file.path}
        </p>
        <p className="mt-0.5 text-[11px] text-slate-600">
          {percent(file.lineCoverageBefore, 1)} → {percent(file.lineCoverageAfter, 1)}
          {file.coveredLinesDelta !== 0 && (
            <span className="ml-2">
              {file.coveredLinesDelta > 0 ? "+" : ""}
              {file.coveredLinesDelta} covered
            </span>
          )}
        </p>
      </div>
      <DeltaPill value={file.lineCoverageDelta} />
    </li>
  );
}

function Summary({ label, value }: { label: string; value: string }) {
  return (
    <div className="bg-ink-900 px-4 py-3">
      <dt className="text-[11px] uppercase tracking-wider text-slate-500">{label}</dt>
      <dd className="mt-0.5 text-sm font-semibold tabular-nums text-slate-200">{value}</dd>
    </div>
  );
}

function DeltaPill({ value }: { value: number }) {
  if (Math.abs(value) < NEUTRAL_BAND) {
    return <span className="badge bg-slate-500/10 text-slate-400">no change</span>;
  }

  const improved = value > 0;
  return (
    <span className={`badge tabular-nums ${improved ? "bg-risk-low/10 text-risk-low" : "bg-risk-severe/10 text-risk-severe"}`}>
      {signedPercent(value)}
    </span>
  );
}

function cellColor(delta: number): string {
  if (delta <= -0.05) return "bg-risk-severe";
  if (delta < -NEUTRAL_BAND) return "bg-risk-high";
  if (delta > 0.05) return "bg-risk-low";
  if (delta > NEUTRAL_BAND) return "bg-risk-low/60";
  return "bg-ink-600";
}
