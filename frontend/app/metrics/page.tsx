"use client";

import { useEffect, useState } from "react";

import { AppShell } from "@/components/AppShell";
import { AuthGuard } from "@/components/AuthGuard";
import { LatencyChart, formatValue, type ChartSeries, type Threshold, type ValueUnit } from "@/components/LatencyChart";
import {
  ApiError,
  getLatency,
  type LatencyReport,
  type LatencySeriesName,
  type LatencyWindow,
  type Sample,
} from "@/lib/api";
import { useDocumentVisible } from "@/lib/useAnalysisFeed";

const WINDOWS: { value: LatencyWindow; label: string; seconds: number }[] = [
  { value: "15m", label: "15m", seconds: 900 },
  { value: "1h", label: "1h", seconds: 3600 },
  { value: "6h", label: "6h", seconds: 21_600 },
  { value: "24h", label: "24h", seconds: 86_400 },
];

/** Matches the gateway's cache TTL, so every poll can bring new data. */
const POLL_MS = 15_000;

/** The platform's published targets; the cards below grade against these. */
const SLO = {
  pipelineP50: 1.6,
  pipelineP95: 3.0,
  gatewayP99: 0.08,
  throughputRps: 200,
} as const;

const COLORS = {
  p50: "#34d399",
  p95: "#818cf8",
  p99: "#fb923c",
  rps: "#38bdf8",
  pipelines: "#a78bfa",
  errors: "#f87171",
};

interface PanelSpec {
  title: string;
  description: string;
  unit: ValueUnit;
  series: { key: LatencySeriesName; label: string; color: string }[];
  thresholds?: Threshold[];
}

const PANELS: PanelSpec[] = [
  {
    title: "End-to-end pipeline latency",
    description: "Webhook accepted to merged result persisted, across all three stages.",
    unit: "seconds",
    series: [
      { key: "pipeline_p50", label: "p50", color: COLORS.p50 },
      { key: "pipeline_p95", label: "p95", color: COLORS.p95 },
      { key: "pipeline_p99", label: "p99", color: COLORS.p99 },
    ],
    thresholds: [
      { value: SLO.pipelineP50, label: "p50 SLO 1.6s" },
      { value: SLO.pipelineP95, label: "p95 SLO 3.0s" },
    ],
  },
  {
    title: "ML scoring latency",
    description: "Time inside the Python service, including the embedding call.",
    unit: "seconds",
    series: [
      { key: "ml_p50", label: "p50", color: COLORS.p50 },
      { key: "ml_p95", label: "p95", color: COLORS.p95 },
    ],
  },
  {
    title: "Gateway latency",
    description: "Edge overhead, excluding WebSocket sessions and synchronous webhook forwarding.",
    unit: "seconds",
    series: [
      { key: "gateway_p50", label: "p50", color: COLORS.p50 },
      { key: "gateway_p99", label: "p99", color: COLORS.p99 },
    ],
    thresholds: [{ value: SLO.gatewayP99, label: "p99 SLO 80ms" }],
  },
  {
    title: "Traffic",
    description: "Requests served by the gateway and pull requests completing the pipeline.",
    unit: "rate",
    series: [
      { key: "gateway_rps", label: "gateway requests", color: COLORS.rps },
      { key: "pipeline_throughput", label: "pipelines completed", color: COLORS.pipelines },
    ],
  },
  {
    title: "Gateway error rate",
    description: "Share of gateway responses that were 5xx.",
    unit: "ratio",
    series: [{ key: "gateway_error_ratio", label: "5xx ratio", color: COLORS.errors }],
  },
];

export default function MetricsPage() {
  return (
    <AuthGuard>
      {(session) => (
        <AppShell session={session}>
          <Metrics />
        </AppShell>
      )}
    </AuthGuard>
  );
}

function Metrics() {
  const [range, setRange] = useState<LatencyWindow>("1h");
  const [report, setReport] = useState<LatencyReport | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const visible = useDocumentVisible();

  useEffect(() => {
    if (!visible) return;

    const controller = new AbortController();
    const load = async () => {
      try {
        setReport(await getLatency(range, controller.signal));
        setError(null);
      } catch (cause) {
        if (controller.signal.aborted) return;
        if (cause instanceof ApiError && cause.isUnauthorized) return;
        setError(
          cause instanceof ApiError && cause.status === 502
            ? "Prometheus is unreachable from the gateway."
            : "Could not load latency metrics.",
        );
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    };

    setLoading(true);
    void load();
    const timer = setInterval(() => void load(), POLL_MS);
    return () => {
      controller.abort();
      clearInterval(timer);
    };
  }, [range, visible]);

  const span = WINDOWS.find((w) => w.value === range)?.seconds ?? 3600;
  // Anchor the axis on the report, not the browser clock, so a skewed client
  // clock cannot slide every series off the edge of the chart.
  const end = report ? Date.parse(report.generated_at) / 1000 : Date.now() / 1000;
  const domain: [number, number] = [end - span, end];
  const failed = new Set(report?.failed ?? []);

  return (
    <div className="space-y-6">
      <div className="flex items-end justify-between gap-4">
        <div>
          <h1 className="text-lg font-semibold text-white">Metrics</h1>
          <p className="mt-0.5 text-sm text-slate-500">Latency and traffic from Prometheus, graded against the SLOs.</p>
        </div>

        <div className="flex gap-1" role="group" aria-label="Time window">
          {WINDOWS.map((w) => (
            <button
              key={w.value}
              type="button"
              onClick={() => setRange(w.value)}
              aria-pressed={range === w.value}
              className={`rounded-md px-2.5 py-1 text-xs transition ${
                range === w.value ? "bg-ink-700 text-slate-200" : "text-slate-500 hover:text-slate-300"
              }`}
            >
              {w.label}
            </button>
          ))}
        </div>
      </div>

      {error && <p className="panel border-risk-severe/40 px-4 py-3 text-sm text-risk-severe">{error}</p>}

      <SloCards report={report} />

      {failed.size > 0 && (
        <p className="text-xs text-risk-moderate">
          {failed.size} {failed.size === 1 ? "query" : "queries"} failed this refresh; affected series are blank rather than zero.
        </p>
      )}

      <div className="grid gap-6 xl:grid-cols-2">
        {PANELS.map((panel, index) => (
          <section key={panel.title} className={`panel ${index === 0 ? "xl:col-span-2" : ""}`}>
            <header className="panel-heading">
              <div>
                <h2 className="panel-title">{panel.title}</h2>
                <p className="mt-0.5 text-[11px] text-slate-500">{panel.description}</p>
              </div>
            </header>
            <div className="px-4 py-4">
              {loading && !report ? (
                <div className="flex h-[200px] items-center justify-center text-sm text-slate-500">Loadingâ€¦</div>
              ) : (
                <LatencyChart
                  unit={panel.unit}
                  domain={domain}
                  stepSeconds={report?.step_seconds ?? span / 120}
                  thresholds={panel.thresholds}
                  series={panel.series.map<ChartSeries>((s) => ({
                    ...s,
                    samples: report?.series[s.key] ?? [],
                  }))}
                />
              )}
            </div>
          </section>
        ))}
      </div>
    </div>
  );
}

function SloCards({ report }: { report: LatencyReport | null }) {
  const latest = (key: LatencySeriesName): number | null => last(report?.series[key]);
  const peak = (key: LatencySeriesName): number | null => {
    const samples = report?.series[key];
    return samples && samples.length > 0 ? Math.max(...samples.map(([, v]) => v)) : null;
  };

  return (
    <dl className="grid grid-cols-2 gap-3 lg:grid-cols-4">
      <SloCard label="Pipeline p50" value={latest("pipeline_p50")} target={SLO.pipelineP50} unit="seconds" />
      <SloCard label="Pipeline p95" value={latest("pipeline_p95")} target={SLO.pipelineP95} unit="seconds" />
      <SloCard label="Gateway p99" value={latest("gateway_p99")} target={SLO.gatewayP99} unit="seconds" />
      <SloCard
        label="Peak gateway throughput"
        value={peak("gateway_rps")}
        target={SLO.throughputRps}
        unit="rate"
        higherIsBetter
      />
    </dl>
  );
}

function SloCard({
  label,
  value,
  target,
  unit,
  higherIsBetter = false,
}: {
  label: string;
  value: number | null;
  target: number;
  unit: ValueUnit;
  higherIsBetter?: boolean;
}) {
  const meets = value === null ? null : higherIsBetter ? value >= target : value <= target;
  const tone = meets === null ? "text-slate-100" : meets ? "text-risk-low" : "text-risk-severe";

  return (
    <div className="panel px-4 py-3">
      <dt className="text-[11px] uppercase tracking-wider text-slate-500">{label}</dt>
      <dd className={`mt-1 text-2xl font-semibold tabular-nums ${tone}`}>
        {value === null ? "â€”" : formatValue(value, unit)}
      </dd>
      <p className="mt-0.5 text-[11px] text-slate-600">
        target {higherIsBetter ? "â‰¥" : "<"} {formatValue(target, unit)}
        {meets === false && " Â· breached"}
      </p>
    </div>
  );
}

function last(samples: Sample[] | undefined): number | null {
  const final = samples?.at(-1);
  return final ? final[1] : null;
}
