import Link from "next/link";

import type { AnalysisFrame } from "@/lib/api";
import type { StreamState } from "@/lib/stream";
import { RISK_BADGE_CLASS, percent, relativeTime, riskBand, shortRepo } from "@/lib/format";

import { AgentTrace } from "./AgentTrace";

/**
 * Pipeline activity as it happens: each frame from the socket with its stage
 * waterfall, so a slow or degraded stage is visible the moment it occurs.
 */
export function LiveFeed({ frames, state }: { frames: AnalysisFrame[]; state: StreamState }) {
  return (
    <section className="panel" aria-live="polite" aria-label="Live pipeline activity">
      <header className="panel-heading">
        <h2 className="panel-title">Live feed</h2>
        <span className="text-[11px] text-slate-500">{frames.length > 0 ? `${frames.length} this session` : ""}</span>
      </header>

      {frames.length === 0 ? (
        <p className="px-4 py-8 text-center text-sm text-slate-500">
          {state === "open"
            ? "Listening for new pull requests…"
            : "Waiting for the stream to connect."}
        </p>
      ) : (
        <ol className="divide-y divide-ink-700">
          {frames.map((frame) => (
            <li key={frame.prEventId} className="animate-fade-in-up">
              <Link href={`/pr/${frame.prEventId}`} className="block px-4 py-3 transition hover:bg-ink-850">
                <div className="flex items-center justify-between gap-3">
                  <p className="min-w-0 truncate text-sm text-slate-200">
                    {shortRepo(frame.repo)}
                    <span className="ml-1.5 text-slate-500">#{frame.githubPrId}</span>
                  </p>
                  <span className={`badge shrink-0 ${RISK_BADGE_CLASS[riskBand(frame.bugRiskScore)]}`}>
                    {percent(frame.bugRiskScore)}
                  </span>
                </div>
                <p className="mb-2 mt-0.5 text-[11px] text-slate-600">
                  {relativeTime(frame.createdAt)} · {frame.issues.length} issues · {frame.pipelineMs}ms end to end
                </p>
                <AgentTrace stages={frame.stages} compact />
              </Link>
            </li>
          ))}
        </ol>
      )}
    </section>
  );
}
