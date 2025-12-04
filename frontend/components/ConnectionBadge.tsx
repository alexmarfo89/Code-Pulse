import type { StreamState } from "@/lib/stream";

const PRESENTATION: Record<StreamState, { label: string; dot: string; text: string }> = {
  connecting: { label: "Connecting", dot: "bg-slate-400", text: "text-slate-400" },
  open: { label: "Live", dot: "bg-risk-low", text: "text-risk-low" },
  reconnecting: { label: "Reconnecting", dot: "bg-risk-moderate", text: "text-risk-moderate" },
  closed: { label: "Offline", dot: "bg-risk-severe", text: "text-risk-severe" },
};

export function ConnectionBadge({ state }: { state: StreamState }) {
  const { label, dot, text } = PRESENTATION[state];
  const animated = state === "open" || state === "connecting" || state === "reconnecting";

  return (
    <span className={`badge bg-ink-800 ${text}`} role="status" aria-live="polite">
      <span className={`h-1.5 w-1.5 rounded-full ${dot} ${animated ? "animate-pulse-ring" : ""}`} aria-hidden="true" />
      {label}
    </span>
  );
}
