"use client";

import { useMemo, useState } from "react";

import type { StaticIssue } from "@/lib/api";
import { severityClass } from "@/lib/format";

/** Highest severity first; the reviewer's attention is the scarce resource. */
const SEVERITY_ORDER: Record<string, number> = { ERROR: 0, WARNING: 1, INFO: 2 };

export function IssueTable({ issues }: { issues: StaticIssue[] }) {
  const [tool, setTool] = useState<string>("all");

  const tools = useMemo(() => ["all", ...new Set(issues.map((i) => i.tool))], [issues]);

  const visible = useMemo(() => {
    const filtered = tool === "all" ? issues : issues.filter((i) => i.tool === tool);
    return [...filtered].sort((a, b) => {
      const bySeverity =
        (SEVERITY_ORDER[a.severity.toUpperCase()] ?? 3) - (SEVERITY_ORDER[b.severity.toUpperCase()] ?? 3);
      if (bySeverity !== 0) return bySeverity;
      return a.file.localeCompare(b.file) || a.line - b.line;
    });
  }, [issues, tool]);

  return (
    <div className="panel overflow-hidden">
      <div className="panel-heading">
        <h2 className="panel-title">
          Static findings
          <span className="ml-2 font-normal text-slate-500">{issues.length}</span>
        </h2>

        {tools.length > 2 && (
          <div className="flex gap-1">
            {tools.map((name) => (
              <button
                key={name}
                type="button"
                onClick={() => setTool(name)}
                aria-pressed={tool === name}
                className={`rounded-md px-2 py-1 text-xs capitalize transition ${
                  tool === name ? "bg-ink-700 text-slate-200" : "text-slate-500 hover:text-slate-300"
                }`}
              >
                {name}
              </button>
            ))}
          </div>
        )}
      </div>

      {visible.length === 0 ? (
        <p className="px-4 py-10 text-center text-sm text-slate-500">
          {issues.length === 0 ? "No static findings — clean diff." : "No findings from this tool."}
        </p>
      ) : (
        <ul className="divide-y divide-ink-800">
          {visible.map((issue, index) => (
            <li key={`${issue.tool}-${issue.file}-${issue.line}-${issue.rule}-${index}`} className="px-4 py-3">
              <div className="flex items-start gap-3">
                <span className={`badge shrink-0 ${severityClass(issue.severity)}`}>
                  {issue.severity.toUpperCase()}
                </span>
                <div className="min-w-0 flex-1">
                  <p className="text-sm text-slate-200">{issue.message}</p>
                  <p className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 font-mono text-[11px] text-slate-500">
                    <span className="truncate" title={issue.file}>
                      {issue.file}:{issue.line}
                    </span>
                    <span className="text-slate-700">·</span>
                    <span>{issue.rule}</span>
                    <span className="text-slate-700">·</span>
                    <span className="uppercase">{issue.tool}</span>
                  </p>
                </div>
              </div>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
