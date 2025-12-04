import { RISK_COLORS, RISK_LABEL, percent, riskBand } from "@/lib/format";

interface RiskGaugeProps {
  score: number;
  label: string;
  /** Diameter in pixels. */
  size?: number;
}

const STROKE = 8;
/** Three-quarter dial: the open arc at the bottom anchors the reading. */
const SWEEP = 0.75;

export function RiskGauge({ score, label, size = 132 }: RiskGaugeProps) {
  const clamped = Math.min(1, Math.max(0, Number.isFinite(score) ? score : 0));
  const band = riskBand(clamped);

  const radius = (size - STROKE) / 2;
  const circumference = 2 * Math.PI * radius;
  const track = circumference * SWEEP;

  return (
    <figure className="flex flex-col items-center gap-2">
      <div className="relative" style={{ width: size, height: size }}>
        <svg
          width={size}
          height={size}
          viewBox={`0 0 ${size} ${size}`}
          // Rotated so the arc starts at the lower left rather than at 3 o'clock.
          className="-rotate-[225deg]"
          role="img"
          aria-label={`${label}: ${percent(clamped)}, ${RISK_LABEL[band]}`}
        >
          <circle
            cx={size / 2}
            cy={size / 2}
            r={radius}
            fill="none"
            stroke="#1e2634"
            strokeWidth={STROKE}
            strokeLinecap="round"
            strokeDasharray={`${track} ${circumference}`}
          />
          <circle
            cx={size / 2}
            cy={size / 2}
            r={radius}
            fill="none"
            stroke={RISK_COLORS[band]}
            strokeWidth={STROKE}
            strokeLinecap="round"
            strokeDasharray={`${track * clamped} ${circumference}`}
            className="transition-[stroke-dasharray] duration-700 ease-out"
          />
        </svg>

        <div className="absolute inset-0 flex flex-col items-center justify-center">
          <span className="text-2xl font-semibold tabular-nums text-white">{percent(clamped)}</span>
          <span className="text-[11px] text-slate-500">{RISK_LABEL[band]}</span>
        </div>
      </div>
      <figcaption className="text-xs uppercase tracking-wider text-slate-500">{label}</figcaption>
    </figure>
  );
}
