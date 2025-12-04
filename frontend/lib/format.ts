/** Shared presentation helpers so a number means the same thing on every page. */

export type RiskBand = "low" | "moderate" | "high" | "severe";

/** Thresholds are shared with the ML service's own severity language. */
export function riskBand(score: number): RiskBand {
  if (score < 0.25) return "low";
  if (score < 0.5) return "moderate";
  if (score < 0.75) return "high";
  return "severe";
}

export const RISK_COLORS: Record<RiskBand, string> = {
  low: "#34d399",
  moderate: "#fbbf24",
  high: "#fb923c",
  severe: "#f87171",
};

export const RISK_TEXT_CLASS: Record<RiskBand, string> = {
  low: "text-risk-low",
  moderate: "text-risk-moderate",
  high: "text-risk-high",
  severe: "text-risk-severe",
};

export const RISK_BADGE_CLASS: Record<RiskBand, string> = {
  low: "bg-risk-low/10 text-risk-low",
  moderate: "bg-risk-moderate/10 text-risk-moderate",
  high: "bg-risk-high/10 text-risk-high",
  severe: "bg-risk-severe/10 text-risk-severe",
};

/**
 * Written out in full because Tailwind scans source for literal class names;
 * an interpolated `bg-risk-${band}` is purged from the stylesheet.
 */
export const RISK_BG_CLASS: Record<RiskBand, string> = {
  low: "bg-risk-low",
  moderate: "bg-risk-moderate",
  high: "bg-risk-high",
  severe: "bg-risk-severe",
};

export const RISK_LABEL: Record<RiskBand, string> = {
  low: "Low risk",
  moderate: "Moderate",
  high: "High risk",
  severe: "Severe",
};

/** 0–1 score as a whole-number percentage. */
export function percent(value: number, digits = 0): string {
  return `${(value * 100).toFixed(digits)}%`;
}

/** Coverage deltas are meaningless without their sign. */
export function signedPercent(value: number, digits = 1): string {
  const formatted = (value * 100).toFixed(digits);
  return value > 0 ? `+${formatted}%` : `${formatted}%`;
}

export function relativeTime(iso: string): string {
  const then = new Date(iso).getTime();
  if (Number.isNaN(then)) return "unknown";

  const seconds = Math.round((Date.now() - then) / 1000);
  if (seconds < 45) return "just now";

  const units: [number, Intl.RelativeTimeFormatUnit][] = [
    [60, "second"],
    [3600, "minute"],
    [86_400, "hour"],
    [604_800, "day"],
    [2_629_800, "week"],
    [31_557_600, "month"],
  ];

  const formatter = new Intl.RelativeTimeFormat("en", { numeric: "auto" });
  let previous = 1;
  for (const [limit, unit] of units) {
    if (seconds < limit) return formatter.format(-Math.round(seconds / previous), unit);
    previous = limit;
  }
  return formatter.format(-Math.round(seconds / 31_557_600), "year");
}

export function severityClass(severity: string): string {
  switch (severity.toUpperCase()) {
    case "ERROR":
      return "bg-risk-severe/10 text-risk-severe";
    case "WARNING":
      return "bg-risk-moderate/10 text-risk-moderate";
    default:
      return "bg-slate-500/10 text-slate-400";
  }
}

/** Trims a repository path to its last two segments for dense layouts. */
export function shortRepo(repo: string): string {
  const parts = repo.split("/");
  return parts.length > 2 ? parts.slice(-2).join("/") : repo;
}
