"use client";

/**
 * Multi-series time chart for Prometheus range data.
 *
 * Hand-rolled for the same reason as TrendChart. Samples are absent wherever
 * Prometheus had nothing to report, so lines break across gaps instead of
 * interpolating: a straight line through an outage would claim latency was
 * measured when it was not.
 */

import { useId, useMemo, useState } from "react";

import type { Sample } from "@/lib/api";

const WIDTH = 720;
const HEIGHT = 200;
const PADDING = { top: 12, right: 12, bottom: 24, left: 52 };
const PLOT_WIDTH = WIDTH - PADDING.left - PADDING.right;
const PLOT_HEIGHT = HEIGHT - PADDING.top - PADDING.bottom;

export type ValueUnit = "seconds" | "ratio" | "rate";

export interface ChartSeries {
  key: string;
  label: string;
  color: string;
  samples: Sample[];
}

export interface Threshold {
  value: number;
  label: string;
}

interface LatencyChartProps {
  series: ChartSeries[];
  unit: ValueUnit;
  /** Plot domain in unix seconds, so an idle window still draws its axis. */
  domain: [number, number];
  stepSeconds: number;
  thresholds?: Threshold[];
}

export function LatencyChart({ series, unit, domain, stepSeconds, thresholds = [] }: LatencyChartProps) {
  const clipId = useId();
  const [cursor, setCursor] = useState<number | null>(null);
  const [start, end] = domain;
  const span = Math.max(1, end - start);

  const yMax = useMemo(() => {
    const peak = Math.max(0, ...series.flatMap((s) => s.samples.map(([, v]) => v)), ...thresholds.map((t) => t.value));
    if (peak === 0) return unit === "ratio" ? 0.01 : 1;
    return niceCeiling(peak * 1.1);
  }, [series, thresholds, unit]);

  const x = (t: number) => PADDING.left + ((t - start) / span) * PLOT_WIDTH;
  const y = (v: number) => PADDING.top + (1 - Math.min(v, yMax) / yMax) * PLOT_HEIGHT;

  const paths = series.map((s) => ({ ...s, d: pathWithGaps(s.samples, stepSeconds, x, y) }));
  const hasData = series.some((s) => s.samples.length > 0);
  const ticks = [0, 0.25, 0.5, 0.75, 1].map((f) => f * yMax);

  const cursorTime = cursor === null ? null : start + ((cursor - PADDING.left) / PLOT_WIDTH) * span;
  const readings =
    cursorTime === null
      ? []
      : series.map((s) => ({ ...s, value: nearest(s.samples, cursorTime, stepSeconds) }));

  return (
    <div className="relative">
      <svg
        viewBox={`0 0 ${WIDTH} ${HEIGHT}`}
        className="w-full"
        role="img"
        aria-label={series.map((s) => s.label).join(", ")}
        onMouseMove={(event) => {
          const rect = event.currentTarget.getBoundingClientRect();
          const px = ((event.clientX - rect.left) / rect.width) * WIDTH;
          setCursor(px >= PADDING.left && px <= WIDTH - PADDING.right ? px : null);
        }}
        onMouseLeave={() => setCursor(null)}
      >
        <defs>
          <clipPath id={clipId}>
            <rect x={PADDING.left} y={PADDING.top} width={PLOT_WIDTH} height={PLOT_HEIGHT} />
          </clipPath>
        </defs>

        {ticks.map((tick) => (
          <g key={tick}>
            <line x1={PADDING.left} x2={WIDTH - PADDING.right} y1={y(tick)} y2={y(tick)} stroke="#1e2634" />
            <text x={PADDING.left - 8} y={y(tick) + 3} textAnchor="end" className="fill-slate-600 text-[10px]">
              {formatValue(tick, unit)}
            </text>
          </g>
        ))}

        {[0, 0.5, 1].map((f) => {
          const t = start + f * span;
          return (
            <text
              key={f}
              x={x(t)}
              y={HEIGHT - 6}
              textAnchor={f === 0 ? "start" : f === 1 ? "end" : "middle"}
              className="fill-slate-600 text-[10px]"
            >
              {formatClock(t, span)}
            </text>
          );
        })}

        {thresholds.map((threshold) => (
          <g key={threshold.label}>
            <line
              x1={PADDING.left}
              x2={WIDTH - PADDING.right}
              y1={y(threshold.value)}
              y2={y(threshold.value)}
              stroke="#f87171"
              strokeOpacity="0.6"
              strokeDasharray="4 4"
            />
            <text
              x={WIDTH - PADDING.right - 4}
              y={y(threshold.value) - 4}
              textAnchor="end"
              className="fill-risk-severe text-[10px]"
            >
              {threshold.label}
            </text>
          </g>
        ))}

        <g clipPath={`url(#${clipId})`}>
          {paths.map((p) => (
            <path
              key={p.key}
              d={p.d}
              fill="none"
              stroke={p.color}
              strokeWidth="1.75"
              strokeLinejoin="round"
              strokeLinecap="round"
            />
          ))}
        </g>

        {cursor !== null && (
          <line x1={cursor} x2={cursor} y1={PADDING.top} y2={PADDING.top + PLOT_HEIGHT} stroke="#2b3545" strokeDasharray="3 3" />
        )}

        {!hasData && (
          <text x={PADDING.left + PLOT_WIDTH / 2} y={PADDING.top + PLOT_HEIGHT / 2} textAnchor="middle" className="fill-slate-500 text-xs">
            No samples in this window
          </text>
        )}
      </svg>

      {cursorTime !== null && hasData && (
        <div
          className="pointer-events-none absolute top-0 z-10 -translate-x-1/2 rounded-lg border border-ink-600 bg-ink-850 px-2.5 py-1.5 text-xs shadow-lg"
          style={{ left: `${((cursor ?? 0) / WIDTH) * 100}%` }}
        >
          <p className="mb-1 text-slate-500">{new Date(cursorTime * 1000).toLocaleTimeString()}</p>
          {readings.map((r) => (
            <p key={r.key} className="flex items-center gap-2 tabular-nums">
              <span className="h-2 w-2 rounded-full" style={{ backgroundColor: r.color }} />
              <span className="text-slate-400">{r.label}</span>
              <span className="ml-auto pl-3 text-slate-200">{r.value === null ? "—" : formatValue(r.value, unit)}</span>
            </p>
          ))}
        </div>
      )}

      <ul className="mt-2 flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-slate-500">
        {series.map((s) => (
          <li key={s.key} className="flex items-center gap-1.5">
            <span className="h-0.5 w-3 rounded" style={{ backgroundColor: s.color }} />
            {s.label}
          </li>
        ))}
      </ul>
    </div>
  );
}

/** Starts a new subpath wherever consecutive samples are more than one step apart. */
function pathWithGaps(
  samples: Sample[],
  stepSeconds: number,
  x: (t: number) => number,
  y: (v: number) => number,
): string {
  const tolerance = stepSeconds * 1.5;
  let d = "";
  let previous: number | null = null;

  for (const [t, v] of samples) {
    const command = previous === null || t - previous > tolerance ? "M" : "L";
    d += `${command}${x(t).toFixed(1)},${y(v).toFixed(1)} `;
    previous = t;
  }
  return d.trim();
}

function nearest(samples: Sample[], t: number, stepSeconds: number): number | null {
  let best: Sample | null = null;
  for (const sample of samples) {
    if (best === null || Math.abs(sample[0] - t) < Math.abs(best[0] - t)) best = sample;
  }
  return best !== null && Math.abs(best[0] - t) <= stepSeconds ? best[1] : null;
}

/** Rounds up to 1, 2 or 5 times a power of ten so the axis labels stay legible. */
function niceCeiling(value: number): number {
  const magnitude = 10 ** Math.floor(Math.log10(value));
  const normalised = value / magnitude;
  const step = normalised <= 1 ? 1 : normalised <= 2 ? 2 : normalised <= 5 ? 5 : 10;
  return step * magnitude;
}

export function formatValue(value: number, unit: ValueUnit): string {
  switch (unit) {
    case "seconds":
      if (value === 0) return "0";
      return value < 1 ? `${Math.round(value * 1000)}ms` : `${value.toFixed(2)}s`;
    case "ratio":
      return `${(value * 100).toFixed(value < 0.01 ? 2 : 1)}%`;
    case "rate":
      return value >= 100 ? `${Math.round(value)}/s` : `${value.toFixed(1)}/s`;
  }
}

function formatClock(unixSeconds: number, span: number): string {
  const date = new Date(unixSeconds * 1000);
  return span > 12 * 3600
    ? date.toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" })
    : date.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
}
