/**
 * Typed client for the CodePulse REST surface.
 *
 * Every call goes to the gateway, which authenticates the user's token at the
 * edge and re-authenticates to the orchestrator as itself.
 */

import { config } from "./config";
import { authHeaders, clearSession, sessionFromLogin, type LoginResponse, type Session } from "./auth";

export interface StaticIssue {
  tool: string;
  rule: string;
  severity: "INFO" | "WARNING" | "ERROR" | string;
  file: string;
  line: number;
  message: string;
}

export interface FileCoverageDelta {
  path: string;
  lineCoverageBefore: number;
  lineCoverageAfter: number;
  lineCoverageDelta: number;
  coveredLinesDelta: number;
  missedLinesDelta: number;
}

export interface CoverageDelta {
  available: boolean;
  lineCoverageBefore: number;
  lineCoverageAfter: number;
  lineCoverageDelta: number;
  branchCoverageBefore: number;
  branchCoverageAfter: number;
  branchCoverageDelta: number;
  coveredLinesDelta: number;
  missedLinesDelta: number;
  files: FileCoverageDelta[];
}

export interface StageTrace {
  stage: string;
  status: "ok" | "degraded" | "failed" | string;
  durationMs: number;
  detail: string | null;
}

export interface AnalysisSummary {
  prEventId: string;
  githubPrId: number;
  repo: string;
  bugRiskScore: number;
  complexityScore: number;
  createdAt: string;
}

export interface AnalysisDetail {
  prEventId: string;
  githubPrId: number;
  repo: string;
  bugRiskScore: number;
  complexityScore: number;
  issues: StaticIssue[];
  coverage: CoverageDelta | null;
  /** Empty for analyses stored before stage traces were persisted. */
  stages: StageTrace[];
  createdAt: string;
}

/** The live frame pushed over the WebSocket; a detail plus end-to-end time. */
export interface AnalysisFrame extends AnalysisDetail {
  pipelineMs: number;
}

export interface AnalysisStats {
  analysed_total: number;
  average_bug_risk: number;
  average_coverage_delta: number;
  sample_size: number;
}

/** One point on the trend chart. Coverage is null when no report was compared. */
export interface TrendPoint {
  at: string;
  bugRiskScore: number;
  lineCoverageDelta: number | null;
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
    this.name = "ApiError";
  }

  /** True when the caller should be sent back to the login form. */
  get isUnauthorized(): boolean {
    return this.status === 401 || this.status === 403;
  }
}

export async function login(email: string, password: string): Promise<Session> {
  const response = await fetch(`${config.gatewayUrl}/auth/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });

  if (!response.ok) {
    throw new ApiError(response.status, await errorMessage(response));
  }

  return sessionFromLogin((await response.json()) as LoginResponse);
}

export function listAnalyses(limit = 50, signal?: AbortSignal): Promise<AnalysisSummary[]> {
  return request<AnalysisSummary[]>(`/api/analysis?limit=${limit}`, signal);
}

/** Accepts either the internal event UUID or the GitHub pull-request number. */
export function getAnalysis(prId: string, signal?: AbortSignal): Promise<AnalysisDetail> {
  return request<AnalysisDetail>(`/api/analysis/${encodeURIComponent(prId)}`, signal);
}

export function getStats(signal?: AbortSignal): Promise<AnalysisStats> {
  return request<AnalysisStats>("/api/analysis/stats", signal);
}

/** Oldest first, ready to plot left to right. */
export function getTrend(limit = 50, signal?: AbortSignal): Promise<TrendPoint[]> {
  return request<TrendPoint[]>(`/api/analysis/trend?limit=${limit}`, signal);
}

async function request<T>(path: string, signal?: AbortSignal): Promise<T> {
  const response = await fetch(`${config.gatewayUrl}${path}`, {
    headers: { Accept: "application/json", ...authHeaders() },
    signal,
    cache: "no-store",
  });

  if (response.status === 401 || response.status === 403) {
    // The token is gone or rejected; drop it so the shell redirects rather
    // than retrying every poll with a credential that cannot work.
    clearSession();
    throw new ApiError(response.status, "session expired");
  }

  if (!response.ok) {
    throw new ApiError(response.status, await errorMessage(response));
  }

  return (await response.json()) as T;
}

async function errorMessage(response: Response): Promise<string> {
  try {
    const body = (await response.json()) as { error?: string; message?: string };
    return body.error ?? body.message ?? `request failed (${response.status})`;
  } catch {
    return `request failed (${response.status})`;
  }
}
