"use client";

/**
 * Hand-rolled SVG line chart.
 *
 * A charting library would be several hundred kilobytes for two series on one
 * axis, so the geometry is computed directly. The viewBox is fixed and the
 * element scales with its container, which keeps the maths resolution
 * independent.
 */

import { useId, useMemo, useState } from "react";

import type { TrendPoint } from "@/lib/api";
import { RISK_COLORS, percent, riskBand, signedPercent } from "@/lib/format";

const WIDTH = 720;
const HEIGHT = 240;
const PADDING = { top: 16, right: 16, bottom: 28, left: 40 };

const PLOT_WIDTH = WIDTH - PADDING.left - PADDING.right;
const PLOT_HEIGHT = HEIGHT - PADDING.top - PADDING.bottom;

interface Plotted {
  point: TrendPoint;
  x: number;
  y: number;
}

export function TrendChart({ points }: { points: TrendPoint[] }) {
  const gradientId = useId();
  const [hover, setHover] = useState<number | null>(null);

  const plotted = useMemo<Plotted[]>(() => {
    if (points.length === 0) return [];
    // A single point has no horizontal extent; pin it mid-plot so the marker
    // is not stuck against the axis.
    const step = points.length === 1 ? 0 : PLOT_WIDTH / (points.length - 1);

    return points.map((point, index) => ({
      point,
      x: PADDING.left + (points.length === 1 ? PLOT_WIDTH / 2 : index * step),
      y: PADDING.top + (1 - clamp01(point.bugRiskScore)) * PLOT_HEIGHT,
    }));
  }, [points]);

  const first = plotted[0];
  const last = plotted.at(-1);

  if (!first || !last) {
    return (
      <div className="flex h-[240px] items-center justify-center text-sm text-slate-500">
        Not enough history to plot yet.
      </div>
    );
  }

  const line = plotted.map((p, i) => `${i === 0 ? "M" : "L"}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(" ");
  const baseline = PADDING.top + PLOT_HEIGHT;
  const area = `${line} L${last.x.toFixed(1)},${baseline} L${first.x.toFixed(1)},${baseline} Z`;

  const active = hover === null ? null : (plotted[hover] ?? null);

  return (
    <div className="relative">
      <svg
        viewBox={`0 0 ${WIDTH} ${HEIGHT}`}
        className="w-full"
        role="img"
        aria-label={`Bug risk across the last ${points.length} analyses`}
        onMouseLeave={() => setHover(null)}
      >
        <defs>
          <linearGradient id={gradientId} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor="#6366f1" stopOpacity="0.35" />
            <stop offset="100%" stopColor="#6366f1" stopOpacity="0" />
          </linearGradient>
        </defs>

        {[0, 0.25, 0.5, 0.75, 1].map((tick) => {
          const y = PADDING.top + (1 - tick) * PLOT_HEIGHT;
          return (
            <g key={tick}>
              <line x1={PADDING.left} y1={y} x2={WIDTH - PADDING.right} y2={y} stroke="#1e2634" strokeWidth="1" />
              <text x={PADDING.left - 8} y={y + 4} textAnchor="end" className="fill-slate-600 text-[10px]">
                {Math.round(tick * 100)}%
              </text>
            </g>
          );
        })}

        <path d={area} fill={`url(#${gradientId})`} />
        <path d={line} fill="none" stroke="#818cf8" strokeWidth="2" strokeLinejoin="round" strokeLinecap="round" />

        {plotted.map((p, index) => (
          <circle
            key={index}
            cx={p.x}
            cy={p.y}
            r={hover === index ? 4.5 : 2.5}
            fill={RISK_COLORS[riskBand(p.point.bugRiskScore)]}
            className="transition-[r]"
          />
        ))}

        {/* Full-height hit targets: aiming at a 2px dot is unreasonable. */}
        {plotted.map((p, index) => (
          <rect
            key={`hit-${index}`}
            x={p.x - PLOT_WIDTH / Math.max(1, plotted.length) / 2}
            y={PADDING.top}
            width={PLOT_WIDTH / Math.max(1, plotted.length)}
            height={PLOT_HEIGHT}
            fill="transparent"
            onMouseEnter={() => setHover(index)}
          />
        ))}

        {active && (
          <line
            x1={active.x}
            y1={PADDING.top}
            x2={active.x}
            y2={PADDING.top + PLOT_HEIGHT}
            stroke="#2b3545"
            strokeWidth="1"
            strokeDasharray="3 3"
          />
        )}
      </svg>

      {active && (
        <div
          className="pointer-events-none absolute -translate-x-1/2 rounded-lg border border-ink-600 bg-ink-850 px-2.5 py-1.5 text-xs shadow-lg"
          style={{ left: `${(active.x / WIDTH) * 100}%`, top: 0 }}
        >
          <p className="font-medium text-slate-200">Risk {percent(active.point.bugRiskScore)}</p>
          <p className="text-slate-500">
            {active.point.lineCoverageDelta === null
              ? "no coverage data"
              : `coverage ${signedPercent(active.point.lineCoverageDelta)}`}
          </p>
          <p className="text-slate-600">{new Date(active.point.at).toLocaleString()}</p>
        </div>
      )}
    </div>
  );
}

function clamp01(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.min(1, Math.max(0, value));
}
