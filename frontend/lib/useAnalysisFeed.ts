"use client";

/**
 * Merges the REST backlog with the live WebSocket feed into one ordered list.
 *
 * Both sources can deliver the same pull request — a frame may arrive while the
 * initial fetch is still in flight — so rows are keyed by `prEventId` and the
 * newer copy wins.
 */

import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import { ApiError, listAnalyses, type AnalysisFrame, type AnalysisSummary } from "./api";
import { consume, openEventStream, type StreamState, type WsEvent } from "./stream";

/** Caps the rendered list; the dashboard is a live view, not an archive. */
const MAX_ROWS = 100;

/** Full frames are heavier than summaries, so far fewer are retained. */
const MAX_FRAMES = 12;

export interface AnalysisFeed {
  analyses: AnalysisSummary[];
  /** Ids that arrived over the socket this session, for the live highlight. */
  liveIds: ReadonlySet<string>;
  /** Newest first: complete frames received over the socket this session. */
  frames: AnalysisFrame[];
  state: StreamState;
  loading: boolean;
  error: string | null;
  reload: () => void;
}

export function useAnalysisFeed(limit = 50): AnalysisFeed {
  const [analyses, setAnalyses] = useState<AnalysisSummary[]>([]);
  const [liveIds, setLiveIds] = useState<Set<string>>(() => new Set());
  const [frames, setFrames] = useState<AnalysisFrame[]>([]);
  const [state, setState] = useState<StreamState>("connecting");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [reloadToken, setReloadToken] = useState(0);

  const reload = useCallback(() => setReloadToken((n) => n + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);

    listAnalyses(limit, controller.signal)
      .then((rows) => {
        setAnalyses((current) => merge(current, rows));
        setError(null);
      })
      .catch((cause: unknown) => {
        if (controller.signal.aborted) return;
        // A 401 has already cleared the session; AuthGuard handles the redirect,
        // so surfacing "session expired" here would only flash on the way out.
        if (cause instanceof ApiError && cause.isUnauthorized) return;
        setError(cause instanceof Error ? cause.message : "failed to load analyses");
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });

    return () => controller.abort();
  }, [limit, reloadToken]);

  useEffect(() => {
    const controller = new AbortController();

    const stream = openEventStream<AnalysisFrame>({
      signal: controller.signal,
      onStateChange: setState,
    });

    void consume(stream, (event: WsEvent<AnalysisFrame>) => {
      if (event.event !== "analysis" || !event.data?.prEventId) return;

      const frame = event.data;
      setAnalyses((current) => merge(current, [toSummary(frame)]));
      setFrames((current) =>
        [frame, ...current.filter((f) => f.prEventId !== frame.prEventId)].slice(0, MAX_FRAMES),
      );
      setLiveIds((current) => {
        const next = new Set(current);
        next.add(frame.prEventId);
        return next;
      });
    });

    return () => controller.abort();
  }, []);

  const liveView = useMemo<ReadonlySet<string>>(() => liveIds, [liveIds]);

  return { analyses, liveIds: liveView, frames, state, loading, error, reload };
}

/** Newest first, one row per pull request, bounded length. */
function merge(current: AnalysisSummary[], incoming: AnalysisSummary[]): AnalysisSummary[] {
  if (incoming.length === 0) return current;

  const byId = new Map(current.map((row) => [row.prEventId, row]));
  for (const row of incoming) {
    byId.set(row.prEventId, row);
  }

  return [...byId.values()]
    .sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt))
    .slice(0, MAX_ROWS);
}

function toSummary(frame: AnalysisFrame): AnalysisSummary {
  return {
    prEventId: frame.prEventId,
    githubPrId: frame.githubPrId,
    repo: frame.repo,
    bugRiskScore: frame.bugRiskScore,
    complexityScore: frame.complexityScore,
    createdAt: frame.createdAt,
  };
}

/**
 * Tracks whether the tab is visible, so the dashboard can stop polling work
 * that nobody is looking at.
 */
export function useDocumentVisible(): boolean {
  const [visible, setVisible] = useState(true);
  const initialised = useRef(false);

  useEffect(() => {
    if (!initialised.current) {
      initialised.current = true;
      setVisible(document.visibilityState === "visible");
    }

    const onChange = () => setVisible(document.visibilityState === "visible");
    document.addEventListener("visibilitychange", onChange);
    return () => document.removeEventListener("visibilitychange", onChange);
  }, []);

  return visible;
}
